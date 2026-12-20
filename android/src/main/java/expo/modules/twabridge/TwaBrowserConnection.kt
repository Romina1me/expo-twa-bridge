package expo.modules.twabridge

import android.content.ComponentName
import android.content.Context
import android.util.Log
import androidx.browser.customtabs.CustomTabsCallback
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsServiceConnection
import androidx.browser.customtabs.CustomTabsSession

/**
 * Coordinates the Custom Tabs service binding and the current browser session.
 *
 * Binding and session ownership are split into [TwaServiceBinding] and
 * [TwaBrowserSession]. This class connects the two to the launch lifecycle and
 * schedules bounded, single-flight reconnects after a post-launch disconnect.
 */
internal class TwaBrowserConnection(
  private val appContext: Context,
  private val timelineProvider: () -> LaunchTimeline,
  private val host: Host,
  private val scheduler: TwaScheduler,
  binder: (
    Context,
    String,
    CustomTabsServiceConnection
  ) -> Boolean = { context, packageName, connection ->
    CustomTabsClient.bindCustomTabsServicePreservePriority(
      context,
      packageName,
      connection
    )
  },
  unbinder: (Context, CustomTabsServiceConnection) -> Unit = { context, connection ->
    context.unbindService(connection)
  },
  sessionFactory: (CustomTabsClient, CustomTabsCallback) -> CustomTabsSession? =
    { client, callback -> TwaBrowserSession.requestSessionCompat(client, callback) }
) {
  internal interface Host {
    val isLaunchSettled: Boolean
    val isDestroyed: Boolean

    fun onServiceConnectedAfterLaunch(client: CustomTabsClient)
    fun onServiceDisconnectedBeforeLaunch()
    fun onServiceDisconnectedAfterLaunch()
    fun onServiceReconnectExhausted(message: String, cause: Throwable?)
    fun onConnectFailure(message: String, cause: Throwable?)
    fun onBindRejected()
    fun onSessionUnavailable()
    fun onRelationshipValidation(relation: Int, origin: String, result: Boolean)
    fun onNavigationEvent(signal: NavigationSignal)
    fun onMessageChannelReady()
    fun onPostMessage(data: String)
  }

  /** The provider package the current binding targets, kept for rebinding. */
  var providerPackage: String? = null
    private set

  private val binding = TwaServiceBinding(appContext, binder, unbinder)

  private val sessions = TwaBrowserSession(
    sessionFactory = sessionFactory,
    listener = object : TwaBrowserSession.Listener {
      override fun onRelationshipValidation(relation: Int, origin: String, result: Boolean) {
        host.onRelationshipValidation(relation, origin, result)
      }

      override fun onNavigationEvent(signal: NavigationSignal) {
        host.onNavigationEvent(signal)
      }

      override fun onMessageChannelReady() {
        host.onMessageChannelReady()
      }

      override fun onPostMessage(data: String) {
        host.onPostMessage(data)
      }
    }
  )

  private var initialSessionCallback: ((CustomTabsSession) -> Unit)? = null
  private var reboundAfterBindingDeath = false
  private var connectTimeoutTask: TwaScheduledTask? = null
  private var reconnecting = false
  private var disconnectReported = false

  private val backoff = TwaServiceReconnectBackoff(
    scheduler = scheduler,
    onAttempt = { attempt -> performReconnectAttempt(attempt) },
    onExhausted = { onReconnectExhausted() }
  )

  val session: CustomTabsSession?
    get() = sessions.session

  /** The live `CustomTabsClient`, or null while disconnected. */
  val client: CustomTabsClient?
    get() = binding.client

  val isServiceConnected: Boolean
    get() = binding.isServiceConnected

  val isBound: Boolean
    get() = binding.isBound

  /** True while a successful bind is still waiting for Android's callback. */
  val isBinding: Boolean
    get() = binding.isAwaitingConnection

  /** True while a bounded reconnect cycle is scheduled or in flight. */
  val isReconnectInProgress: Boolean
    get() = reconnecting

  private val serviceListener = object : TwaServiceBinding.Listener {
    override fun onConnected(name: ComponentName, client: CustomTabsClient) {
      onServiceConnected(name, client)
    }

    override fun onDisconnected(name: ComponentName) {
      onServiceDisconnected(name)
    }

    override fun onBindingDied(name: ComponentName) {
      this@TwaBrowserConnection.onBindingDied(name)
    }

    override fun onNullBinding(name: ComponentName) {
      this@TwaBrowserConnection.onNullBinding(name)
    }

    override fun onBindRejected() {
      sessions.clear()
      Log.w(TAG, "The browser rejected the Custom Tabs service binding.")
      if (reconnecting) {
        handleReconnectFailure()
      } else {
        host.onBindRejected()
      }
    }

    override fun onBindFailed(error: Throwable) {
      sessions.clear()
      val message =
        error.message ?: "Could not bind to the browser's Custom Tabs service."
      if (reconnecting) {
        Log.w(TAG, message, error)
        handleReconnectFailure()
      } else {
        host.onConnectFailure(message, error)
      }
    }
  }

  /**
   * Binds the browser's Custom Tabs service and creates the launch session when
   * the connection arrives.
   */
  fun connect(providerPackage: String, onSession: (CustomTabsSession) -> Unit) {
    cancelConnectTimeout()
    backoff.reset()
    reconnecting = false
    disconnectReported = false
    binding.unbind()
    sessions.clear()
    this.providerPackage = providerPackage
    initialSessionCallback = onSession
    reboundAfterBindingDeath = false
    bindCurrentProvider()
  }

  private fun bindCurrentProvider() {
    val packageName = providerPackage
    if (packageName == null) {
      Log.w(TAG, "Cannot bind the Custom Tabs service: no provider package is known.")
      return
    }
    binding.bind(packageName, serviceListener)
  }

  private fun onServiceConnected(name: ComponentName, client: CustomTabsClient) {
    if (host.isDestroyed) {
      unbind()
      return
    }

    cancelConnectTimeout()
    backoff.onConnected()
    reconnecting = false
    disconnectReported = false
    reboundAfterBindingDeath = false
    val timeline = timelineProvider()
    timeline.mark("connected")
    Log.i(
      TAG,
      "Custom Tabs service connected: component=${name.flattenToShortString()}, " +
        "elapsed=${timeline.elapsedMs()}ms"
    )

    if (host.isLaunchSettled) {
      initialSessionCallback = null
      host.onServiceConnectedAfterLaunch(client)
      return
    }

    // warmup() is a performance hint and browsers may reject it.
    val warmed = runCatching { client.warmup(0) }.getOrDefault(false)
    timeline.mark("warmup")
    Log.i(TAG, "Custom Tabs warmup requested: accepted=$warmed")

    val newSession = try {
      sessions.create(client)
    } catch (error: Exception) {
      host.onConnectFailure(
        error.message ?: "The Trusted Web Activity could not be prepared.",
        error
      )
      return
    }

    if (newSession == null) {
      Log.w(TAG, "The browser returned a null Custom Tabs session.")
      host.onSessionUnavailable()
      return
    }

    timeline.mark("session")
    Log.i(
      TAG,
      "Custom Tabs session created, elapsed=${timeline.elapsedMs()}ms"
    )
    val callback = initialSessionCallback
    initialSessionCallback = null
    callback?.invoke(newSession)
  }

  private fun onServiceDisconnected(name: ComponentName) {
    sessions.clear()
    cancelConnectTimeout()
    timelineProvider().mark("disconnected")
    Log.w(TAG, "Custom Tabs service disconnected: component=${name.flattenToShortString()}")

    if (host.isDestroyed) {
      binding.unbind()
      reconnecting = false
      backoff.cancel()
      return
    }

    if (!host.isLaunchSettled) {
      binding.unbind()
      host.onServiceDisconnectedBeforeLaunch()
      return
    }

    binding.unbind()
    reportPostLaunchDisconnectIfNeeded()
    beginReconnectCycle()
  }

  private fun onBindingDied(name: ComponentName) {
    Log.w(TAG, "Custom Tabs service binding died: component=${name.flattenToShortString()}")
    timelineProvider().mark("binding-died")
    cancelConnectTimeout()
    binding.unbind()
    sessions.clear()

    if (host.isDestroyed) return

    if (reconnecting) {
      handleReconnectFailure()
      return
    }

    if (host.isLaunchSettled) {
      reportPostLaunchDisconnectIfNeeded()
    }

    if (!reboundAfterBindingDeath && providerPackage != null) {
      reboundAfterBindingDeath = true
      bindCurrentProvider()
      if (host.isLaunchSettled && binding.isAwaitingConnection) {
        armConnectTimeout()
      }
      return
    }

    if (host.isLaunchSettled) {
      beginReconnectCycle()
    } else {
      host.onConnectFailure(
        "The browser's Custom Tabs service binding died.",
        null
      )
    }
  }

  private fun onNullBinding(name: ComponentName) {
    Log.w(TAG, "Custom Tabs service returned a null binding: component=${name.flattenToShortString()}")
    cancelConnectTimeout()
    binding.unbind()
    sessions.clear()
    if (reconnecting) {
      handleReconnectFailure()
    } else {
      host.onBindRejected()
    }
  }

  /**
   * Re-creates the service binding after a disconnect or a dead binding.
   * Callbacks queued by the replaced binding are ignored by [TwaServiceBinding].
   */
  fun rebind() {
    if (host.isDestroyed || reconnecting) return
    val packageName = providerPackage
    if (packageName == null) {
      Log.w(TAG, "Cannot rebind the Custom Tabs service: no provider package is known.")
      return
    }
    if (host.isLaunchSettled) {
      forceServiceReconnect()
      return
    }
    Log.i(TAG, "Rebinding to the $packageName Custom Tabs service.")
    binding.unbind()
    sessions.clear()
    initialSessionCallback = if (host.isLaunchSettled) null else initialSessionCallback
    reboundAfterBindingDeath = false
    bindCurrentProvider()
  }

  /**
   * Schedules a bounded reconnect cycle after a post-launch disconnect or when
   * recovery is explicitly requested by the foreground coordinator.
   */
  fun forceServiceReconnect() {
    if (host.isDestroyed || !host.isLaunchSettled || reconnecting) return
    if (providerPackage == null) return
    binding.unbind()
    sessions.clear()
    initialSessionCallback = null
    beginReconnectCycle()
  }

  private fun beginReconnectCycle() {
    if (host.isDestroyed || !host.isLaunchSettled) return
    if (providerPackage == null) return
    if (reconnecting) return
    cancelConnectTimeout()
    backoff.reset()
    reconnecting = true
    if (!backoff.schedule() && !backoff.isExhausted) {
      reconnecting = false
    }
  }

  private fun performReconnectAttempt(attempt: Int) {
    if (host.isDestroyed || !host.isLaunchSettled) {
      cancelReconnect()
      return
    }
    val packageName = providerPackage
    if (packageName == null) {
      onReconnectExhausted()
      return
    }
    Log.i(TAG, "Reconnecting to the $packageName Custom Tabs service (attempt $attempt).")
    cancelConnectTimeout()
    binding.bind(packageName, serviceListener)
    if (binding.isBound && !binding.isServiceConnected) {
      armConnectTimeout()
    }
  }

  private fun armConnectTimeout() {
    cancelConnectTimeout()
    connectTimeoutTask = scheduler.postDelayed(ServiceReconnectPolicy.CONNECT_TIMEOUT_MS) {
      onConnectTimeout()
    }
  }

  private fun cancelConnectTimeout() {
    connectTimeoutTask?.cancel()
    connectTimeoutTask = null
  }

  private fun onConnectTimeout() {
    connectTimeoutTask = null
    if (host.isDestroyed || !host.isLaunchSettled) {
      cancelReconnect()
      return
    }
    if (binding.isServiceConnected || !binding.isAwaitingConnection) {
      return
    }
    Log.w(TAG, "Timed out waiting for the reconnected Custom Tabs service.")
    binding.unbind()
    if (reconnecting) {
      handleReconnectFailure()
    } else {
      beginReconnectCycle()
    }
  }

  private fun handleReconnectFailure() {
    if (!reconnecting) return
    if (host.isDestroyed || !host.isLaunchSettled) {
      cancelReconnect()
      return
    }
    reportPostLaunchDisconnectIfNeeded()
    if (!backoff.schedule() && !backoff.isExhausted) {
      reconnecting = false
    }
  }

  private fun reportPostLaunchDisconnectIfNeeded() {
    if (host.isLaunchSettled && !disconnectReported) {
      disconnectReported = true
      host.onServiceDisconnectedAfterLaunch()
    }
  }

  private fun onReconnectExhausted() {
    cancelConnectTimeout()
    binding.unbind()
    reconnecting = false
    val message = "Could not reconnect to the browser's Custom Tabs service after " +
      "${ServiceReconnectPolicy.MAX_ATTEMPTS} attempts."
    Log.w(TAG, message)
    if (!host.isDestroyed) {
      host.onServiceReconnectExhausted(message, null)
    }
  }

  private fun cancelReconnect() {
    cancelConnectTimeout()
    backoff.cancel()
    reconnecting = false
  }

  /**
   * Creates a replacement session on a connected client. Returns null when the
   * browser refuses to create one; callers decide whether that is a launch or
   * a channel-recovery failure.
   */
  fun createSession(
    client: CustomTabsClient,
    onSession: (CustomTabsSession) -> Unit
  ): CustomTabsSession? {
    if (host.isDestroyed) {
      unbind()
      return null
    }
    if (client !== this.client) {
      Log.i(TAG, "Discarding session creation for a replaced browser client.")
      return null
    }

    val newSession = runCatching { sessions.create(client) }.getOrNull() ?: return null
    val timeline = timelineProvider()
    timeline.mark("session")
    Log.i(
      TAG,
      "Custom Tabs session created, elapsed=${timeline.elapsedMs()}ms"
    )
    onSession(newSession)
    return newSession
  }

  fun clearSession() {
    sessions.clear()
  }

  fun unbind() {
    cancelConnectTimeout()
    backoff.reset()
    reconnecting = false
    disconnectReported = false
    binding.unbind()
    sessions.clear()
    initialSessionCallback = null
    reboundAfterBindingDeath = false
  }

  private companion object {
    const val TAG = "ExpoTwaBridge"
  }
}
