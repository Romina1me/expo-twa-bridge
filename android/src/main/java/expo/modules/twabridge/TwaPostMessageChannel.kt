package expo.modules.twabridge

import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.browser.customtabs.CustomTabsService
import androidx.browser.customtabs.CustomTabsSession

/**
 * Owns the PostMessage channel state and its lifecycle: origin validation,
 * channel requests, navigation-driven reconnects and service recovery.
 *
 * All transitions are event-driven. There are no channel timeout or grace
 * timers: a channel is requested when validation and navigation (or a recovery
 * session) say it is safe to request one, and readiness is reported only by the
 * browser's `onMessageChannelReady` callback.
 */
internal class TwaPostMessageChannel(
  private val sessionProvider: () -> CustomTabsSession?,
  private val callbackProvider: () -> StrictTwaLauncher.Callback?,
  private val launchSettledProvider: () -> Boolean,
  private val destroyedProvider: () -> Boolean
) {
  private var sourceOrigin: String? = null
  private var targetOrigin: String? = null
  private var autoReconnect = false
  private var validationRequested = false
  private var validationComplete = false
  private var validated = false
  private var navigationFinished = false
  private var channelRequested = false
  private var channelReady = false
  private var channelErrorEmitted = false
  private var channelClosedEmitted = false

  /**
   * A disconnect in the gap after a navigation closed the old port must not
   * report the same channel as closed twice. The flag clears only once a fresh
   * channel becomes ready.
   */
  private var channelCloseReportedUntilReady = false

  /**
   * Set when a disconnect, failed validation or foreground check leaves the
   * channel in a state the next reconnect or resume should rebuild.
   */
  private var pendingServiceRecovery = false
  private var sessionRecoveryInProgress = false

  /** Resets every channel fact for a new launch. Never reports events. */
  fun reset(sourceOrigin: String?, targetOrigin: String?, autoReconnect: Boolean) {
    this.sourceOrigin = sourceOrigin
    this.targetOrigin = targetOrigin
    this.autoReconnect = autoReconnect
    validationRequested = false
    validationComplete = false
    validated = false
    navigationFinished = false
    channelRequested = false
    channelReady = false
    channelErrorEmitted = false
    channelClosedEmitted = false
    channelCloseReportedUntilReady = false
    pendingServiceRecovery = false
    sessionRecoveryInProgress = false
  }

  fun isEnabled(): Boolean = sourceOrigin != null && targetOrigin != null

  fun isReady(): Boolean = channelReady && !channelClosedEmitted

  fun isRecoveryInProgress(): Boolean = sessionRecoveryInProgress

  fun status(): PostMessageChannelStatus = when {
    !isEnabled() -> PostMessageChannelStatus.DISABLED
    sessionRecoveryInProgress -> PostMessageChannelStatus.RECOVERING
    pendingServiceRecovery -> PostMessageChannelStatus.SESSION_INVALIDATED
    isReady() -> PostMessageChannelStatus.CHANNEL_READY
    validationComplete && !validated -> PostMessageChannelStatus.VALIDATION_FAILED
    channelErrorEmitted -> PostMessageChannelStatus.CHANNEL_FAILED
    channelRequested -> PostMessageChannelStatus.CHANNEL_PENDING
    channelClosedEmitted -> PostMessageChannelStatus.CHANNEL_CLOSED
    validationRequested && !validationComplete -> PostMessageChannelStatus.VALIDATION_PENDING
    else -> PostMessageChannelStatus.IDLE
  }

  /** Sends a message through the existing session, or null when not ready. */
  fun postMessage(message: String): Int? {
    if (!channelReady || channelClosedEmitted) {
      return null
    }
    val currentSession = sessionProvider() ?: return null
    return currentSession.postMessage(message, null)
  }

  fun submitValidation(currentSession: CustomTabsSession) {
    if (!isEnabled() || validationRequested || validationComplete) {
      return
    }
    val sourceOrigin = sourceOrigin ?: return
    validationRequested = true
    val submitted = try {
      currentSession.validateRelationship(
        CustomTabsService.RELATION_USE_AS_ORIGIN,
        Uri.parse(sourceOrigin),
        null
      )
    } catch (error: Exception) {
      emitChannelError(
        "ERR_TWA_POSTMESSAGE_UNAVAILABLE",
        error.message ?: "The browser rejected PostMessage origin validation for $sourceOrigin.",
        error
      )
      false
    }
    if (!submitted && !channelErrorEmitted) {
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
      pendingServiceRecovery = false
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
    val currentSession = sessionProvider()
    if (isEnabled() && currentSession != null && !validated && channelErrorEmitted) {
      // A later navigation is a fresh opportunity to validate the origin. The
      // previous failure is not terminal; reset it and try once on the current
      // session instead of waiting for a foreground event.
      validationRequested = false
      validationComplete = false
      validated = false
      channelErrorEmitted = false
      submitValidation(currentSession)
      return
    }
    if (isEnabled() &&
      currentSession != null &&
      validated &&
      channelErrorEmitted &&
      !channelRequested &&
      !channelReady
    ) {
      // Validation succeeded earlier but the channel request failed. A new
      // navigation re-arms the request once, without creating a new session.
      channelErrorEmitted = false
      channelClosedEmitted = false
      maybeRequestChannel()
      return
    }
    if (shouldReconnect()) {
      reconnectChannel()
    } else {
      maybeRequestChannel()
    }
  }

  /** Called once the launch has settled so a previously completed validation
   * can request its channel without waiting for another navigation event. */
  fun onLaunchSettled() {
    maybeRequestChannel()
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

    channelCloseReportedUntilReady = false
    channelReady = true
    pendingServiceRecovery = false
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
   * Marks the channel for recovery without reporting it as closed. The
   * browser session is gone, but the app-level channel is restored silently
   * when the service reconnects or the host returns to the foreground.
   */
  fun onServiceDisconnected() {
    val hadChannelState = channelReady ||
      channelRequested ||
      validationRequested ||
      validationComplete ||
      channelErrorEmitted ||
      channelClosedEmitted
    channelReady = false
    sessionRecoveryInProgress = false
    callbackProvider()?.onServiceDisconnected()

    pendingServiceRecovery = isEnabled() &&
      !destroyedProvider() &&
      callbackProvider() != null &&
      launchSettledProvider() &&
      (hadChannelState || navigationFinished)
    if (pendingServiceRecovery) {
      Log.i(
        TAG,
        "The PostMessage channel was interrupted by the disconnect; it will be " +
          "restored on the next service connection."
      )
    }
  }

  fun shouldRecoverSessionAfterDisconnect(): Boolean =
    PostMessageServiceRecoveryPolicy.shouldRecover(
      PostMessageServiceRecoveryState(
        channelInterrupted = pendingServiceRecovery,
        launchSettled = launchSettledProvider(),
        postMessageEnabled = isEnabled(),
        callbackAvailable = callbackProvider() != null,
        destroyed = destroyedProvider()
      )
    )

  /**
   * Records that a live session/service is no longer usable and asks the next
   * service connection to rebuild it.
   */
  fun markServiceRecoveryNeeded(): Boolean {
    if (!isEnabled() ||
      destroyedProvider() ||
      !launchSettledProvider() ||
      callbackProvider() == null
    ) {
      return false
    }
    pendingServiceRecovery = true
    return true
  }

  fun needsForegroundRecovery(
    serviceConnected: Boolean,
    sessionAvailable: Boolean
  ): Boolean =
    PostMessageForegroundPolicy.shouldRecover(
      PostMessageForegroundState(
        launchSettled = launchSettledProvider(),
        postMessageEnabled = isEnabled(),
        callbackAvailable = callbackProvider() != null,
        destroyed = destroyedProvider(),
        serviceConnected = serviceConnected,
        sessionAvailable = sessionAvailable,
        channelReady = isReady(),
        channelRequested = channelRequested,
        channelErrored = channelErrorEmitted,
        channelClosed = channelClosedEmitted && !channelErrorEmitted,
        validationPending = validationRequested && !validationComplete,
        validationFailed = validationComplete && !validated,
        navigationFinished = navigationFinished,
        recoveryInProgress = sessionRecoveryInProgress
      )
    )

  /**
   * Clears the channel state that belonged to the disconnected session while
   * keeping page-level facts (`navigationFinished`). Every failure latch is
   * cleared because the new attempt gets a fresh session and validation result.
   */
  fun beginRecovery(): Boolean {
    if (!isEnabled() || destroyedProvider() || !launchSettledProvider()) {
      return false
    }
    pendingServiceRecovery = false
    sessionRecoveryInProgress = true
    channelReady = false
    channelRequested = false
    channelClosedEmitted = false
    channelErrorEmitted = false
    validationRequested = false
    validationComplete = false
    validated = false
    return true
  }

  fun recoveryFailed(message: String, cause: Throwable?) {
    sessionRecoveryInProgress = false
    if (!isEnabled()) {
      pendingServiceRecovery = false
      return
    }
    if (!channelErrorEmitted) {
      // A navigation close is separate from a failed recovery.
      channelClosedEmitted = false
      emitChannelError("ERR_TWA_POSTMESSAGE_UNAVAILABLE", message, cause)
    }
    pendingServiceRecovery = !destroyedProvider() &&
      callbackProvider() != null &&
      launchSettledProvider()
  }

  /**
   * Stops the channel for destruction and returns whether it had been active,
   * so the caller can decide to report `onChannelClosed`.
   */
  fun destroy(): Boolean {
    val wasChannelActive = isEnabled() && (channelReady || channelRequested)
    pendingServiceRecovery = false
    sessionRecoveryInProgress = false
    channelReady = false
    return wasChannelActive
  }

  fun emitChannelError(code: String, message: String, cause: Throwable?) {
    if (channelErrorEmitted || channelClosedEmitted) {
      return
    }
    channelErrorEmitted = true
    sessionRecoveryInProgress = false
    Log.w(TAG, "$code: $message", cause)
    callbackProvider()?.onChannelError(code, message)
  }

  fun emitChannelClosed() {
    if (
      channelClosedEmitted ||
      channelErrorEmitted ||
      channelCloseReportedUntilReady
    ) {
      return
    }
    if (!channelReady && !channelRequested) {
      return
    }
    channelClosedEmitted = true
    channelCloseReportedUntilReady = true
    Log.i(TAG, "PostMessage channel closed.")
    callbackProvider()?.onChannelClosed()
  }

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
   * navigation that just finished. The browser discarded the old port, so
   * `onChannelClosed` is reported before the new `onChannelReady`.
   */
  private fun reconnectChannel() {
    if (!shouldReconnect()) {
      maybeRequestChannel()
      return
    }

    Log.i(TAG, "PostMessage channel closed by navigation; reconnecting.")
    emitChannelClosed()
    channelReady = false
    channelRequested = false
    channelClosedEmitted = false
    requestChannel()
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
    if (!isEnabled() || !validated) {
      return
    }
    if (!navigationFinished && !sessionRecoveryInProgress) {
      return
    }
    requestChannel()
  }

  private fun requestChannel() {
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
      channelRequested = false
      emitChannelError(
        "ERR_TWA_POSTMESSAGE_UNAVAILABLE",
        error.message ?: "The browser rejected the PostMessage channel request.",
        error
      )
      return
    }

    if (!accepted) {
      channelRequested = false
      emitChannelError(
        "ERR_TWA_POSTMESSAGE_UNAVAILABLE",
        "The browser rejected the PostMessage channel request. Ensure " +
          "androidx.browser.customtabs.PostMessageService is declared and the browser " +
          "supports TWA PostMessage (Chrome 115+).",
        null
      )
      return
    }

    Log.i(
      TAG,
      "Requested PostMessage channel: source=$sourceOrigin target=$targetOrigin" +
        if (sessionRecoveryInProgress) " (recovery)" else ""
    )
  }

  private companion object {
    const val TAG = "ExpoTwaBridge"
  }
}
