package expo.modules.twabridge

import android.util.Log
import androidx.browser.customtabs.CustomTabsClient

/**
 * Handles an `onServiceConnected` that arrives after the launch settled. The
 * only useful case is a reconnect that follows a disconnect which closed an
 * open PostMessage channel; rebuilding the session is what makes the TWA
 * usable again without a relaunch.
 */
internal class TwaServiceReconnectCoordinator(
  private val browserConnection: TwaBrowserConnection,
  private val postMessageChannel: TwaPostMessageChannel
) {
  fun handle(client: CustomTabsClient) {
    when {
      postMessageChannel.isRecoveryInProgress() -> Log.i(
        TAG,
        "The Custom Tabs service connected again while a channel recovery is in " +
          "progress; ignoring the duplicate callback."
      )
      postMessageChannel.shouldRecoverSessionAfterDisconnect() -> {
        recoverPostMessageSession(client)
      }
      // A reconnect while a live session already exists is a duplicate
      // callback; unbinding here would tear down the working channel.
      browserConnection.session != null -> Log.i(
        TAG,
        "The Custom Tabs service connected again after the launch settled; " +
          "keeping the active session."
      )
      else -> {
        Log.i(TAG, "The service connected after the launch settled; unbinding.")
        browserConnection.unbind()
      }
    }
  }

  /**
   * Rebuilds the session and requests a fresh PostMessage channel for the page
   * that is already showing. The new session has to re-validate
   * `use_as_origin`; its result drives the channel request, so
   * `onChannelReady` is only emitted once the browser delivers the new port.
   */
  private fun recoverPostMessageSession(client: CustomTabsClient) {
    Log.i(TAG, "Custom Tabs service reconnected; restoring the PostMessage channel.")

    browserConnection.clearSession()
    postMessageChannel.beginRecovery()

    try {
      // warmup() is required before validating a relationship on a fresh
      // session; the result is only a hint and does not gate the recovery.
      val warmed = runCatching { client.warmup(0) }.getOrDefault(false)
      Log.i(TAG, "Custom Tabs warmup requested after reconnect: accepted=$warmed")
      browserConnection.createSession(client, attempt = 1, recovering = true) { newSession ->
        // Recovery stays in progress until the new channel is actually ready,
        // so a disconnect in between is retried on the next reconnect.
        postMessageChannel.submitValidation(newSession)
      }
    } catch (error: Exception) {
      postMessageChannel.recoveryFailed(
        error.message
          ?: "The browser reconnected but the PostMessage channel could not be restored.",
        error
      )
    }
  }
}
