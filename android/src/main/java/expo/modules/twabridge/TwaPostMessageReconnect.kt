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
