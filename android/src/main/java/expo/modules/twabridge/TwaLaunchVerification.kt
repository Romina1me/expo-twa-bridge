package expo.modules.twabridge

import android.net.Uri
import android.os.Handler
import android.util.Log
import androidx.browser.customtabs.CustomTabsService
import androidx.browser.customtabs.CustomTabsSession

/**
 * Tracks the Digital Asset Links checks a TWA launch has to pass before the
 * intent is dispatched. Strict failures are retried a bounded number of times
 * on immediate browser results; there are no verification deadlines, so a
 * response is never reported as a timeout that Android did not produce.
 */
internal class TwaLaunchVerification(
  private val handler: Handler,
  private val sessionProvider: () -> CustomTabsSession?,
  private val host: Host
) {
  internal interface Host {
    val isLaunchSettled: Boolean
    fun onVerificationSatisfied()
    fun onVerificationFailed(code: String, message: String)
  }

  private var pendingOrigins: MutableSet<String> = mutableSetOf()
  private var attempts: MutableMap<String, Int> = mutableMapOf()
  private var generation = 0

  fun reset() {
    generation += 1
    pendingOrigins = mutableSetOf()
    attempts = mutableMapOf()
  }

  fun addOrigins(origins: Collection<String>) {
    pendingOrigins.addAll(origins)
  }

  /** Submits the first validation request for every pending origin. */
  fun submitAll(session: CustomTabsSession, mode: VerificationMode) {
    val submitGeneration = generation
    for (origin in pendingOrigins.toList()) {
      attempts[origin] = 1
      submit(origin, session, mode, submitGeneration)
    }
  }

  fun onResult(origin: String, validated: Boolean, mode: VerificationMode) {
    if (host.isLaunchSettled || !pendingOrigins.contains(origin)) {
      return
    }

    Log.i(TAG, "Digital Asset Links result for $origin: validated=$validated")

    val decision = VerificationPolicy.onResult(
      mode = mode,
      validated = validated,
      attempt = attempts[origin] ?: 1,
      maxAttempts = VALIDATION_MAX_ATTEMPTS,
      failureCode = "ERR_TWA_VERIFICATION_FAILED",
      failureMessage = "Digital Asset Links verification failed for $origin. Serve " +
        "$origin/.well-known/assetlinks.json with this app's package name and " +
        "signing certificate SHA-256 for the " +
        "delegate_permission/common.handle_all_urls relation."
    )

    applyDecision(origin, decision, mode, generation)
  }

  private fun submit(
    origin: String,
    currentSession: CustomTabsSession,
    mode: VerificationMode,
    submitGeneration: Int
  ) {
    if (submitGeneration != generation ||
      host.isLaunchSettled ||
      !pendingOrigins.contains(origin)
    ) {
      return
    }

    val submitted = try {
      currentSession.validateRelationship(
        CustomTabsService.RELATION_HANDLE_ALL_URLS,
        Uri.parse(origin),
        null
      )
    } catch (error: Exception) {
      Log.w(TAG, "Digital Asset Links validation request failed for $origin.", error)
      false
    }
    if (!submitted) {
      onFailure(
        origin,
        "ERR_TWA_VERIFICATION_UNAVAILABLE",
        "The browser rejected the Digital Asset Links verification request for $origin.",
        mode,
        submitGeneration
      )
    }
  }

  private fun onFailure(
    origin: String,
    code: String,
    message: String,
    mode: VerificationMode,
    submitGeneration: Int
  ) {
    if (submitGeneration != generation ||
      host.isLaunchSettled ||
      !pendingOrigins.contains(origin)
    ) {
      return
    }

    val decision = VerificationPolicy.onResult(
      mode = mode,
      validated = false,
      attempt = attempts[origin] ?: 1,
      maxAttempts = VALIDATION_MAX_ATTEMPTS,
      failureCode = code,
      failureMessage = message
    )
    applyDecision(origin, decision, mode, submitGeneration)
  }

  private fun applyDecision(
    origin: String,
    decision: VerificationDecision,
    mode: VerificationMode,
    decisionGeneration: Int
  ) {
    if (decisionGeneration != generation) {
      return
    }
    when (decision) {
      VerificationDecision.Retry -> {
        val currentAttempts = attempts[origin] ?: 1
        attempts[origin] = currentAttempts + 1
        Log.i(
          TAG,
          "Retrying Digital Asset Links verification for $origin " +
            "(${currentAttempts + 1}/$VALIDATION_MAX_ATTEMPTS)."
        )
        val retryGeneration = decisionGeneration
        handler.post {
          if (retryGeneration != generation ||
            host.isLaunchSettled ||
            !pendingOrigins.contains(origin)
          ) {
            return@post
          }
          val currentSession = sessionProvider()
          if (currentSession == null) {
            host.onVerificationFailed(
              "ERR_TWA_VERIFICATION_UNAVAILABLE",
              "The browser disconnected before Digital Asset Links verification for $origin " +
                "completed."
            )
          } else {
            submit(origin, currentSession, mode, retryGeneration)
          }
        }
      }
      VerificationDecision.Verified -> {
        pendingOrigins.remove(origin)
        attempts.remove(origin)
        if (pendingOrigins.isEmpty()) {
          host.onVerificationSatisfied()
        }
      }
      VerificationDecision.ProceedUnverified -> {
        pendingOrigins.remove(origin)
        attempts.remove(origin)
        host.onVerificationSatisfied()
      }
      is VerificationDecision.Reject -> {
        pendingOrigins.remove(origin)
        attempts.remove(origin)
        host.onVerificationFailed(decision.code, decision.message)
      }
    }
  }

  private companion object {
    const val TAG = "ExpoTwaBridge"
    const val VALIDATION_MAX_ATTEMPTS = 3
  }
}
