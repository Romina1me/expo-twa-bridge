package expo.modules.twabridge

internal object PostMessageInitializationTimeouts {
  const val VALIDATION_TIMEOUT_MS = 8_000L

  /**
   * How long to wait for Chrome's onMessageChannelReady before treating an
   * accepted requestPostMessageChannel request as ready anyway. Chrome
   * intermittently delivers the page's MessagePort without invoking the
   * callback, and waiting 8 seconds left the page disconnected.
   */
  const val CHANNEL_READY_FALLBACK_MS = 250L
  const val RECOVERY_WATCHDOG_MS = 12_000L
  const val NAVIGATION_SETTLE_TIMEOUT_MS = 2_000L
  const val MAX_AUTOMATIC_RECOVERY_ATTEMPTS = 3
}

/**
 * Owns the one-shot validation, channel-init and recovery deadlines for a
 * [TwaPostMessageChannel].
 *
 * Each deadline carries a token so a cancelled or replaced task can never fire
 * into a newer generation. Expired deadlines are reported through the supplied
 * callbacks; the owner re-checks its state under its own lock before acting.
 */
internal class TwaPostMessageDeadlines(
  private val scheduler: TwaScheduler,
  private val clock: () -> Long,
  private val onValidationTimeout: () -> Unit,
  private val onChannelFallback: () -> Unit,
  private val onRecoveryWatchdog: () -> Unit,
  private val onNavigationTimeout: () -> Unit = {}
) {
  private var validationToken = 0
  private var validationTask: TwaScheduledTask? = null
  private var validationDeadlineAt: Long? = null

  private var channelToken = 0
  private var channelTask: TwaScheduledTask? = null
  private var channelDeadlineAt: Long? = null

  private var recoveryToken = 0
  private var recoveryTask: TwaScheduledTask? = null
  private var recoveryDeadlineAt: Long? = null

  private var navigationToken = 0
  private var navigationTask: TwaScheduledTask? = null

  @Synchronized
  fun armValidation() {
    cancelValidationLocked()
    val token = validationToken
    val timeout = PostMessageInitializationTimeouts.VALIDATION_TIMEOUT_MS
    validationDeadlineAt = clock() + timeout
    validationTask = scheduler.postDelayed(timeout) {
      onValidationTimer(token)
    }
  }

  @Synchronized
  fun cancelValidation() {
    cancelValidationLocked()
  }

  @Synchronized
  fun armChannel() {
    cancelChannelLocked()
    val token = channelToken
    val timeout = PostMessageInitializationTimeouts.CHANNEL_READY_FALLBACK_MS
    channelDeadlineAt = clock() + timeout
    channelTask = scheduler.postDelayed(timeout) {
      onChannelTimer(token)
    }
  }

  @Synchronized
  fun cancelChannel() {
    cancelChannelLocked()
  }

  @Synchronized
  fun armRecovery() {
    cancelRecoveryLocked()
    val token = recoveryToken
    val timeout = PostMessageInitializationTimeouts.RECOVERY_WATCHDOG_MS
    recoveryDeadlineAt = clock() + timeout
    recoveryTask = scheduler.postDelayed(timeout) {
      onRecoveryTimer(token)
    }
  }

  @Synchronized
  fun cancelRecovery() {
    cancelRecoveryLocked()
  }

  /**
   * Chrome normally reports NAVIGATION_FINISHED after NAVIGATION_STARTED, but
   * a history restore from the back-forward cache only reports the start. This
   * timer lets the channel re-open for the current page when the completion
   * callback never arrives. Any received NAVIGATION_FINISHED cancels it.
   */
  @Synchronized
  fun armNavigation() {
    cancelNavigationLocked()
    val token = navigationToken
    val timeout = PostMessageInitializationTimeouts.NAVIGATION_SETTLE_TIMEOUT_MS
    navigationTask = scheduler.postDelayed(timeout) {
      onNavigationTimer(token)
    }
  }

  @Synchronized
  fun cancelNavigation() {
    cancelNavigationLocked()
  }

  @Synchronized
  fun cancelAll() {
    cancelValidationLocked()
    cancelChannelLocked()
    cancelRecoveryLocked()
    cancelNavigationLocked()
  }

  @Synchronized
  fun isValidationOverdue(now: Long): Boolean =
    validationDeadlineAt?.let { now >= it } ?: false

  @Synchronized
  fun isChannelOverdue(now: Long): Boolean =
    channelDeadlineAt?.let { now >= it } ?: false

  @Synchronized
  fun isRecoveryOverdue(now: Long): Boolean =
    recoveryDeadlineAt?.let { now >= it } ?: false

  private fun onValidationTimer(token: Int) {
    synchronized(this) {
      if (token != validationToken) return
      validationTask = null
      validationDeadlineAt = null
    }
    onValidationTimeout()
  }

  private fun onChannelTimer(token: Int) {
    synchronized(this) {
      if (token != channelToken) return
      channelTask = null
      channelDeadlineAt = null
    }
    onChannelFallback()
  }

  private fun onRecoveryTimer(token: Int) {
    synchronized(this) {
      if (token != recoveryToken) return
      recoveryTask = null
      recoveryDeadlineAt = null
    }
    onRecoveryWatchdog()
  }

  private fun onNavigationTimer(token: Int) {
    synchronized(this) {
      if (token != navigationToken) return
      navigationTask = null
    }
    onNavigationTimeout()
  }

  private fun cancelValidationLocked() {
    validationToken += 1
    validationTask?.cancel()
    validationTask = null
    validationDeadlineAt = null
  }

  private fun cancelChannelLocked() {
    channelToken += 1
    channelTask?.cancel()
    channelTask = null
    channelDeadlineAt = null
  }

  private fun cancelRecoveryLocked() {
    recoveryToken += 1
    recoveryTask?.cancel()
    recoveryTask = null
    recoveryDeadlineAt = null
  }

  private fun cancelNavigationLocked() {
    navigationToken += 1
    navigationTask?.cancel()
    navigationTask = null
  }
}
