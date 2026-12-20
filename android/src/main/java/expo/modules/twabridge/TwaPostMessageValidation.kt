package expo.modules.twabridge

import android.util.Log
import androidx.browser.customtabs.CustomTabsService

/**
 * Owns the `use_as_origin` validation phase of the PostMessage channel.
 *
 * Callers invoke these methods while holding the channel lock (the channel's
 * synchronized entry points and its deadline handler). The validation request
 * keeps the same single-flight guard and retry-on-navigation behavior as the
 * rest of the channel lifecycle.
 */
internal class TwaPostMessageValidation(
  private val state: TwaPostMessageState,
  private val deadlines: TwaPostMessageDeadlines,
  private val destroyedProvider: () -> Boolean,
  private val emitError: (String, String, Throwable?) -> Unit,
  private val onValidated: () -> Unit,
  private val onTimeoutRecovery: (String) -> Unit
) {
  fun clear() {
    state.validationRequested = false
    state.validationComplete = false
    state.validated = false
  }

  fun submit(currentSession: TwaPostMessageSession) {
    if (!state.enabled(destroyedProvider()) ||
      state.validationRequested ||
      state.validationComplete
    ) {
      return
    }
    val sourceOrigin = state.sourceOrigin ?: return
    state.validationRequested = true
    deadlines.armValidation()
    if (state.sessionRecoveryInProgress) {
      // The validation deadline now covers this phase of the recovery.
      deadlines.cancelRecovery()
    }

    val submitted = try {
      currentSession.validateRelationship(
        CustomTabsService.RELATION_USE_AS_ORIGIN,
        sourceOrigin
      )
    } catch (error: Exception) {
      deadlines.cancelValidation()
      state.validationRequested = false
      emitError(
        "ERR_TWA_POSTMESSAGE_UNAVAILABLE",
        error.message ?: "The browser rejected PostMessage origin validation for $sourceOrigin.",
        error
      )
      return
    }

    if (!submitted && state.validationRequested && !state.channelErrorEmitted) {
      deadlines.cancelValidation()
      state.validationRequested = false
      emitError(
        "ERR_TWA_POSTMESSAGE_UNAVAILABLE",
        "The browser rejected PostMessage origin validation for $sourceOrigin.",
        null
      )
    }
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
    state.validationComplete = true
    state.validated = validated
    Log.i(TAG, "PostMessage use_as_origin result for $origin: validated=$validated")

    if (!validated) {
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
  }
}
