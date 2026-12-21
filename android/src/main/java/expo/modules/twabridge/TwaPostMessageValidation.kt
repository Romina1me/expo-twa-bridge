package expo.modules.twabridge

import android.util.Log
import androidx.browser.customtabs.CustomTabsService

/**
 * Owns the `use_as_origin` validation phase of the PostMessage channel.
 *
 * Callers invoke these methods while holding the channel lock (the channel's
 * synchronized entry points and its deadline handler). Transient negative
 * results and synchronously rejected requests are retried up to
 * [VALIDATION_MAX_ATTEMPTS] times on the same session before reporting an
 * error, matching the bounded retry used for `handle_all_urls`.
 */
internal class TwaPostMessageValidation(
  private val state: TwaPostMessageState,
  private val deadlines: TwaPostMessageDeadlines,
  private val destroyedProvider: () -> Boolean,
  private val emitError: (String, String, Throwable?) -> Unit,
  private val onValidated: () -> Unit,
  private val onTimeoutRecovery: (String) -> Unit
) {
  private var activeSession: TwaPostMessageSession? = null

  fun clear() {
    activeSession = null
    state.resetValidation()
  }

  fun submit(currentSession: TwaPostMessageSession) {
    if (!state.enabled(destroyedProvider()) ||
      state.validationRequested ||
      state.validationComplete
    ) {
      return
    }
    if (state.sourceOrigin == null) return
    activeSession = currentSession
    state.validationAttempts = 0
    submitAttempt(currentSession)
  }

  private fun submitAttempt(currentSession: TwaPostMessageSession) {
    val sourceOrigin = state.sourceOrigin ?: return
    if (!state.enabled(destroyedProvider()) ||
      state.validationRequested ||
      state.validationComplete
    ) {
      return
    }

    state.validationAttempts += 1
    state.validationRequested = true
    deadlines.armValidation()
    if (state.sessionRecoveryInProgress) {
      // The validation deadline now covers this phase of the recovery.
      deadlines.cancelRecovery()
    }

    var failureCause: Throwable? = null
    var failureMessage =
      "The browser rejected PostMessage origin validation for $sourceOrigin."
    val submitted = try {
      currentSession.validateRelationship(
        CustomTabsService.RELATION_USE_AS_ORIGIN,
        sourceOrigin
      )
    } catch (error: Exception) {
      failureCause = error
      failureMessage = error.message ?: failureMessage
      false
    }

    if (!submitted && state.validationRequested && !destroyedProvider()) {
      deadlines.cancelValidation()
      state.validationRequested = false
      if (retryIfAllowed(currentSession, sourceOrigin)) {
        return
      }
      state.validationComplete = true
      state.validated = false
      emitError(
        "ERR_TWA_POSTMESSAGE_UNAVAILABLE",
        failureMessage,
        failureCause
      )
    }
  }

  private fun retryIfAllowed(
    currentSession: TwaPostMessageSession,
    sourceOrigin: String
  ): Boolean {
    val attempts = state.validationAttempts
    if (attempts >= VALIDATION_MAX_ATTEMPTS) {
      return false
    }
    Log.i(
      TAG,
      "Retrying PostMessage use_as_origin validation for $sourceOrigin " +
        "(${attempts + 1}/$VALIDATION_MAX_ATTEMPTS)."
    )
    submitAttempt(currentSession)
    return true
  }

  fun onResult(origin: String, validated: Boolean) {
    val sourceOrigin = state.sourceOrigin ?: return
    if (destroyedProvider() ||
      !origin.equals(sourceOrigin, ignoreCase = true) ||
      !state.validationRequested ||
      state.validationComplete
    ) {
      return
    }

    deadlines.cancelValidation()
    state.validationRequested = false
    Log.i(TAG, "PostMessage use_as_origin result for $origin: validated=$validated")

    if (!validated) {
      val currentSession = activeSession
      if (currentSession != null && retryIfAllowed(currentSession, sourceOrigin)) {
        return
      }
      state.validationComplete = true
      state.validated = false
      state.pendingServiceRecovery = false
      state.sessionRecoveryInProgress = false
      emitError(
        "ERR_TWA_POSTMESSAGE_VERIFICATION_FAILED",
        "Digital Asset Links verification failed for $origin with the " +
          "delegate_permission/common.use_as_origin relation required by PostMessage.",
        null
      )
      return
    }

    state.validationComplete = true
    state.validated = true
    onValidated()
  }

  fun onTimeout() {
    if (!state.validationRequested || state.validationComplete || destroyedProvider()) {
      return
    }
    Log.w(TAG, "PostMessage origin validation timed out.")
    onTimeoutRecovery("PostMessage origin validation did not complete in time.")
  }

  private companion object {
    const val TAG = "ExpoTwaBridge"
    const val VALIDATION_MAX_ATTEMPTS = 3
  }
}
