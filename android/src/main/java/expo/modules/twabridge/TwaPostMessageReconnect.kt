package expo.modules.twabridge

/**
 * Snapshot of the PostMessage channel state used to decide whether a finished
 * navigation should re-open the channel.
 *
 * The browser closes the MessagePort whenever the page commits a
 * cross-document navigation and does not tell the client through
 * `CustomTabsCallback`, so the only reliable signal is the next
 * `NAVIGATION_FINISHED`.
 */
internal data class PostMessageChannelState(
  /** `postMessage.autoReconnect` as requested by the app. */
  val autoReconnect: Boolean,
  /** The launch settled; the TWA or Custom Tab is actually showing. */
  val launchSettled: Boolean,
  /** `sourceOrigin` and `targetOrigin` were both resolved. */
  val postMessageEnabled: Boolean,
  /** `use_as_origin` verification succeeded. */
  val validated: Boolean,
  /** The current channel is open. */
  val channelReady: Boolean,
  /** A terminal channel failure was already reported. */
  val channelErrored: Boolean
)

internal object PostMessageReconnectPolicy {

  /**
   * Returns whether the finished navigation should reconnect instead of doing
   * nothing.
   */
  fun shouldReconnect(state: PostMessageChannelState): Boolean =
    state.autoReconnect &&
      state.launchSettled &&
      state.postMessageEnabled &&
      state.validated &&
      state.channelReady &&
      !state.channelErrored
}

/**
 * Snapshot used to decide whether a Custom Tabs service reconnection should
 * rebuild the PostMessage channel.
 */
internal data class PostMessageServiceRecoveryState(
  /** A disconnect interrupted a configured or active channel. */
  val channelInterrupted: Boolean,
  /** The launch settled; the TWA or Custom Tab is actually showing. */
  val launchSettled: Boolean,
  /** `sourceOrigin` and `targetOrigin` were both resolved. */
  val postMessageEnabled: Boolean,
  /** The launcher still has a callback to report the recovered channel to. */
  val callbackAvailable: Boolean,
  /** The launcher was destroyed and must not create new sessions. */
  val destroyed: Boolean
)

internal object PostMessageServiceRecoveryPolicy {

  fun shouldRecover(state: PostMessageServiceRecoveryState): Boolean =
    state.channelInterrupted &&
      state.launchSettled &&
      state.postMessageEnabled &&
      state.callbackAvailable &&
      !state.destroyed
}

/**
 * Snapshot used when the host Activity resumes. A healthy ready channel on a
 * live session is left alone; a disconnected service, a missing session or a
 * failed/closed channel is rebuilt. Pending validation and channel requests
 * are not duplicated.
 */
internal data class PostMessageForegroundState(
  val launchSettled: Boolean,
  val postMessageEnabled: Boolean,
  val callbackAvailable: Boolean,
  val destroyed: Boolean,
  val serviceConnected: Boolean,
  val sessionAvailable: Boolean,
  val channelReady: Boolean,
  val channelRequested: Boolean,
  val channelErrored: Boolean,
  val channelClosed: Boolean,
  val validationPending: Boolean,
  val validationFailed: Boolean,
  val navigationFinished: Boolean,
  val recoveryInProgress: Boolean
)

internal object PostMessageForegroundPolicy {

  fun shouldRecover(state: PostMessageForegroundState): Boolean {
    if (!state.launchSettled ||
      !state.postMessageEnabled ||
      !state.callbackAvailable ||
      state.destroyed
    ) {
      return false
    }
    if (!state.sessionAvailable || !state.serviceConnected) {
      return true
    }
    if (state.recoveryInProgress) {
      return false
    }

    if (state.channelReady) {
      return false
    }

    if (state.channelErrored || state.channelClosed || state.validationFailed) {
      return true
    }
    if (state.channelRequested || state.validationPending) {
      return false
    }

    // Nothing has been requested yet; only start once navigation has finished.
    return state.navigationFinished
  }
}

/** Explicit lifecycle states of the PostMessage connection. */
internal enum class PostMessageChannelStatus {
  DISABLED,
  IDLE,
  VALIDATION_PENDING,
  VALIDATION_FAILED,
  CHANNEL_PENDING,
  CHANNEL_READY,
  CHANNEL_CLOSED,
  CHANNEL_FAILED,
  SESSION_INVALIDATED,
  RECOVERING
}
