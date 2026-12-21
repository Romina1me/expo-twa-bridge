package expo.modules.twabridge

import android.util.Log

/**
 * Coordinates PostMessage service/session recovery: the bounded automatic
 * attempt budget, deferred recovery before launch settles, and invalidation of
 * stale state. All methods run under the owning channel's lock.
 */
internal class TwaPostMessageRecovery(
  private val state: TwaPostMessageState,
  private val deadlines: TwaPostMessageDeadlines,
  private val callbackProvider: () -> StrictTwaLauncher.Callback?,
  private val launchSettledProvider: () -> Boolean,
  private val destroyedProvider: () -> Boolean,
  private val isDeviceInteractive: () -> Boolean = { true },
  private val onRecoveryRequired: (String) -> Unit,
  private val emitClosed: () -> Unit,
  private val emitError: (String, String, Throwable?) -> Unit
) {
  val isInProgress: Boolean
    get() = state.sessionRecoveryInProgress

  fun onChannelReady() {
    onRequestAccepted()
    state.automaticRecoveryAttempts = 0
  }

  /**
   * A channel request was accepted and announced without waiting for Chrome's
   * onMessageChannelReady callback. Do not reset the recovery budget here:
   * only a browser callback or a delivered message proves the port exists.
   */
  fun onRequestAccepted() {
    state.pendingServiceRecovery = false
    state.sessionRecoveryInProgress = false
    state.deferredRecoveryReason = null
  }

  /** A real browser callback or delivered message proved the channel works. */
  fun onChannelConfirmed() {
    state.automaticRecoveryAttempts = 0
  }

  fun consumeDeferredRecovery(): Boolean {
    val deferredReason = state.deferredRecoveryReason ?: return false
    if (!launchSettledProvider() || !isDeviceInteractive()) {
      return false
    }
    state.deferredRecoveryReason = null
    if (reserveAutomaticRecovery(deferredReason)) {
      onRecoveryRequired(deferredReason)
    }
    return true
  }

  fun shouldRecoverSessionAfterDisconnect(): Boolean =
    PostMessageServiceRecoveryPolicy.shouldRecover(
      PostMessageServiceRecoveryState(
        channelInterrupted = state.pendingServiceRecovery,
        launchSettled = launchSettledProvider(),
        postMessageEnabled = state.enabled(destroyedProvider()),
        callbackAvailable = callbackProvider() != null,
        destroyed = destroyedProvider()
      )
    )

  fun markServiceRecoveryNeeded(): Boolean {
    if (!state.enabled(destroyedProvider()) ||
      destroyedProvider() ||
      !launchSettledProvider() ||
      callbackProvider() == null
    ) {
      return false
    }
    state.pendingServiceRecovery = true
    return true
  }

  fun beginAutomaticRecovery(reason: String): Boolean {
    if (!state.enabled(destroyedProvider()) ||
      destroyedProvider() ||
      !launchSettledProvider() ||
      state.sessionRecoveryInProgress
    ) {
      return false
    }
    invalidateForRecovery(reason)
    if (!isDeviceInteractive()) {
      state.deferredRecoveryReason = reason
      Log.i(TAG, "Deferring PostMessage origin validation recovery until the device is unlocked.")
      return false
    }
    if (!reserveAutomaticRecovery(reason)) {
      return false
    }
    onRecoveryRequired(reason)
    return true
  }

  fun beginRecovery(allowRestart: Boolean = false): Boolean {
    if (!state.enabled(destroyedProvider()) ||
      destroyedProvider() ||
      !launchSettledProvider()
    ) {
      return false
    }
    if (state.sessionRecoveryInProgress) {
      if (!allowRestart) {
        Log.i(TAG, "PostMessage channel recovery is already in progress.")
        return false
      }
      Log.w(TAG, "Restarting PostMessage recovery for a lost browser session.")
    }
    if (state.channelReady) {
      emitClosed()
    }
    deadlines.cancelAll()
    state.pendingServiceRecovery = false
    state.sessionRecoveryInProgress = true
    state.channelReady = false
    state.channelRequested = false
    state.channelSessionIdentity = null
    state.channelClosedEmitted = false
    state.channelErrorEmitted = false
    state.resetValidation()
    state.deferredRecoveryReason = null
    deadlines.armRecovery()
    return true
  }

  fun recoveryFailed(message: String, cause: Throwable?) {
    deadlines.cancelAll()
    state.sessionRecoveryInProgress = false
    state.pendingServiceRecovery = false
    if (!state.enabled(destroyedProvider())) {
      return
    }
    if (!state.channelErrorEmitted) {
      state.channelClosedEmitted = false
      emitError("ERR_TWA_POSTMESSAGE_UNAVAILABLE", message, cause)
    }
  }

  fun handleTimeoutRecovery(reason: String) {
    if (!state.enabled(destroyedProvider())) {
      return
    }
    invalidateForRecovery(reason)
    if (!launchSettledProvider() || !isDeviceInteractive()) {
      state.deferredRecoveryReason = reason
      if (isDeviceInteractive()) {
        Log.i(TAG, "Deferring PostMessage recovery until the launch settles.")
      } else {
        Log.i(TAG, "Deferring PostMessage recovery until the device is unlocked.")
      }
      return
    }
    if (reserveAutomaticRecovery(reason)) {
      onRecoveryRequired(reason)
    }
  }

  fun handleChannelFailure(reason: String) {
    if (!state.enabled(destroyedProvider())) {
      return
    }
    invalidateForRecovery(reason)
    if (!launchSettledProvider() || !isDeviceInteractive()) {
      state.deferredRecoveryReason = reason
      if (isDeviceInteractive()) {
        Log.i(TAG, "Deferring PostMessage recovery until the launch settles.")
      } else {
        Log.i(TAG, "Deferring PostMessage recovery until the device is unlocked.")
      }
      return
    }
    if (reserveAutomaticRecovery(reason)) {
      onRecoveryRequired(reason)
    }
  }

  fun reserveAutomaticRecovery(reason: String): Boolean {
    if (state.automaticRecoveryAttempts >=
      PostMessageInitializationTimeouts.MAX_AUTOMATIC_RECOVERY_ATTEMPTS
    ) {
      state.pendingServiceRecovery = false
      state.sessionRecoveryInProgress = false
      state.channelClosedEmitted = false
      emitError(
        "ERR_TWA_POSTMESSAGE_UNAVAILABLE",
        "$reason Recovery was attempted " +
          "${PostMessageInitializationTimeouts.MAX_AUTOMATIC_RECOVERY_ATTEMPTS} times.",
        null
      )
      return false
    }
    state.automaticRecoveryAttempts += 1
    state.pendingServiceRecovery = true
    Log.w(
      TAG,
      "$reason Scheduling PostMessage recovery " +
        "(${state.automaticRecoveryAttempts}/" +
        "${PostMessageInitializationTimeouts.MAX_AUTOMATIC_RECOVERY_ATTEMPTS})."
    )
    return true
  }

  private fun invalidateForRecovery(reason: String) {
    Log.w(TAG, "Invalidating PostMessage state: $reason")
    if (state.channelReady || state.channelRequested) {
      emitClosed()
    }
    deadlines.cancelAll()
    state.sessionRecoveryInProgress = false
    state.channelReady = false
    state.channelRequested = false
    state.channelSessionIdentity = null
    state.resetValidation()
    state.channelClosedEmitted = false
    state.channelErrorEmitted = false
    state.navigationStartedWhileActive = false
    state.deferredRecoveryReason = null
    state.pendingServiceRecovery = true
  }

  private companion object {
    const val TAG = "ExpoTwaBridge"
  }
}
