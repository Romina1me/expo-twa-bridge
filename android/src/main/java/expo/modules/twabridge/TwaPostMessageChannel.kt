package expo.modules.twabridge

import android.os.SystemClock
import android.util.Log
import androidx.browser.customtabs.CustomTabsService
import androidx.browser.customtabs.CustomTabsSession

/**
 * Owns the PostMessage channel state and its lifecycle: origin validation,
 * channel requests, navigation-driven reconnects, health checks and timers.
 *
 * The state flags live in [TwaPostMessageState], validation in
 * [TwaPostMessageValidation], recovery in [TwaPostMessageRecovery] and the
 * one-shot deadlines in [TwaPostMessageDeadlines]. All public entry points are
 * synchronized on this instance; the collaborators are only called while that
 * lock is held.
 */
internal class TwaPostMessageChannel(
  private val scheduler: TwaScheduler,
  private val sessionProvider: () -> Any?,
  private val callbackProvider: () -> StrictTwaLauncher.Callback?,
  private val launchSettledProvider: () -> Boolean,
  private val destroyedProvider: () -> Boolean,
  private val clock: () -> Long = { SystemClock.elapsedRealtime() },
  private val isDeviceInteractive: () -> Boolean = { true },
  private val onRecoveryRequired: (String) -> Unit = {},
  private val sessionAdapter: (Any?) -> TwaPostMessageSession? = ::defaultSessionAdapter
) {
  private val state = TwaPostMessageState()

  private val deadlines = TwaPostMessageDeadlines(
    scheduler = scheduler,
    clock = clock,
    onValidationTimeout = { handleValidationTimeout() },
    onChannelFallback = { handleChannelReadyFallback() },
    onRecoveryWatchdog = { handleRecoveryWatchdog() },
    onNavigationTimeout = { handleNavigationTimeout() }
  )

  private val recovery = TwaPostMessageRecovery(
    state = state,
    deadlines = deadlines,
    callbackProvider = callbackProvider,
    launchSettledProvider = launchSettledProvider,
    destroyedProvider = destroyedProvider,
    isDeviceInteractive = isDeviceInteractive,
    onRecoveryRequired = { reason -> onRecoveryRequired(reason) },
    emitClosed = { emitChannelClosed() },
    emitError = { code, message, cause -> emitChannelError(code, message, cause) }
  )

  private val validation = TwaPostMessageValidation(
    state = state,
    deadlines = deadlines,
    destroyedProvider = destroyedProvider,
    emitError = { code, message, cause -> emitChannelError(code, message, cause) },
    onValidated = { maybeRequestChannel() },
    onTimeoutRecovery = { reason -> recovery.handleTimeoutRecovery(reason) }
  )

  private fun isDestroyed(): Boolean = destroyedProvider() || state.terminated

  private fun resolveSession(): TwaPostMessageSession? {
    val current = sessionProvider() ?: return null
    return try {
      sessionAdapter(current)
    } catch (error: Exception) {
      Log.w(TAG, "Could not adapt the browser PostMessage session.", error)
      null
    }
  }

  private fun sessionMatchesLocked(current: TwaPostMessageSession): Boolean =
    state.channelSessionIdentity != null &&
      current.identity === state.channelSessionIdentity

  /** Resets every channel fact for a new launch. Never reports events. */
  @Synchronized
  fun reset(sourceOrigin: String?, targetOrigin: String?, autoReconnect: Boolean) {
    deadlines.cancelAll()
    state.reset(sourceOrigin, targetOrigin, autoReconnect)
    validation.clear()
  }

  @Synchronized
  fun isEnabled(): Boolean = state.enabled(isDestroyed())

  @Synchronized
  fun isReady(): Boolean = state.ready(isDestroyed())

  @Synchronized
  fun isRecoveryInProgress(): Boolean = state.sessionRecoveryInProgress

  @Synchronized
  fun status(): PostMessageChannelStatus =
    resolvePostMessageStatus(state.snapshot(isDestroyed()))

  /**
   * Classifies the channel against the live service/session state without
   * mutating anything. Foreground recovery uses this to avoid duplicate work.
   */
  @Synchronized
  fun healthIssue(
    serviceConnected: Boolean,
    sessionAvailable: Boolean
  ): PostMessageHealthIssue? {
    val snapshot = state.snapshot(isDestroyed())
    val current = resolveSession()
    val sessionIdentityMatches = state.channelSessionIdentity != null &&
      current != null &&
      current.identity === state.channelSessionIdentity
    val now = clock()
    return resolvePostMessageHealthIssue(
      snapshot = snapshot,
      launchSettled = launchSettledProvider(),
      serviceConnected = serviceConnected,
      actualSessionAvailable = sessionAvailable,
      sessionIdentityMatches = sessionIdentityMatches,
      validationOverdue = deadlines.isValidationOverdue(now),
      channelOverdue = deadlines.isChannelOverdue(now),
      recoveryOverdue = deadlines.isRecoveryOverdue(now)
    )
  }

  /** Sends a message through the existing session, or null when not ready. */
  @Synchronized
  fun postMessage(message: String): Int? {
    if (!state.ready(isDestroyed())) {
      return null
    }
    val current = resolveSession()
    if (current == null || !sessionMatchesLocked(current)) {
      recovery.handleChannelFailure(
        "The PostMessage session changed; rebuilding the channel."
      )
      return null
    }

    val result = try {
      current.postMessage(message)
    } catch (error: Exception) {
      Log.w(TAG, "Sending a PostMessage failed.", error)
      recovery.handleChannelFailure(
        error.message ?: "Sending a PostMessage failed."
      )
      return null
    }
    if (result == CustomTabsService.RESULT_SUCCESS) {
      // A delivered message proves the page's MessagePort is attached and
      // can reset the bounded recovery budget even when readiness came from
      // the accepted-request fallback rather than onMessageChannelReady.
      recovery.onChannelConfirmed()
    } else if (result == CustomTabsService.RESULT_FAILURE_MESSAGING_ERROR) {
      // The page can receive a fresh MessagePort slightly after
      // onMessageChannelReady (for example right after a navigation). The
      // channel is still valid, so let the caller retry instead of tearing
      // it down and creating a session that is no longer attached to the tab.
      Log.w(TAG, "The page's MessagePort is not ready yet (result=$result).")
    } else {
      recovery.handleChannelFailure(
        "The browser rejected the PostMessage (result=$result)."
      )
    }
    return result
  }

  /**
   * Invalidates the channel after the caller exhausted its bounded retries
   * for RESULT_FAILURE_MESSAGING_ERROR. The browser accepted the channel
   * request but never attached a usable port, so recovery is scheduled.
   */
  @Synchronized
  fun onPostMessageFailure(message: String) {
    if (!state.enabled(isDestroyed())) {
      return
    }
    recovery.handleChannelFailure(message)
  }

  /** Submits origin validation using an already adapted PostMessage session. */
  @Synchronized
  fun submitValidation(currentSession: TwaPostMessageSession) {
    if (!state.enabled(isDestroyed())) {
      return
    }
    validation.submit(currentSession)
  }

  /** Submits origin validation for a browser `CustomTabsSession`. */
  @Synchronized
  fun submitValidation(currentSession: CustomTabsSession) {
    if (!state.enabled(isDestroyed())) {
      return
    }
    val adapted = try {
      sessionAdapter(currentSession)
    } catch (error: Exception) {
      Log.w(TAG, "Could not adapt the browser PostMessage session.", error)
      null
    } ?: return
    validation.submit(adapted)
  }

  @Synchronized
  fun onValidationResult(origin: String, validated: Boolean) {
    validation.onResult(origin, validated)
  }

  @Synchronized
  fun onNavigationStarted() {
    if (!state.enabled(isDestroyed())) {
      return
    }
    state.navigationFinished = false
    state.navigationStartedWhileActive = true
    state.navigationFallbackUsed = false
    deadlines.armNavigation()

    if (state.channelReady) {
      // A cross-document navigation discards the document's MessagePort.
      emitChannelClosed()
      state.channelReady = false
      state.channelSessionIdentity = null
    }
    if (state.channelRequested) {
      // The request belonged to the previous document; the next FINISHED
      // navigation re-arms it with a fresh deadline.
      deadlines.cancelChannel()
      state.channelRequested = false
      state.channelSessionIdentity = null
    }
  }

  @Synchronized
  fun onNavigationFinished() {
    if (!state.enabled(isDestroyed())) {
      return
    }
    deadlines.cancelNavigation()
    if (state.navigationFallbackUsed) {
      state.navigationFallbackUsed = false
      // The real completion arrived after the fallback already opened a
      // channel for the still-loading document. Re-open it for the document
      // that actually committed so the page receives a fresh ready frame.
      if (state.channelReady) {
        emitChannelClosed()
      }
      deadlines.cancelChannel()
      state.channelReady = false
      state.channelRequested = false
      state.channelSessionIdentity = null
      state.channelClosedEmitted = false
      state.channelCloseReportedUntilReady = false
    }
    finishNavigationLocked()
  }

  private fun finishNavigationLocked() {
    state.navigationFinished = true
    val current = resolveSession()

    if (!state.validated &&
      state.channelErrorEmitted &&
      current != null &&
      !state.sessionRecoveryInProgress &&
      !state.pendingServiceRecovery
    ) {
      // A failed or synchronously rejected validation gets a fresh attempt on
      // a later navigation instead of staying permanently failed. The new page
      // also gets a fresh bounded recovery budget: attempts spent while the
      // browser was on another origin must not disable recovery when the user
      // navigates back to the app.
      validation.clear()
      state.channelErrorEmitted = false
      state.channelClosedEmitted = false
      state.channelCloseReportedUntilReady = false
      state.pendingServiceRecovery = false
      state.automaticRecoveryAttempts = 0
      validation.submit(current)
      return
    }

    if (state.validated &&
      state.channelErrorEmitted &&
      !state.channelRequested &&
      !state.channelReady &&
      !state.pendingServiceRecovery &&
      !state.sessionRecoveryInProgress
    ) {
      // Validation succeeded earlier but the channel request failed. A later
      // navigation re-arms the request without creating a new session.
      state.channelErrorEmitted = false
      state.channelClosedEmitted = false
      state.channelCloseReportedUntilReady = false
      state.automaticRecoveryAttempts = 0
      maybeRequestChannel()
      return
    }

    if (state.channelClosedEmitted &&
      state.autoReconnect &&
      state.validated &&
      !state.channelErrorEmitted &&
      !state.pendingServiceRecovery &&
      !state.sessionRecoveryInProgress
    ) {
      reconnectChannel()
      return
    }

    maybeRequestChannel()
  }

  /**
   * Called once the launch has settled so a completed validation (or a
   * timeout that was deferred until launch settles) can request its channel
   * without waiting for another navigation event.
   */
  @Synchronized
  fun onLaunchSettled() {
    recovery.consumeDeferredRecovery()
    maybeRequestChannel()
  }

  @Synchronized
  fun onMessageChannelReady() {
    if (!state.enabled(isDestroyed()) ||
      state.channelClosedEmitted ||
      state.channelErrorEmitted
    ) {
      return
    }

    if (state.channelReady) {
      // The fallback already announced readiness; the browser callback is
      // still proof the channel is real, so let it confirm the recovery budget.
      recovery.onChannelConfirmed()
      return
    }

    if (!state.channelRequested) {
      return
    }

    completeChannelReady(confirmed = true)
  }

  /**
   * Completes readiness for an accepted channel request on the next tick if
   * the browser does not deliver onMessageChannelReady. Chrome intermittently
   * accepts requestPostMessageChannel and delivers the MessagePort to the page
   * without invoking the callback, so waiting only for the callback leaves a
   * working page permanently disconnected.
   */
  private fun completeChannelReady(confirmed: Boolean) {
    deadlines.cancelAll()
    state.channelRequested = false
    state.channelReady = true
    state.channelCloseReportedUntilReady = false
    if (confirmed) {
      recovery.onChannelReady()
    } else {
      recovery.onRequestAccepted()
    }
    Log.i(TAG, "PostMessage channel ready.")
    callbackProvider()?.onChannelReady()
  }

  @Synchronized
  fun onPostMessage(message: String) {
    if (!state.enabled(isDestroyed()) || state.channelErrorEmitted) {
      return
    }

    if (!state.ready(isDestroyed())) {
      if (!state.channelRequested || state.channelClosedEmitted) {
        return
      }
      val current = resolveSession() ?: return
      if (!sessionMatchesLocked(current)) {
        recovery.handleChannelFailure(
          "Received a PostMessage from a stale browser session."
        )
        return
      }
      // A message from the page proves the port is attached even while the
      // browser has not sent its readiness callback yet.
      completeChannelReady(confirmed = true)
    } else {
      val current = resolveSession()
      if (current == null || !sessionMatchesLocked(current)) {
        recovery.handleChannelFailure(
          "Received a PostMessage from a stale browser session."
        )
        return
      }
      recovery.onChannelConfirmed()
    }

    Log.i(TAG, "PostMessage received (${message.length} chars).")
    callbackProvider()?.onMessage(message)
  }

  /**
   * Marks the channel for recovery when the browser service disconnects and
   * reports the interruption once. The session is rebuilt on the next service
   * connection or foreground check.
   */
  @Synchronized
  fun onServiceDisconnected() {
    if (isDestroyed()) {
      return
    }
    val hadChannelState = state.channelReady ||
      state.channelRequested ||
      state.validationRequested ||
      state.validationComplete ||
      state.channelErrorEmitted ||
      state.channelClosedEmitted
    deadlines.cancelAll()
    if (state.channelReady || state.channelRequested) {
      emitChannelClosed()
    }
    state.channelReady = false
    state.channelRequested = false
    state.channelSessionIdentity = null
    state.sessionRecoveryInProgress = false
    state.pendingServiceRecovery = state.enabled(isDestroyed()) &&
      callbackProvider() != null &&
      launchSettledProvider() &&
      (hadChannelState || state.navigationFinished)
    callbackProvider()?.onServiceDisconnected()

    if (state.pendingServiceRecovery) {
      Log.i(
        TAG,
        "The PostMessage channel was interrupted by the disconnect; it will be " +
          "restored on the next service connection."
      )
    }
  }

  @Synchronized
  fun shouldRecoverSessionAfterDisconnect(): Boolean =
    recovery.shouldRecoverSessionAfterDisconnect()

  /**
   * Records that a live session/service is no longer usable and asks the next
   * service connection to rebuild it.
   */
  @Synchronized
  fun markServiceRecoveryNeeded(): Boolean =
    recovery.markServiceRecoveryNeeded()

  @Synchronized
  fun needsForegroundRecovery(
    serviceConnected: Boolean,
    sessionAvailable: Boolean
  ): Boolean = PostMessageForegroundPolicy.shouldRecover(
    PostMessageForegroundState(
      launchSettled = launchSettledProvider(),
      postMessageEnabled = state.enabled(isDestroyed()),
      callbackAvailable = callbackProvider() != null,
      destroyed = isDestroyed(),
      serviceConnected = serviceConnected,
      sessionAvailable = sessionAvailable,
      channelReady = state.ready(isDestroyed()),
      channelRequested = state.channelRequested,
      channelErrored = state.channelErrorEmitted,
      channelClosed = state.channelClosedEmitted && !state.channelErrorEmitted,
      validationPending = state.validationRequested && !state.validationComplete,
      validationFailed = state.validationComplete && !state.validated,
      navigationFinished = state.navigationFinished,
      recoveryInProgress = state.sessionRecoveryInProgress
    )
  )

  @Synchronized
  fun beginRecovery(): Boolean = recovery.beginRecovery()

  /**
   * Resumes a recovery that was deferred while the screen was off or locked.
   * Returns true when a deferred recovery was started.
   */
  @Synchronized
  fun onDeviceInteractive(): Boolean {
    if (isDestroyed() ||
      !state.enabled(isDestroyed()) ||
      !isDeviceInteractive() ||
      !launchSettledProvider()
    ) {
      return false
    }
    return recovery.consumeDeferredRecovery()
  }

  /**
   * Restarts a recovery whose browser session disappeared before it could
   * finish. Normal callers use [beginRecovery]; this is only for replacing a
   * recovery that can no longer complete with the old session.
   */
  @Synchronized
  fun restartRecovery(): Boolean = recovery.beginRecovery(allowRestart = true)

  @Synchronized
  fun beginAutomaticRecovery(reason: String): Boolean =
    recovery.beginAutomaticRecovery(reason)

  @Synchronized
  fun recoveryFailed(message: String, cause: Throwable?) {
    recovery.recoveryFailed(message, cause)
  }

  /**
   * Stops the channel for destruction, reports an active channel closed once,
   * cancels all scheduled work and returns whether a channel was active.
   */
  @Synchronized
  fun destroy(): Boolean {
    val wasActive = state.enabled(isDestroyed()) &&
      (state.channelReady || state.channelRequested)
    if (wasActive) {
      emitChannelClosed()
    }
    deadlines.cancelAll()
    state.terminated = true
    state.sourceOrigin = null
    state.targetOrigin = null
    state.pendingServiceRecovery = false
    state.sessionRecoveryInProgress = false
    state.channelReady = false
    state.channelRequested = false
    state.channelSessionIdentity = null
    state.resetValidation()
    state.navigationFinished = false
    state.navigationStartedWhileActive = false
    state.channelErrorEmitted = false
    state.channelClosedEmitted = false
    state.channelCloseReportedUntilReady = false
    state.deferredRecoveryReason = null
    state.automaticRecoveryAttempts = 0
    return wasActive
  }

  @Synchronized
  fun emitChannelError(code: String, message: String, cause: Throwable?) {
    if (!state.enabled(isDestroyed()) ||
      state.channelErrorEmitted ||
      state.channelClosedEmitted
    ) {
      return
    }
    deadlines.cancelAll()
    state.pendingServiceRecovery = false
    state.sessionRecoveryInProgress = false
    state.channelErrorEmitted = true
    Log.w(TAG, "$code: $message", cause)
    callbackProvider()?.onChannelError(code, message)
  }

  @Synchronized
  fun emitChannelClosed() {
    if (isDestroyed() ||
      state.channelClosedEmitted ||
      state.channelErrorEmitted ||
      state.channelCloseReportedUntilReady
    ) {
      return
    }
    if (!state.channelReady && !state.channelRequested) {
      return
    }
    state.channelClosedEmitted = true
    state.channelCloseReportedUntilReady = true
    Log.i(TAG, "PostMessage channel closed.")
    callbackProvider()?.onChannelClosed()
  }

  private fun handleValidationTimeout() {
    synchronized(this) {
      if (!state.enabled(isDestroyed())) return
      validation.onTimeout()
    }
  }

  private fun handleChannelReadyFallback() {
    synchronized(this) {
      if (!state.enabled(isDestroyed()) ||
        !state.channelRequested ||
        state.channelReady ||
        state.channelClosedEmitted ||
        state.channelErrorEmitted
      ) {
        return
      }
      completeChannelReady(confirmed = false)
    }
  }

  private fun handleRecoveryWatchdog() {
    synchronized(this) {
      if (!state.enabled(isDestroyed()) || !state.sessionRecoveryInProgress) {
        return
      }
      val reason = "PostMessage channel recovery did not complete in time."
      Log.w(TAG, reason)
      recovery.handleTimeoutRecovery(reason)
    }
  }

  private fun handleNavigationTimeout() {
    synchronized(this) {
      if (!state.enabled(isDestroyed()) ||
        state.navigationFinished ||
        !state.navigationStartedWhileActive
      ) {
        return
      }
      Log.i(
        TAG,
        "Navigation did not report completion; reconnecting the channel for " +
          "the current page."
      )
      state.navigationFallbackUsed = true
      finishNavigationLocked()
    }
  }

  private fun reconnectChannel() {
    if (!state.autoReconnect ||
      !launchSettledProvider() ||
      !state.validated ||
      state.channelErrorEmitted ||
      state.pendingServiceRecovery ||
      state.sessionRecoveryInProgress
    ) {
      maybeRequestChannel()
      return
    }
    Log.i(TAG, "PostMessage channel closed by navigation; reconnecting.")
    state.channelClosedEmitted = false
    state.channelRequested = false
    state.channelErrorEmitted = false
    requestChannel()
  }

  private fun maybeRequestChannel() {
    if (!launchSettledProvider() ||
      state.pendingServiceRecovery ||
      state.channelRequested ||
      state.channelReady ||
      state.channelErrorEmitted ||
      state.channelClosedEmitted
    ) {
      return
    }
    if (!state.enabled(isDestroyed()) || !state.validated) {
      return
    }
    if (!state.navigationFinished && !state.sessionRecoveryInProgress) {
      return
    }
    requestChannel()
  }

  private fun requestChannel() {
    val current = resolveSession()
    if (current == null) {
      recovery.handleChannelFailure(
        "The browser session is unavailable for the PostMessage channel."
      )
      return
    }
    val sourceOrigin = state.sourceOrigin ?: return
    val targetOrigin = state.targetOrigin ?: return

    state.channelRequested = true
    val accepted = try {
      current.requestPostMessageChannel(sourceOrigin, targetOrigin)
    } catch (error: Exception) {
      deadlines.cancelChannel()
      state.channelRequested = false
      emitChannelError(
        "ERR_TWA_POSTMESSAGE_UNAVAILABLE",
        error.message ?: "The browser rejected the PostMessage channel request.",
        error
      )
      return
    }

    if (!accepted) {
      deadlines.cancelChannel()
      state.channelRequested = false
      emitChannelError(
        "ERR_TWA_POSTMESSAGE_UNAVAILABLE",
        "The browser rejected the PostMessage channel request. Ensure " +
          "androidx.browser.customtabs.PostMessageService is declared and the browser " +
          "supports TWA PostMessage (Chrome 115+).",
        null
      )
      return
    }

    state.channelSessionIdentity = current.identity
    deadlines.armChannel()
    Log.i(
      TAG,
      "Requested PostMessage channel: source=$sourceOrigin target=$targetOrigin" +
        if (state.sessionRecoveryInProgress) " (recovery)" else ""
    )
  }

  private companion object {
    const val TAG = "ExpoTwaBridge"

    fun defaultSessionAdapter(session: Any?): TwaPostMessageSession? = when (session) {
      null -> null
      is TwaPostMessageSession -> session
      is CustomTabsSession -> session.asPostMessageSession()
      else -> null
    }
  }
}
