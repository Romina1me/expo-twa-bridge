package expo.modules.twabridge

/**
 * Immutable view of the PostMessage state machine flags. Status and health
 * classification are pure functions over this snapshot so the lifecycle class
 * only coordinates transitions.
 */
internal data class PostMessageChannelSnapshot(
  val sourceOrigin: String?,
  val targetOrigin: String?,
  val destroyed: Boolean,
  val sessionRecoveryInProgress: Boolean,
  val pendingServiceRecovery: Boolean,
  val validationRequested: Boolean,
  val validationComplete: Boolean,
  val validated: Boolean,
  val navigationFinished: Boolean,
  val channelRequested: Boolean,
  val channelReady: Boolean,
  val channelErrorEmitted: Boolean,
  val channelClosedEmitted: Boolean,
  val channelSessionIdentity: Any?
) {
  val enabled: Boolean
    get() = sourceOrigin != null && targetOrigin != null && !destroyed

  val ready: Boolean
    get() = enabled && channelReady && !channelClosedEmitted && !channelErrorEmitted
}

/** Health problems that the PostMessage state machine can classify. */
internal enum class PostMessageHealthIssue {
  VALIDATION_FAILED,
  CHANNEL_ERROR,
  STALE_MESSAGE_PORT,
  SERVICE_DISCONNECTED,
  SESSION_MISSING,
  VALIDATION_TIMEOUT,
  CHANNEL_INIT_TIMEOUT,
  RECOVERY_STALLED,
  INCONSISTENT_STATE,
  SESSION_RECOVERY_PENDING,
  CHANNEL_NOT_REQUESTED
}

internal fun resolvePostMessageStatus(
  snapshot: PostMessageChannelSnapshot
): PostMessageChannelStatus = when {
  !snapshot.enabled -> PostMessageChannelStatus.DISABLED
  snapshot.sessionRecoveryInProgress -> PostMessageChannelStatus.RECOVERING
  snapshot.pendingServiceRecovery -> PostMessageChannelStatus.SESSION_INVALIDATED
  snapshot.ready -> PostMessageChannelStatus.CHANNEL_READY
  snapshot.validationComplete && !snapshot.validated -> PostMessageChannelStatus.VALIDATION_FAILED
  snapshot.channelErrorEmitted -> PostMessageChannelStatus.CHANNEL_FAILED
  snapshot.channelRequested -> PostMessageChannelStatus.CHANNEL_PENDING
  snapshot.channelClosedEmitted -> PostMessageChannelStatus.CHANNEL_CLOSED
  snapshot.validationRequested && !snapshot.validationComplete -> PostMessageChannelStatus.VALIDATION_PENDING
  else -> PostMessageChannelStatus.IDLE
}

internal fun resolvePostMessageHealthIssue(
  snapshot: PostMessageChannelSnapshot,
  launchSettled: Boolean,
  serviceConnected: Boolean,
  actualSessionAvailable: Boolean,
  sessionIdentityMatches: Boolean,
  validationOverdue: Boolean,
  channelOverdue: Boolean,
  recoveryOverdue: Boolean
): PostMessageHealthIssue? {
  if (!snapshot.enabled || !launchSettled || snapshot.destroyed) {
    return null
  }
  if (snapshot.channelErrorEmitted) {
    return if (snapshot.validationComplete && !snapshot.validated) {
      PostMessageHealthIssue.VALIDATION_FAILED
    } else {
      PostMessageHealthIssue.CHANNEL_ERROR
    }
  }
  if (snapshot.channelReady &&
    (!serviceConnected || !actualSessionAvailable || !sessionIdentityMatches)
  ) {
    return PostMessageHealthIssue.STALE_MESSAGE_PORT
  }
  if (!serviceConnected &&
    (snapshot.channelReady ||
      snapshot.channelRequested ||
      snapshot.validationRequested ||
      snapshot.pendingServiceRecovery ||
      snapshot.sessionRecoveryInProgress)
  ) {
    return PostMessageHealthIssue.SERVICE_DISCONNECTED
  }
  if (serviceConnected &&
    !actualSessionAvailable &&
    (snapshot.channelRequested ||
      snapshot.validationRequested ||
      snapshot.pendingServiceRecovery ||
      snapshot.sessionRecoveryInProgress ||
      (snapshot.validated &&
        !snapshot.channelReady &&
        !snapshot.channelClosedEmitted &&
        !snapshot.channelErrorEmitted))
  ) {
    return PostMessageHealthIssue.SESSION_MISSING
  }
  if (snapshot.validationRequested && !snapshot.validationComplete && validationOverdue) {
    return PostMessageHealthIssue.VALIDATION_TIMEOUT
  }
  if (snapshot.channelRequested && !snapshot.channelReady && channelOverdue) {
    return PostMessageHealthIssue.CHANNEL_INIT_TIMEOUT
  }
  if (snapshot.sessionRecoveryInProgress && recoveryOverdue) {
    return PostMessageHealthIssue.RECOVERY_STALLED
  }
  if (snapshot.channelReady && snapshot.channelRequested) {
    return PostMessageHealthIssue.INCONSISTENT_STATE
  }
  if (!snapshot.channelReady &&
    !snapshot.channelRequested &&
    snapshot.channelSessionIdentity != null
  ) {
    return PostMessageHealthIssue.INCONSISTENT_STATE
  }
  if (snapshot.pendingServiceRecovery &&
    serviceConnected &&
    actualSessionAvailable &&
    !snapshot.sessionRecoveryInProgress &&
    !snapshot.channelReady
  ) {
    return PostMessageHealthIssue.SESSION_RECOVERY_PENDING
  }
  if (snapshot.validated &&
    !snapshot.channelReady &&
    !snapshot.channelRequested &&
    !snapshot.sessionRecoveryInProgress &&
    !snapshot.pendingServiceRecovery &&
    !snapshot.channelErrorEmitted &&
    !snapshot.channelClosedEmitted &&
    snapshot.navigationFinished
  ) {
    return PostMessageHealthIssue.CHANNEL_NOT_REQUESTED
  }
  return null
}
