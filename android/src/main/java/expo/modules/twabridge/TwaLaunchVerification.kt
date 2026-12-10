package expo.modules.twabridge

import android.net.Uri
import android.os.Handler
import android.util.Log
import androidx.browser.customtabs.CustomTabsService
import androidx.browser.customtabs.CustomTabsSession

/**
 * Tracks the Digital Asset Links checks a TWA launch has to pass before the
 * intent is dispatched: the pending origins, their retry counters and per-attempt
 * deadlines. Successful checks are reported through [Host.onVerificationSatisfied]
 * and unrecoverable ones through [Host.onVerificationFailed].
 *
 * A result can be `false` on the first cold request even when the origin serves a
 * valid `assetlinks.json` (for example the first launch right after install); a
 * later request usually succeeds, so failures are retried a few times before
 * being reported. Permissive mode never blocks on this.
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
  private var timeouts: MutableMap<String, Runnable> = mutableMapOf()

  fun reset() {
    cancelAllTimeouts()
    pendingOrigins = mutableSetOf()
    attempts = mutableMapOf()
    timeouts = mutableMapOf()
  }

  fun addOrigins(origins: Collection<String>) {
    pendingOrigins.addAll(origins)
  }

  /** Submits the first validation request for every pending origin. */
  fun submitAll(session: CustomTabsSession, mode: VerificationMode) {
    for (origin in pendingOrigins.toList()) {
      attempts[origin] = 1
      submit(origin, session, mode)
    }
  }

  fun onResult(origin: String, validated: Boolean, mode: VerificationMode) {
    if (host.isLaunchSettled || !pendingOrigins.contains(origin)) {
      return
    }

    cancelTimeout(origin)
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

    applyDecision(origin, decision, mode)
  }

  fun cancelAllTimeouts() {
    timeouts.values.forEach { handler.removeCallbacks(it) }
    timeouts.clear()
  }

  private fun submit(origin: String, currentSession: CustomTabsSession, mode: VerificationMode) {
    if (host.isLaunchSettled || !pendingOrigins.contains(origin)) {
      return
    }

    val submitted = currentSession.validateRelationship(
      CustomTabsService.RELATION_HANDLE_ALL_URLS,
      Uri.parse(origin),
      null
    )
    if (!submitted) {
      onFailure(
        origin,
        "ERR_TWA_VERIFICATION_UNAVAILABLE",
        "The browser rejected the Digital Asset Links verification request for $origin.",
        mode
      )
      return
    }

    armTimeout(origin, mode)
  }

  /**
   * Each attempt gets its own deadline so a browser that never answers still
   * consumes an attempt and is retried, instead of failing the launch without
   * exhausting [VALIDATION_MAX_ATTEMPTS].
   */
  private fun armTimeout(origin: String, mode: VerificationMode) {
    cancelTimeout(origin)

    val timeout = Runnable {
      timeouts.remove(origin)
      if (host.isLaunchSettled || !pendingOrigins.contains(origin)) {
        return@Runnable
      }
      Log.i(TAG, "Digital Asset Links verification timed out for $origin.")
      onFailure(
        origin,
        "ERR_TWA_VERIFICATION_TIMEOUT",
        "Digital Asset Links verification timed out for $origin. The browser did not " +
          "respond within ${VALIDATION_ATTEMPT_TIMEOUT_MS / 1000} seconds.",
        mode
      )
    }

    timeouts[origin] = timeout
    handler.postDelayed(timeout, VALIDATION_ATTEMPT_TIMEOUT_MS)
  }

  private fun cancelTimeout(origin: String) {
    timeouts.remove(origin)?.let { handler.removeCallbacks(it) }
  }

  private fun onFailure(origin: String, code: String, message: String, mode: VerificationMode) {
    if (host.isLaunchSettled || !pendingOrigins.contains(origin)) {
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

    applyDecision(origin, decision, mode)
  }

  private fun applyDecision(
    origin: String,
    decision: VerificationDecision,
    mode: VerificationMode
  ) {
    when (decision) {
      VerificationDecision.Retry -> {
        cancelTimeout(origin)
        val currentAttempts = attempts[origin] ?: 1
        attempts[origin] = currentAttempts + 1
        Log.i(
          TAG,
          "Retrying Digital Asset Links verification for $origin " +
            "(${currentAttempts + 1}/$VALIDATION_MAX_ATTEMPTS)."
        )
        handler.postDelayed(
          {
            val currentSession = sessionProvider()
            if (currentSession == null) {
              host.onVerificationFailed(
                "ERR_TWA_VERIFICATION_UNAVAILABLE",
                "The browser disconnected before Digital Asset Links verification for $origin " +
                  "completed."
              )
            } else {
              submit(origin, currentSession, mode)
            }
          },
          VALIDATION_RETRY_DELAY_MS
        )
      }
      VerificationDecision.Verified -> {
        cancelTimeout(origin)
        pendingOrigins.remove(origin)
        attempts.remove(origin)
        if (pendingOrigins.isEmpty()) {
          host.onVerificationSatisfied()
        }
      }
      VerificationDecision.ProceedUnverified -> {
        cancelTimeout(origin)
        pendingOrigins.remove(origin)
        attempts.remove(origin)
        host.onVerificationSatisfied()
      }
      is VerificationDecision.Reject -> {
        cancelTimeout(origin)
        pendingOrigins.remove(origin)
        attempts.remove(origin)
        host.onVerificationFailed(decision.code, decision.message)
      }
    }
  }

  private companion object {
    const val VALIDATION_MAX_ATTEMPTS = 3
    const val VALIDATION_RETRY_DELAY_MS = 1_500L
    const val VALIDATION_ATTEMPT_TIMEOUT_MS = 10_000L
  }
}
