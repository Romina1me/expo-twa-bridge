package expo.modules.twabridge

import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.util.Log
import androidx.browser.customtabs.CustomTabsService
import androidx.browser.customtabs.CustomTabsSession

/**
 * Owns the PostMessage channel state and its lifecycle: origin validation,
 * channel requests, navigation-driven reconnects and service-recovery.
 *
 * The browser session itself belongs to the connection; this class only reads
 * it through [sessionProvider] and reports events through [callbackProvider].
 */
internal class TwaPostMessageChannel(
  private val handler: Handler,
  private val sessionProvider: () -> CustomTabsSession?,
  private val callbackProvider: () -> StrictTwaLauncher.Callback?,
  private val launchSettledProvider: () -> Boolean,
  private val destroyedProvider: () -> Boolean
) {
  private var sourceOrigin: String? = null
  private var targetOrigin: String? = null
  private var autoReconnect = false
  private var validationComplete = false
  private var validated = false
  private var navigationFinished = false
  private var channelRequested = false
  private var channelReady = false
  private var channelErrorEmitted = false
  private var channelClosedEmitted = false

  /**
   * Set when a service disconnect interrupts a channel that was already open,
   * so the next `onServiceConnected` can rebuild the session instead of being
   * discarded.
   */
  private var pendingServiceRecovery = false
  private var sessionRecoveryInProgress = false

  private val channelTimeoutRunnable = Runnable {
    emitChannelError(
      "ERR_TWA_POSTMESSAGE_TIMEOUT",
      "The PostMessage channel was not ready within ${CHANNEL_TIMEOUT_MS / 1000} seconds. " +
        "Check that the origin has the use_as_origin Digital Asset Links relation, the " +
        "PostMessageService is declared, and Chrome 115+ is used.",
      null
    )
  }

  /** Resets every channel fact for a new launch. Never reports events. */
  fun reset(sourceOrigin: String?, targetOrigin: String?, autoReconnect: Boolean) {
    handler.removeCallbacks(channelTimeoutRunnable)
    this.sourceOrigin = sourceOrigin
    this.targetOrigin = targetOrigin
    this.autoReconnect = autoReconnect
    validationComplete = false
    validated = false
    navigationFinished = false
    channelRequested = false
    channelReady = false
    channelErrorEmitted = false
    channelClosedEmitted = false
    pendingServiceRecovery = false
    sessionRecoveryInProgress = false
  }

  fun isEnabled(): Boolean = sourceOrigin != null && targetOrigin != null

  fun isReady(): Boolean = channelReady && !channelClosedEmitted

  fun isRecoveryInProgress(): Boolean = sessionRecoveryInProgress

  /** Sends a message through the existing session, or null when not ready. */
  fun postMessage(message: String): Int? {
    if (!channelReady || channelClosedEmitted) {
      return null
    }
    val currentSession = sessionProvider() ?: return null
    return currentSession.postMessage(message, null)
  }

  fun submitValidation(currentSession: CustomTabsSession) {
    if (!isEnabled()) {
      return
    }
    val sourceOrigin = sourceOrigin ?: return
    val submitted = currentSession.validateRelationship(
      CustomTabsService.RELATION_USE_AS_ORIGIN,
      Uri.parse(sourceOrigin),
      null
    )
    if (!submitted) {
      emitChannelError(
        "ERR_TWA_POSTMESSAGE_UNAVAILABLE",
        "The browser rejected PostMessage origin validation for $sourceOrigin.",
        null
      )
    }
  }

  fun onValidationResult(origin: String, validated: Boolean) {
    val sourceOrigin = sourceOrigin ?: return
    if (!origin.equals(sourceOrigin, ignoreCase = true) || validationComplete) {
      return
    }

    validationComplete = true
    this.validated = validated
    Log.i(TAG, "PostMessage use_as_origin result for $origin: validated=$validated")

    if (!validated) {
      emitChannelError(
        "ERR_TWA_POSTMESSAGE_VERIFICATION_FAILED",
        "Digital Asset Links verification failed for $origin with the " +
          "delegate_permission/common.use_as_origin relation required by PostMessage.",
        null
      )
      return
    }

    maybeRequestChannel()
  }

  fun onNavigationFinished() {
    navigationFinished = true
    if (shouldReconnect()) {
      reconnectChannel()
    } else {
      maybeRequestChannel()
    }
  }

  fun onMessageChannelReady() {
    if (
      !isEnabled() ||
      !channelRequested ||
      channelReady ||
      channelClosedEmitted ||
      channelErrorEmitted
    ) {
      return
    }

    handler.removeCallbacks(channelTimeoutRunnable)
    channelReady = true
    sessionRecoveryInProgress = false
    Log.i(TAG, "PostMessage channel ready.")
    callbackProvider()?.onChannelReady()
  }

  fun onPostMessage(message: String) {
    if (!isEnabled() || !channelReady || channelClosedEmitted) {
      return
    }

    Log.i(TAG, "PostMessage received (${message.length} chars).")
    callbackProvider()?.onMessage(message)
  }

  /**
   * Reports the disconnect and records whether the channel is worth rebuilding
   * when the Custom Tabs service reconnects.
   */
  fun onServiceDisconnected() {
    val channelWasReady = channelReady
    val recoveryWasInProgress = sessionRecoveryInProgress
    channelReady = false
    // A disconnect during recovery cancels that attempt. Its pending retry
    // must not create a session on the dead client, but the intent is kept
    // so the next reconnect can try again.
    sessionRecoveryInProgress = false
    callbackProvider()?.onServiceDisconnected()
    emitChannelClosed()

    // Only an already-open channel (or a recovery that was interrupted
    // before it became ready) is worth rebuilding: the initial request
    // belongs to the launch path, and a terminal error must not be retried.
    pendingServiceRecovery =
      (channelWasReady || recoveryWasInProgress) && !channelErrorEmitted
    if (pendingServiceRecovery) {
      Log.i(
        TAG,
        "The PostMessage channel was interrupted by the disconnect; it will be " +
          "restored if the Custom Tabs service reconnects."
      )
    }
  }

  fun shouldRecoverSessionAfterDisconnect(): Boolean =
    PostMessageServiceRecoveryPolicy.shouldRecover(
      PostMessageServiceRecoveryState(
        channelInterrupted = pendingServiceRecovery,
        launchSettled = launchSettledProvider(),
        postMessageEnabled = isEnabled(),
        channelErrored = channelErrorEmitted,
        callbackAvailable = callbackProvider() != null,
        destroyed = destroyedProvider()
      )
    )

  /**
   * Clears the channel state that belonged to the disconnected session while
   * keeping the page-level facts (`navigationFinished`, the verified origins).
   * `channelClosedEmitted` is reset silently: the app already saw
   * `onChannelClosed` when the service disconnected.
   */
  fun beginRecovery() {
    pendingServiceRecovery = false
    sessionRecoveryInProgress = true

    handler.removeCallbacks(channelTimeoutRunnable)
    channelReady = false
    channelRequested = false
    channelClosedEmitted = false
    validationComplete = false
    validated = false
    armTimeout()
  }

  fun recoveryFailed(message: String, cause: Throwable?) {
    sessionRecoveryInProgress = false
    emitChannelError("ERR_TWA_POSTMESSAGE_UNAVAILABLE", message, cause)
  }

  /** Schedules the channel readiness deadline after the launch settled. */
  fun armTimeout() {
    handler.postDelayed(channelTimeoutRunnable, CHANNEL_TIMEOUT_MS)
  }

  fun cancelTimeout() {
    handler.removeCallbacks(channelTimeoutRunnable)
  }

  /**
   * Stops the channel for destruction and returns whether it had been active,
   * so the caller can decide to report `onChannelClosed`.
   */
  fun destroy(): Boolean {
    val wasChannelActive = isEnabled() && (channelReady || channelRequested)
    pendingServiceRecovery = false
    sessionRecoveryInProgress = false
    handler.removeCallbacks(channelTimeoutRunnable)
    channelReady = false
    return wasChannelActive
  }

  fun emitChannelError(code: String, message: String, cause: Throwable?) {
    if (channelErrorEmitted || channelClosedEmitted) {
      return
    }
    channelErrorEmitted = true
    sessionRecoveryInProgress = false
    handler.removeCallbacks(channelTimeoutRunnable)
    Log.w(TAG, "$code: $message", cause)
    callbackProvider()?.onChannelError(code, message)
  }

  fun emitChannelClosed() {
    // Any close path invalidates the pending readiness deadline, even when no
    // channel event has to be reported.
    handler.removeCallbacks(channelTimeoutRunnable)
    if (channelClosedEmitted || channelErrorEmitted) {
      return
    }
    if (!channelReady && !channelRequested) {
      return
    }
    channelClosedEmitted = true
    Log.i(TAG, "PostMessage channel closed.")
    callbackProvider()?.onChannelClosed()
  }

  /**
   * Returns whether the finished navigation should re-open a channel that the
   * browser closed on a previous document.
   *
   * Chrome closes the channel whenever the page commits a cross-document
   * navigation and expects the client to request a new one for the new
   * document. Only re-request when the channel was previously open and no
   * terminal failure was reported, so a rejected channel is never retried and
   * a healthy channel is never torn down by an unrelated navigation event.
   */
  private fun shouldReconnect(): Boolean =
    PostMessageReconnectPolicy.shouldReconnect(
      PostMessageChannelState(
        autoReconnect = autoReconnect,
        launchSettled = launchSettledProvider(),
        postMessageEnabled = isEnabled(),
        validated = validated,
        channelReady = channelReady,
        channelErrored = channelErrorEmitted
      )
    )

  /**
   * Re-requests the PostMessage channel for the document loaded by the
   * navigation that just finished.
   *
   * The browser discards the old port on the new document, so the page gets a
   * fresh `MessagePort` and a new `onChannelReady`. `onChannelClosed` is
   * emitted first so apps can observe the gap instead of writing into a dead
   * channel.
   */
  private fun reconnectChannel() {
    if (!shouldReconnect()) {
      maybeRequestChannel()
      return
    }

    val currentSession = sessionProvider() ?: return
    val sourceOrigin = sourceOrigin ?: return
    val targetOrigin = targetOrigin ?: return

    Log.i(TAG, "PostMessage channel closed by navigation; reconnecting.")

    // Report the old channel as closed, then re-arm the latches so the new
    // channel can become ready. This is not a terminal state: the flags below
    // are cleared again so `onMessageChannelReady` is accepted for the new
    // document.
    emitChannelClosed()
    channelReady = false
    channelRequested = false
    channelClosedEmitted = false

    handler.removeCallbacks(channelTimeoutRunnable)
    armTimeout()

    channelRequested = true

    val accepted = try {
      currentSession.requestPostMessageChannel(
        Uri.parse(sourceOrigin),
        Uri.parse(targetOrigin),
        Bundle()
      )
    } catch (error: Exception) {
      emitChannelError(
        "ERR_TWA_POSTMESSAGE_UNAVAILABLE",
        error.message ?: "The browser rejected the PostMessage channel request.",
        error
      )
      return
    }

    if (!accepted) {
      emitChannelError(
        "ERR_TWA_POSTMESSAGE_UNAVAILABLE",
        "The browser rejected the PostMessage channel request while reconnecting. " +
          "Ensure androidx.browser.customtabs.PostMessageService is declared and the browser " +
          "supports TWA PostMessage (Chrome 115+).",
        null
      )
      return
    }

    Log.i(TAG, "Re-requested PostMessage channel: source=$sourceOrigin target=$targetOrigin")
  }

  private fun maybeRequestChannel() {
    if (
      !launchSettledProvider() ||
      channelRequested ||
      channelReady ||
      channelErrorEmitted ||
      channelClosedEmitted
    ) {
      return
    }
    if (!isEnabled() || !validated || !navigationFinished) {
      return
    }

    val currentSession = sessionProvider() ?: return
    val sourceOrigin = sourceOrigin ?: return
    val targetOrigin = targetOrigin ?: return

    channelRequested = true

    val accepted = try {
      currentSession.requestPostMessageChannel(
        Uri.parse(sourceOrigin),
        Uri.parse(targetOrigin),
        Bundle()
      )
    } catch (error: Exception) {
      emitChannelError(
        "ERR_TWA_POSTMESSAGE_UNAVAILABLE",
        error.message ?: "The browser rejected the PostMessage channel request.",
        error
      )
      return
    }

    if (!accepted) {
      emitChannelError(
        "ERR_TWA_POSTMESSAGE_UNAVAILABLE",
        "The browser rejected the PostMessage channel request. Ensure " +
          "androidx.browser.customtabs.PostMessageService is declared and the browser " +
          "supports TWA PostMessage (Chrome 115+).",
        null
      )
      return
    }

    Log.i(TAG, "Requested PostMessage channel: source=$sourceOrigin target=$targetOrigin")
  }

  private companion object {
    const val CHANNEL_TIMEOUT_MS = 25_000L
  }
}
