package expo.modules.twabridge

/**
 * Mutable flag container shared by the PostMessage collaborators.
 *
 * Mutations always happen while [TwaPostMessageChannel] holds its lock; this
 * class only centralizes the flag names and reset/snapshot conversion so the
 * lifecycle code does not lose track of which facts belong together.
 */
internal class TwaPostMessageState {
  var sourceOrigin: String? = null
  var targetOrigin: String? = null
  var autoReconnect = false
  var terminated = false

  var validationRequested = false
  var validationComplete = false
  var validated = false
  var validationAttempts = 0

  var navigationFinished = false
  var navigationStartedWhileActive = false
  var navigationFallbackUsed = false

  var channelRequested = false
  var channelReady = false
  var channelErrorEmitted = false
  var channelClosedEmitted = false
  var channelCloseReportedUntilReady = false

  var pendingServiceRecovery = false
  var sessionRecoveryInProgress = false
  var deferredRecoveryReason: String? = null
  var channelSessionIdentity: Any? = null
  var automaticRecoveryAttempts = 0

  fun enabled(destroyed: Boolean): Boolean =
    sourceOrigin != null && targetOrigin != null && !destroyed

  fun ready(destroyed: Boolean): Boolean =
    enabled(destroyed) && channelReady && !channelClosedEmitted && !channelErrorEmitted

  fun resetValidation() {
    validationRequested = false
    validationComplete = false
    validated = false
    validationAttempts = 0
  }

  fun reset(sourceOrigin: String?, targetOrigin: String?, autoReconnect: Boolean) {
    this.sourceOrigin = sourceOrigin
    this.targetOrigin = targetOrigin
    this.autoReconnect = autoReconnect
    terminated = false
    resetValidation()
    navigationFinished = false
    navigationStartedWhileActive = false
    navigationFallbackUsed = false
    channelRequested = false
    channelReady = false
    channelErrorEmitted = false
    channelClosedEmitted = false
    channelCloseReportedUntilReady = false
    pendingServiceRecovery = false
    sessionRecoveryInProgress = false
    deferredRecoveryReason = null
    channelSessionIdentity = null
    automaticRecoveryAttempts = 0
  }

  fun snapshot(destroyed: Boolean): PostMessageChannelSnapshot =
    PostMessageChannelSnapshot(
      sourceOrigin = sourceOrigin,
      targetOrigin = targetOrigin,
      destroyed = destroyed,
      sessionRecoveryInProgress = sessionRecoveryInProgress,
      pendingServiceRecovery = pendingServiceRecovery,
      validationRequested = validationRequested,
      validationComplete = validationComplete,
      validated = validated,
      navigationFinished = navigationFinished,
      channelRequested = channelRequested,
      channelReady = channelReady,
      channelErrorEmitted = channelErrorEmitted,
      channelClosedEmitted = channelClosedEmitted,
      channelSessionIdentity = channelSessionIdentity
    )
}
