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
   *
   * Reconnecting requires an opted-in app, a settled launch and a verified
   * origin. A channel that is already open is the normal case: the browser
   * closed the previous port on the navigation that just finished, while the
   * client still considers itself ready. A channel that never opened is left
   * to the initial request, and a channel that already failed terminally is
   * never retried.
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
 *
 * A service disconnect invalidates the browser session and its `MessagePort`.
 * Android may call `onServiceConnected` again for the same binding, and
 * discarding that callback leaves the running TWA without a native channel.
 * Recovery is only safe when the launch already settled, the channel had
 * actually been open, no terminal failure was reported, and the launcher can
 * still report the recovered channel.
 */
internal data class PostMessageServiceRecoveryState(
  /** A disconnect interrupted a channel that was already open. */
  val channelInterrupted: Boolean,
  /** The launch settled; the TWA or Custom Tab is actually showing. */
  val launchSettled: Boolean,
  /** `sourceOrigin` and `targetOrigin` were both resolved. */
  val postMessageEnabled: Boolean,
  /** A terminal channel failure was already reported. */
  val channelErrored: Boolean,
  /** The launcher still has a callback to report the recovered channel to. */
  val callbackAvailable: Boolean,
  /** The launcher was destroyed and must not create new sessions. */
  val destroyed: Boolean
)

internal object PostMessageServiceRecoveryPolicy {

  /**
   * Returns whether a reconnected Custom Tabs service should recreate the
   * session and request a fresh channel for the page that is already showing.
   */
  fun shouldRecover(state: PostMessageServiceRecoveryState): Boolean =
    state.channelInterrupted &&
      state.launchSettled &&
      state.postMessageEnabled &&
      !state.channelErrored &&
      state.callbackAvailable &&
      !state.destroyed
}
