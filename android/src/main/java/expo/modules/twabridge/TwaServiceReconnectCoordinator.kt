package expo.modules.twabridge

import android.util.Log
import androidx.browser.customtabs.CustomTabsClient

/**
 * Restores the PostMessage channel when the Custom Tabs service reconnects or
 * the host Activity returns to the foreground. Recovery is event-driven and
 * does not tear down a healthy binding or channel.
 */
internal class TwaServiceReconnectCoordinator(
  private val browserConnection: TwaBrowserConnection,
  private val postMessageChannel: TwaPostMessageChannel
) {
  fun handle(client: CustomTabsClient) {
    if (browserConnection.session != null) {
      // A reconnect while a live session exists is a duplicate callback; do not
      // tear down the working session or create another channel.
      Log.i(TAG, "The service connected again after launch; keeping the active session.")
      return
    }
    if (client !== browserConnection.client) {
      Log.i(TAG, "Ignoring a reconnect for a replaced browser client.")
      return
    }
    if (postMessageChannel.shouldRecoverSessionAfterDisconnect() ||
      postMessageChannel.markServiceRecoveryNeeded()
    ) {
      recoverPostMessageSession(client)
    } else {
      Log.i(
        TAG,
        "The service connected after launch without requiring session recovery."
      )
    }
  }

  /**
   * Entry point for channel-level recovery (validation timeout, channel init
   * timeout or a stale port). Uses the live service session when possible and
   * otherwise falls back to the bounded service reconnect cycle.
   */
  fun recoverAutomatically(reason: String) {
    if (!postMessageChannel.isEnabled()) {
      return
    }
    Log.w(TAG, "Recovering the PostMessage channel automatically: $reason")
    val client = browserConnection.client
    if (browserConnection.isServiceConnected && client != null) {
      recoverPostMessageSession(client)
      return
    }
    if (!postMessageChannel.markServiceRecoveryNeeded()) {
      return
    }
    if (browserConnection.providerPackage == null) {
      postMessageChannel.recoveryFailed(
        "The browser service is unavailable to restore the PostMessage channel.",
        null
      )
      return
    }
    browserConnection.forceServiceReconnect()
  }

  fun onForeground() {
    // Do not restart a binding that is already waiting for Android's callback.
    if (browserConnection.isBinding) {
      return
    }
    val sessionAvailable = browserConnection.session != null
    val connected = browserConnection.isServiceConnected
    if (!postMessageChannel.needsForegroundRecovery(
        serviceConnected = connected,
        sessionAvailable = sessionAvailable
      )
    ) {
      return
    }

    Log.i(
      TAG,
      "PostMessage channel is not healthy on resume " +
        "(status=${postMessageChannel.status()}); restoring it."
    )

    when {
      connected && browserConnection.client != null -> {
        postMessageChannel.markServiceRecoveryNeeded()
        recoverPostMessageSession(browserConnection.client!!)
      }
      else -> {
        postMessageChannel.markServiceRecoveryNeeded()
        browserConnection.rebind()
      }
    }
  }

  /**
   * Rebuilds the session and requests a fresh PostMessage channel for the page
   * already showing. The new session re-validates `use_as_origin`; a valid
   * result requests the channel immediately without waiting for a replayed
   * `NAVIGATION_FINISHED`.
   */
  private fun recoverPostMessageSession(client: CustomTabsClient) {
    val existingSession = browserConnection.session
    Log.i(TAG, "Restoring the PostMessage channel on the connected service.")
    val recovering = postMessageChannel.beginRecovery() ||
      (existingSession == null && postMessageChannel.restartRecovery())
    if (!recovering) {
      Log.w(TAG, "The PostMessage channel cannot be recovered for this launch.")
      return
    }

    // The browser only delivers onMessageChannelReady to the session that
    // launched the TWA tab. A replacement session created here is not attached
    // to that tab, so recovery must reuse the live session and re-validate it.
    if (existingSession != null) {
      Log.i(TAG, "Reusing the active browser session to restore the channel.")
      postMessageChannel.submitValidation(existingSession)
      return
    }

    browserConnection.clearSession()

    val warmed = runCatching { client.warmup(0) }.getOrDefault(false)
    Log.i(TAG, "Custom Tabs warmup requested during recovery: accepted=$warmed")

    val newSession = browserConnection.createSession(client) { session ->
      postMessageChannel.submitValidation(session)
    }
    if (newSession == null) {
      postMessageChannel.recoveryFailed(
        "The browser reconnected but could not create a session to restore the " +
          "PostMessage channel.",
        null
      )
    }
  }

  private companion object {
    const val TAG = "ExpoTwaBridge"
  }
}
