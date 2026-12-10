package expo.modules.twabridge

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.util.Log
import androidx.browser.customtabs.CustomTabsCallback
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsService
import androidx.browser.customtabs.CustomTabsServiceConnection
import androidx.browser.customtabs.CustomTabsSession

/**
 * Owns the Custom Tabs service binding and the browser session for both the TWA
 * launch, the Custom Tabs fallback launch and the PostMessage channel.
 *
 * The binding deliberately preserves process priority. The browser is about to
 * be launched, and `bindCustomTabsService` sets `BIND_WAIVE_PRIORITY`, which
 * tells the OS this binding does not keep the browser process important. On
 * memory-aggressive devices the browser can then be reclaimed between the bind
 * and the intent dispatch, which shows up as a TWA window that opens and never
 * paints. `bindCustomTabsServicePreservePriority` is the same call without that
 * flag, and is what android-browser-helper's own `TwaLauncher` uses for exactly
 * this reason.
 */
internal class TwaBrowserConnection(
  private val appContext: Context,
  private val handler: Handler,
  private val timelineProvider: () -> LaunchTimeline,
  private val host: Host
) {
  internal interface Host {
    val isLaunchSettled: Boolean
    val isDestroyed: Boolean

    fun isSessionRecoveryInProgress(): Boolean
    fun onServiceConnectedAfterLaunch(client: CustomTabsClient)
    fun onServiceDisconnectedBeforeLaunch()
    fun onServiceDisconnectedAfterLaunch()
    fun onConnectFailure(message: String, cause: Throwable?)
    fun onBindRejected()
    fun onSessionUnavailable(recovering: Boolean)
    fun onRelationshipValidation(relation: Int, origin: String, result: Boolean)
    fun onNavigationEvent(signal: NavigationSignal)
    fun onMessageChannelReady()
    fun onPostMessage(data: String)
  }

  private var connection: CustomTabsServiceConnection? = null

  var session: CustomTabsSession? = null
    private set

  /**
   * Monotonic id for the session callback. A disconnect bumps it so callbacks
   * queued by the dead session cannot resurrect channel state for the next one.
   */
  private var sessionGeneration = 0

  /**
   * Binds the browser's Custom Tabs service and hands a ready session to
   * [onSession]. Bind, warmup and session creation failures reject the launch
   * as fallback-eligible browser problems.
   */
  fun connect(providerPackage: String, onSession: (CustomTabsSession) -> Unit) {
    val serviceConnection = object : CustomTabsServiceConnection() {
      override fun onCustomTabsServiceConnected(name: ComponentName, client: CustomTabsClient) {
        val timeline = timelineProvider()
        timeline.mark("connected")
        Log.i(
          TAG,
          "Custom Tabs service connected: component=${name.flattenToShortString()}, " +
            "elapsed=${timeline.elapsedMs()}ms"
        )

        if (host.isLaunchSettled) {
          host.onServiceConnectedAfterLaunch(client)
          return
        }

        try {
          // warmup() is only a performance hint and browsers are allowed to
          // reject it, so a false result must not abort the launch. It is
          // requested before the session and any validateRelationship call:
          // Chrome requires warmup to have been called before validating a
          // relationship, and validating too early is a plausible source of a
          // spurious first cold-start negative.
          val warmed = runCatching { client.warmup(0) }.getOrDefault(false)
          timeline.mark("warmup")
          Log.i(TAG, "Custom Tabs warmup requested: accepted=$warmed")
          createSession(client, attempt = 1, onSession = onSession)
        } catch (error: Exception) {
          host.onConnectFailure(
            error.message ?: "The Trusted Web Activity could not be prepared.",
            error
          )
        }
      }

      override fun onServiceDisconnected(name: ComponentName) {
        Log.w(TAG, "Custom Tabs service disconnected: component=${name.flattenToShortString()}")
        timelineProvider().mark("disconnected")

        // The dead session's queued callbacks must not touch the state of the
        // session created after a reconnect.
        sessionGeneration += 1

        if (!host.isLaunchSettled) {
          host.onServiceDisconnectedBeforeLaunch()
          return
        }

        session = null
        host.onServiceDisconnectedAfterLaunch()
      }
    }

    connection = serviceConnection

    val bound = try {
      CustomTabsClient.bindCustomTabsServicePreservePriority(
        appContext,
        providerPackage,
        serviceConnection
      )
    } catch (error: Exception) {
      host.onConnectFailure(
        error.message ?: "Could not bind to the browser's Custom Tabs service.",
        error
      )
      return
    }

    Log.i(
      TAG,
      "Bound to the $providerPackage Custom Tabs service: accepted=$bound (priority preserved)"
    )

    if (!bound) {
      host.onBindRejected()
    }
  }

  /**
   * Creates the browser session, retrying a transient `null` result. Some
   * browsers (observed on SDK 35/36 devices) return `null` from `newSession`
   * intermittently, especially right after a process restart, even though a
   * retry succeeds.
   */
  fun createSession(
    client: CustomTabsClient,
    attempt: Int,
    recovering: Boolean = false,
    onSession: (CustomTabsSession) -> Unit
  ) {
    if (host.isDestroyed) {
      unbind()
      return
    }
    if (recovering) {
      if (!host.isSessionRecoveryInProgress()) {
        // A disconnect replaced this attempt. Keep the binding so the next
        // onServiceConnected can start a fresh one.
        Log.i(TAG, "Discarding a stale session recovery attempt.")
        return
      }
    } else if (host.isLaunchSettled) {
      unbind()
      return
    }

    val newSession = requestSession(client)
    if (newSession != null) {
      session = newSession
      val timeline = timelineProvider()
      timeline.mark("session")
      Log.i(
        TAG,
        "Custom Tabs session created after $attempt attempt(s), " +
          "elapsed=${timeline.elapsedMs()}ms"
      )
      onSession(newSession)
      return
    }

    if (attempt >= SESSION_MAX_ATTEMPTS) {
      Log.w(
        TAG,
        "The browser returned a null Custom Tabs session after $attempt attempts."
      )
      host.onSessionUnavailable(recovering)
      return
    }

    Log.i(
      TAG,
      "The browser returned a null Custom Tabs session; retrying " +
        "(${attempt + 1}/$SESSION_MAX_ATTEMPTS)."
    )
    handler.postDelayed(
      {
        if (!host.isDestroyed) {
          if (recovering) {
            if (host.isSessionRecoveryInProgress()) {
              createSession(client, attempt + 1, recovering, onSession)
            }
          } else if (!host.isLaunchSettled) {
            createSession(client, attempt + 1, recovering, onSession)
          }
        }
      },
      SESSION_RETRY_DELAY_MS
    )
  }

  /**
   * Requests a session through the current API first and falls back to the
   * legacy overload when the browser (or an older androidx.browser) does not
   * support it.
   */
  private fun requestSession(client: CustomTabsClient): CustomTabsSession? {
    val generation = ++sessionGeneration
    val callback = createSessionCallback(generation)

    val modern = runCatching { client.newSession(callback, SESSION_ID) }
    modern.getOrNull()?.let { return it }

    return runCatching { client.newSession(callback) }.getOrNull()
  }

  /**
   * Builds the callback for one browser session. The generation lets a stale
   * session's queued callbacks be ignored after a disconnect or a replaced
   * session, so they cannot flip the channel state of the live one.
   */
  private fun createSessionCallback(generation: Int): CustomTabsCallback =
    object : CustomTabsCallback() {
      private fun isCurrent(): Boolean = generation == sessionGeneration

      override fun onRelationshipValidationResult(
        relation: Int,
        requestedOrigin: Uri,
        result: Boolean,
        extras: Bundle?
      ) {
        if (!isCurrent()) return
        val origin = originOf(requestedOrigin) ?: return
        host.onRelationshipValidation(relation, origin, result)
      }

      override fun onNavigationEvent(navigationEvent: Int, extras: Bundle?) {
        if (!isCurrent()) return
        val signal = NavigationSignal.fromNavigationEvent(navigationEvent) ?: return
        host.onNavigationEvent(signal)
      }

      override fun onMessageChannelReady(extras: Bundle?) {
        if (!isCurrent()) return
        host.onMessageChannelReady()
      }

      override fun onPostMessage(message: String, extras: Bundle?) {
        if (!isCurrent()) return
        host.onPostMessage(message)
      }
    }

  fun clearSession() {
    session = null
  }

  /** Invalidates callbacks queued by the current session. */
  fun invalidateSessionGeneration() {
    sessionGeneration += 1
  }

  fun unbind() {
    val currentConnection = connection ?: return
    connection = null
    try {
      appContext.unbindService(currentConnection)
    } catch (_: IllegalArgumentException) {
      // The service was already unbound.
    }
  }

  private companion object {
    // The same stable id used by android-browser-helper's TwaLauncher, so the
    // browser can restore session state across launches/process restarts.
    const val SESSION_ID = 96375
    const val SESSION_MAX_ATTEMPTS = 3
    const val SESSION_RETRY_DELAY_MS = 300L
  }
}
