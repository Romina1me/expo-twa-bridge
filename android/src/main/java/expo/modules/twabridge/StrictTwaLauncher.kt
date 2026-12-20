package expo.modules.twabridge

import android.app.Activity
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsService
import androidx.browser.customtabs.CustomTabsSession
import androidx.browser.trusted.TrustedWebActivityDisplayMode
import androidx.core.content.ContextCompat

/**
 * Orchestrates one launch attempt and owns the active browser connection.
 *
 * TWA preparation, Custom Tabs dispatch and PostMessage state live in focused
 * collaborators. This class only coordinates their lifecycle and forwards
 * browser events to JS.
 */
internal class StrictTwaLauncher(private val activity: Activity) {

  internal interface Callback {
    /** The browser accepted the TWA intent (or the Custom Tab). Not a render signal. */
    fun onLaunched()

    /**
     * @param fallbackEligible true when the failure is a browser/environment
     * problem that the Custom Tabs fallback could work around.
     */
    fun onError(code: String, message: String, cause: Throwable?, fallbackEligible: Boolean)

    /** A navigation event reported by the browser. */
    fun onNavigationEvent(signal: NavigationSignal)

    /** The browser's Custom Tabs service disconnected after launch settled. */
    fun onServiceDisconnected()

    fun onChannelReady()
    fun onChannelError(code: String, message: String)
    fun onChannelClosed()
    fun onMessage(data: String)
  }

  private val handler = Handler(Looper.getMainLooper())
  private val intentDispatcher = TwaIntentDispatcher(activity)

  private var providerPackage: String? = null
  private var uri: Uri? = null
  private var displayMode: TrustedWebActivityDisplayMode? = null
  private var additionalTrustedOrigins: List<String> = emptyList()
  private var verificationMode: VerificationMode = VerificationMode.PERMISSIVE

  private var destroyed = false
  private var callback: Callback? = null
  private var launchSettled = false
  private var timeline = LaunchTimeline()
  private var interactivityReceiverRegistered = false

  /**
   * While the TWA is in front, the wrapper Activity is not resumed, so its
   * foreground callback never fires on unlock. Watch the system unlock events
   * to resume PostMessage recovery deferred while the screen was off.
   */
  private val interactivityReceiver = object : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
      if (destroyed || !isDeviceInteractive()) {
        return
      }
      onDeviceInteractive()
    }
  }

  private val postMessageChannel: TwaPostMessageChannel = TwaPostMessageChannel(
    scheduler = HandlerTwaScheduler(handler),
    sessionProvider = { browserConnection.session },
    callbackProvider = { callback },
    launchSettledProvider = { launchSettled },
    destroyedProvider = { destroyed },
    isDeviceInteractive = { isDeviceInteractive() },
    onRecoveryRequired = { reason -> serviceReconnectCoordinator.recoverAutomatically(reason) }
  )

  private val navigationMonitor: TwaNavigationMonitor = TwaNavigationMonitor(
    host = object : TwaNavigationMonitor.Host {
      override val callback: Callback?
        get() = this@StrictTwaLauncher.callback

      override val timeline: LaunchTimeline
        get() = this@StrictTwaLauncher.timeline

      override fun onNavigationStarted() {
        postMessageChannel.onNavigationStarted()
      }

      override fun onNavigationFinished() {
        postMessageChannel.onNavigationFinished()
      }
    }
  )

  private val twaLauncher: TwaTrustedWebLauncher = TwaTrustedWebLauncher(
    activity = activity,
    handler = handler,
    host = object : TwaTrustedWebLauncher.Host {
      override val isLaunchSettled: Boolean
        get() = this@StrictTwaLauncher.launchSettled

      override val browserConnection: TwaBrowserConnection
        get() = this@StrictTwaLauncher.browserConnection

      override fun launchTwa(session: CustomTabsSession, splashParams: Bundle?) {
        launchValidated(session, splashParams)
      }

      override fun failLaunch(
        code: String,
        message: String,
        cause: Throwable?,
        fallbackEligible: Boolean
      ) {
        this@StrictTwaLauncher.failLaunch(code, message, cause, fallbackEligible)
      }
    }
  )

  private val customTabsLauncher: TwaCustomTabsLauncher = TwaCustomTabsLauncher(
    intentDispatcher = intentDispatcher,
    host = object : TwaCustomTabsLauncher.Host {
      override val providerPackage: String?
        get() = this@StrictTwaLauncher.providerPackage

      override val uri: Uri?
        get() = this@StrictTwaLauncher.uri

      override val isLaunchSettled: Boolean
        get() = this@StrictTwaLauncher.launchSettled

      override val timeline: LaunchTimeline
        get() = this@StrictTwaLauncher.timeline

      override val callback: Callback?
        get() = this@StrictTwaLauncher.callback

      override val browserConnection: TwaBrowserConnection
        get() = this@StrictTwaLauncher.browserConnection

      override val postMessageChannel: TwaPostMessageChannel
        get() = this@StrictTwaLauncher.postMessageChannel

      override fun canLaunchFromActivity(): Boolean =
        this@StrictTwaLauncher.canLaunchFromActivity()

      override fun onDispatched() {
        this@StrictTwaLauncher.onDispatched()
      }

      override fun failLaunch(
        code: String,
        message: String,
        cause: Throwable?,
        fallbackEligible: Boolean
      ) {
        this@StrictTwaLauncher.failLaunch(code, message, cause, fallbackEligible)
      }
    }
  )

  private val browserConnection: TwaBrowserConnection = TwaBrowserConnection(
    appContext = activity.applicationContext,
    timelineProvider = { timeline },
    scheduler = HandlerTwaScheduler(handler),
    host = object : TwaBrowserConnection.Host {
      override val isLaunchSettled: Boolean
        get() = this@StrictTwaLauncher.launchSettled

      override val isDestroyed: Boolean
        get() = this@StrictTwaLauncher.destroyed

      override fun onServiceConnectedAfterLaunch(client: CustomTabsClient) {
        serviceReconnectCoordinator.handle(client)
      }

      override fun onServiceDisconnectedBeforeLaunch() {
        customTabsLauncher.onDisconnectedBeforeLaunch()
      }

      override fun onServiceDisconnectedAfterLaunch() {
        postMessageChannel.onServiceDisconnected()
      }

      override fun onServiceReconnectExhausted(message: String, cause: Throwable?) {
        if (postMessageChannel.isEnabled()) {
          postMessageChannel.recoveryFailed(message, cause)
        }
      }

      override fun onConnectFailure(message: String, cause: Throwable?) {
        if (launchSettled) {
          if (postMessageChannel.isEnabled()) {
            postMessageChannel.recoveryFailed(message, cause)
          }
          return
        }
        customTabsLauncher.onConnectFailure(message, cause)
      }

      override fun onBindRejected() {
        if (launchSettled) {
          if (postMessageChannel.isEnabled()) {
            postMessageChannel.recoveryFailed(
              "Could not reconnect to the browser's Custom Tabs service.",
              null
            )
          }
          browserConnection.unbind()
          return
        }
        customTabsLauncher.onBindRejected()
      }

      override fun onSessionUnavailable() {
        if (launchSettled) {
          if (postMessageChannel.isEnabled()) {
            postMessageChannel.recoveryFailed(
              "The browser could not create a session while restoring PostMessage.",
              null
            )
          }
          return
        }
        customTabsLauncher.onSessionUnavailable()
      }

      override fun onRelationshipValidation(
        relation: Int,
        origin: String,
        result: Boolean
      ) {
        when (relation) {
          CustomTabsService.RELATION_HANDLE_ALL_URLS ->
            twaLauncher.onRelationshipValidation(origin, result)
          CustomTabsService.RELATION_USE_AS_ORIGIN ->
            postMessageChannel.onValidationResult(origin, result)
        }
      }

      override fun onNavigationEvent(signal: NavigationSignal) {
        navigationMonitor.handle(signal)
      }

      override fun onMessageChannelReady() {
        postMessageChannel.onMessageChannelReady()
      }

      override fun onPostMessage(data: String) {
        postMessageChannel.onPostMessage(data)
      }
    }
  )

  private val serviceReconnectCoordinator: TwaServiceReconnectCoordinator =
    TwaServiceReconnectCoordinator(
    browserConnection = browserConnection,
    postMessageChannel = postMessageChannel
  )

  /**
   * Verified TWA launch: binds to [providerPackage], validates
   * `handle_all_urls` for the main and additional origins, then launches.
   */
  fun launch(
    providerPackage: String,
    uri: Uri,
    displayMode: TrustedWebActivityDisplayMode,
    additionalTrustedOrigins: List<String>,
    verificationMode: VerificationMode,
    splashScreen: SplashScreenConfig?,
    postMessageSourceOrigin: String?,
    postMessageTargetOrigin: String?,
    postMessageAutoReconnect: Boolean,
    callback: Callback
  ) {
    prepareLaunch(
      providerPackage,
      uri,
      verificationMode,
      postMessageSourceOrigin,
      postMessageTargetOrigin,
      postMessageAutoReconnect,
      callback
    )
    this.displayMode = displayMode
    this.additionalTrustedOrigins = additionalTrustedOrigins

    if (originOf(uri) == null) {
      failLaunch(
        "ERR_TWA_INVALID_URL",
        "Only absolute HTTPS URLs can be opened in a Trusted Web Activity.",
        null,
        fallbackEligible = false
      )
      return
    }

    browserConnection.connect(providerPackage) { newSession ->
      postMessageChannel.submitValidation(newSession)
      twaLauncher.start(
        providerPackage = providerPackage,
        uri = uri,
        verificationMode = verificationMode,
        splashScreen = splashScreen,
        session = newSession
      )
    }
  }

  /**
   * Custom Tabs fallback launch: binds to [providerPackage] and opens the URL
   * with visible browser chrome. PostMessage uses the same session machinery.
   */
  fun launchCustomTabs(
    providerPackage: String,
    uri: Uri,
    postMessageSourceOrigin: String?,
    postMessageTargetOrigin: String?,
    postMessageAutoReconnect: Boolean,
    callback: Callback
  ) {
    prepareLaunch(
      providerPackage,
      uri,
      VerificationMode.PERMISSIVE,
      postMessageSourceOrigin,
      postMessageTargetOrigin,
      postMessageAutoReconnect,
      callback
    )
    customTabsLauncher.start(providerPackage, uri)
  }

  fun postMessage(message: String): Int? = postMessageChannel.postMessage(message)

  fun onPostMessageDeliveryFailed(message: String) {
    postMessageChannel.onPostMessageFailure(message)
  }

  fun isPostMessageReady(): Boolean = postMessageChannel.isReady()

  /** Re-checks the PostMessage connection when the host returns to foreground. */
  fun onForeground() {
    if (!isDeviceInteractive()) {
      return
    }
    if (postMessageChannel.onDeviceInteractive()) {
      return
    }
    serviceReconnectCoordinator.onForeground()
  }

  private fun onDeviceInteractive() {
    if (destroyed) {
      return
    }
    if (postMessageChannel.onDeviceInteractive()) {
      return
    }
    serviceReconnectCoordinator.onForeground()
  }

  private fun isDeviceInteractive(): Boolean {
    val power = activity.getSystemService(Context.POWER_SERVICE) as? PowerManager
    val keyguard =
      activity.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
    return (power?.isInteractive ?: true) && (keyguard?.isKeyguardLocked != true)
  }

  private fun registerInteractivityReceiver() {
    if (interactivityReceiverRegistered || destroyed) {
      return
    }
    val filter = IntentFilter().apply {
      addAction(Intent.ACTION_USER_PRESENT)
      addAction(Intent.ACTION_SCREEN_ON)
    }
    runCatching {
      ContextCompat.registerReceiver(
        activity.applicationContext,
        interactivityReceiver,
        filter,
        ContextCompat.RECEIVER_NOT_EXPORTED
      )
      interactivityReceiverRegistered = true
    }.onFailure {
      Log.w(TAG, "Could not observe screen unlock events.", it)
    }
  }

  private fun unregisterInteractivityReceiver() {
    if (!interactivityReceiverRegistered) {
      return
    }
    interactivityReceiverRegistered = false
    runCatching {
      activity.applicationContext.unregisterReceiver(interactivityReceiver)
    }
  }

  /**
   * Releases the browser connection and rejects a launch that has not settled
   * so a Promise is never abandoned.
   */
  fun destroy() {
    unregisterInteractivityReceiver()
    postMessageChannel.destroy()
    val wasPending = !launchSettled

    destroyed = true
    launchSettled = true
    browserConnection.unbind()
    browserConnection.clearSession()

    if (wasPending) {
      Log.i(TAG, "The launch was cancelled before it settled; rejecting it.")
      callback?.onError(
        "ERR_TWA_LAUNCH_CANCELLED",
        "The launch was cancelled before it completed, usually because another launch " +
          "started or the module was destroyed.",
        null,
        fallbackEligible = false
      )
    }

    callback = null
  }

  private fun prepareLaunch(
    providerPackage: String,
    uri: Uri,
    verificationMode: VerificationMode,
    postMessageSourceOrigin: String?,
    postMessageTargetOrigin: String?,
    postMessageAutoReconnect: Boolean,
    callback: Callback
  ) {
    unregisterInteractivityReceiver()
    destroyed = false
    launchSettled = false
    this.providerPackage = providerPackage
    this.uri = uri
    this.verificationMode = verificationMode
    this.displayMode = null
    this.additionalTrustedOrigins = emptyList()
    this.callback = callback
    this.timeline = LaunchTimeline()

    postMessageChannel.reset(
      postMessageSourceOrigin,
      postMessageTargetOrigin,
      postMessageAutoReconnect
    )
    twaLauncher.reset()
    customTabsLauncher.reset()
  }

  private fun launchValidated(session: CustomTabsSession, splashParams: Bundle?) {
    if (launchSettled) return
    val uri = uri
    val displayMode = displayMode
    val providerPackage = providerPackage
    if (uri == null || displayMode == null || providerPackage == null) {
      failLaunch(
        "ERR_TWA_LAUNCH_FAILED",
        "The Trusted Web Activity could not be prepared.",
        null,
        fallbackEligible = true
      )
      return
    }

    if (!canLaunchFromActivity()) {
      failLaunch(
        "ERR_TWA_NO_ACTIVITY",
        "The Activity that requested the launch is no longer available.",
        null,
        fallbackEligible = false
      )
      return
    }

    try {
      intentDispatcher.launchTrustedWebActivity(
        uri = uri,
        displayMode = displayMode,
        additionalTrustedOrigins = additionalTrustedOrigins,
        splashParams = splashParams,
        session = session,
        providerPackage = providerPackage
      ) {
        timeline.mark("dispatch")
        Log.i(
          TAG,
          "Dispatching the TWA intent: provider=$providerPackage, url=$uri, " +
            "splash=${splashParams != null}, timeline=${timeline.summary()}"
        )
      }

      Log.i(
        TAG,
        "TWA intent accepted by the system after ${timeline.elapsedMs()}ms. " +
          "Waiting for browser navigation callbacks."
      )
      onDispatched()
    } catch (error: Exception) {
      Log.e(TAG, "The TWA intent could not be launched.", error)
      failLaunch(
        "ERR_TWA_LAUNCH_FAILED",
        error.message ?: "The Trusted Web Activity could not be launched.",
        error,
        fallbackEligible = true
      )
    }
  }

  private fun onDispatched() {
    if (launchSettled) return
    launchSettled = true
    postMessageChannel.onLaunchSettled()
    if (postMessageChannel.isEnabled()) {
      registerInteractivityReceiver()
    }
    callback?.onLaunched()
  }

  /**
   * A finishing or destroyed Activity cannot host a new one. Falling back would
   * fail the same way, so a dead Activity is not fallback-eligible.
   */
  private fun canLaunchFromActivity(): Boolean =
    !activity.isFinishing && !activity.isDestroyed

  private fun failLaunch(
    code: String,
    message: String,
    cause: Throwable?,
    fallbackEligible: Boolean
  ) {
    if (launchSettled) {
      return
    }
    launchSettled = true
    unregisterInteractivityReceiver()
    browserConnection.unbind()
    browserConnection.clearSession()

    Log.w(TAG, "Launch failed: $code: $message (timeline=${timeline.summary()})", cause)

    // Keep the callback alive: PostMessage validation results may still arrive
    // after the launch has failed and must reach JS.
    callback?.onError(code, message, cause, fallbackEligible)
  }

  private companion object {
    const val TAG = "ExpoTwaBridge"
  }
}
