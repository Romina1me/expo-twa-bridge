package expo.modules.twabridge

import android.os.Handler

/** A cancellation handle for one scheduled task. */
internal fun interface TwaScheduledTask {
  fun cancel()
}

/**
 * Small scheduling abstraction used by recovery logic. Production schedules on
 * the main [Handler]; tests can drive a deterministic scheduler.
 */
internal interface TwaScheduler {
  fun postDelayed(delayMs: Long, action: () -> Unit): TwaScheduledTask
}

internal class HandlerTwaScheduler(private val handler: Handler) : TwaScheduler {
  override fun postDelayed(delayMs: Long, action: () -> Unit): TwaScheduledTask {
    val runnable = Runnable { action() }
    handler.postDelayed(runnable, delayMs)
    return TwaScheduledTask { handler.removeCallbacks(runnable) }
  }
}

/**
 * Bounded exponential backoff for Custom Tabs service reconnection.
 *
 * Only one reconnect attempt may be pending at a time. A successful connection
 * resets the attempt budget; exhausting the budget reports exhaustion once and
 * stops scheduling until the owner explicitly resets the cycle.
 */
internal class TwaServiceReconnectBackoff(
  private val scheduler: TwaScheduler,
  private val onAttempt: (Int) -> Unit,
  private val onExhausted: () -> Unit,
  private val policy: ServiceReconnectPolicy = ServiceReconnectPolicy
) {
  private var attempts = 0
  private var scheduled: TwaScheduledTask? = null
  private var token = 0
  private var exhaustedNotified = false

  val pendingAttempts: Int
    get() = attempts

  val isScheduled: Boolean
    get() = scheduled != null

  val isExhausted: Boolean
    get() = exhaustedNotified

  /** Schedules the next attempt, or returns false when one is already pending. */
  @Synchronized
  fun schedule(): Boolean {
    if (scheduled != null) {
      return false
    }
    if (attempts >= policy.MAX_ATTEMPTS) {
      if (!exhaustedNotified) {
        exhaustedNotified = true
        onExhausted()
      }
      return false
    }

    val nextAttempt = attempts + 1
    val delayMs = policy.delayForAttempt(nextAttempt)
    if (delayMs == null) {
      if (!exhaustedNotified) {
        exhaustedNotified = true
        onExhausted()
      }
      return false
    }

    val scheduleToken = ++token
    scheduled = scheduler.postDelayed(delayMs) {
      synchronized(this) {
        if (scheduleToken != token) {
          return@synchronized
        }
        scheduled = null
        attempts = nextAttempt
      }
      onAttempt(nextAttempt)
    }
    return true
  }

  /** Cancels any pending attempt and marks the connection healthy again. */
  @Synchronized
  fun onConnected() {
    cancelLocked()
    attempts = 0
    exhaustedNotified = false
  }

  /** Cancels pending work without resetting the attempt budget. */
  @Synchronized
  fun cancel() {
    cancelLocked()
  }

  /** Cancels pending work and starts a fresh attempt budget. */
  @Synchronized
  fun reset() {
    cancelLocked()
    attempts = 0
    exhaustedNotified = false
  }

  private fun cancelLocked() {
    token += 1
    scheduled?.cancel()
    scheduled = null
  }
}

internal object ServiceReconnectPolicy {
  const val INITIAL_BACKOFF_MS = 500L
  const val MAX_BACKOFF_MS = 8_000L
  const val MAX_ATTEMPTS = 5
  const val CONNECT_TIMEOUT_MS = 8_000L

  /** Returns the bounded exponential delay for a 1-based attempt number. */
  fun delayForAttempt(attempt: Int): Long? {
    if (attempt < 1 || attempt > MAX_ATTEMPTS) {
      return null
    }
    var delay = INITIAL_BACKOFF_MS
    repeat(attempt - 1) {
      delay = minOf(delay * 2, MAX_BACKOFF_MS)
    }
    return minOf(delay, MAX_BACKOFF_MS)
  }
}
