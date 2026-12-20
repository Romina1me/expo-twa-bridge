package expo.modules.twabridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceReconnectBackoffTest {

  @Test
  fun `backoff delays are bounded exponential and attempt limited`() {
    assertEquals(500L, ServiceReconnectPolicy.delayForAttempt(1))
    assertEquals(1_000L, ServiceReconnectPolicy.delayForAttempt(2))
    assertEquals(2_000L, ServiceReconnectPolicy.delayForAttempt(3))
    assertEquals(4_000L, ServiceReconnectPolicy.delayForAttempt(4))
    assertEquals(8_000L, ServiceReconnectPolicy.delayForAttempt(5))
    assertNull(ServiceReconnectPolicy.delayForAttempt(0))
    assertNull(ServiceReconnectPolicy.delayForAttempt(6))
  }

  @Test
  fun `repeated connection failures use backoff and stop once exhausted`() {
    val scheduler = FakeTwaScheduler()
    val attempts = mutableListOf<Int>()
    var exhausted = 0
    lateinit var backoff: TwaServiceReconnectBackoff
    backoff = TwaServiceReconnectBackoff(
      scheduler = scheduler,
      onAttempt = { attempt ->
        attempts.add(attempt)
        if (attempt < ServiceReconnectPolicy.MAX_ATTEMPTS) {
          assertTrue(backoff.schedule())
        }
      },
      onExhausted = { exhausted += 1 }
    )

    assertTrue(backoff.schedule())
    assertFalse(backoff.schedule()) // duplicate schedule is ignored

    val expectedDelays = listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L)
    expectedDelays.forEach { delay ->
      assertEquals(delay, scheduler.nextDelayMs)
      scheduler.advanceBy(delay)
    }

    assertEquals(listOf(1, 2, 3, 4, 5), attempts)
    assertEquals(0, scheduler.pendingCount)

    // Exhaustion is reported once and no additional attempt is scheduled.
    assertFalse(backoff.schedule())
    assertFalse(backoff.schedule())
    assertEquals(1, exhausted)
    assertTrue(backoff.isExhausted)
    assertEquals(0, scheduler.pendingCount)
    assertEquals(5, attempts.size)
  }

  @Test
  fun `successful reconnect cancels pending work and resets the budget`() {
    val scheduler = FakeTwaScheduler()
    val attempts = mutableListOf<Int>()
    val backoff = TwaServiceReconnectBackoff(
      scheduler = scheduler,
      onAttempt = { attempts.add(it) },
      onExhausted = {}
    )

    assertTrue(backoff.schedule())
    scheduler.advanceBy(500)
    assertEquals(listOf(1), attempts)
    assertTrue(backoff.schedule())
    assertEquals(1, scheduler.pendingCount)

    backoff.onConnected()
    assertEquals(0, scheduler.pendingCount)
    assertEquals(0, backoff.pendingAttempts)
    assertFalse(backoff.isScheduled)
    assertFalse(backoff.isExhausted)

    // The next cycle starts again at the first delay/attempt.
    assertTrue(backoff.schedule())
    assertEquals(500L, scheduler.nextDelayMs)
    scheduler.advanceBy(500)
    assertEquals(listOf(1, 1), attempts)
  }

  @Test
  fun `reset releases a scheduled reconnect without running it`() {
    val scheduler = FakeTwaScheduler()
    val attempts = mutableListOf<Int>()
    val backoff = TwaServiceReconnectBackoff(
      scheduler = scheduler,
      onAttempt = { attempts.add(it) },
      onExhausted = {}
    )

    assertTrue(backoff.schedule())
    backoff.reset()
    assertEquals(0, scheduler.pendingCount)
    scheduler.advanceBy(60_000)
    assertTrue(attempts.isEmpty())

    assertTrue(backoff.schedule())
    assertEquals(500L, scheduler.nextDelayMs)
    scheduler.advanceBy(500)
    assertEquals(listOf(1), attempts)
  }

  @Test
  fun `destroying during recovery cancels scheduled reconnects`() {
    val scheduler = FakeTwaScheduler()
    val attempts = mutableListOf<Int>()
    val backoff = TwaServiceReconnectBackoff(
      scheduler = scheduler,
      onAttempt = { attempts.add(it) },
      onExhausted = {}
    )

    assertTrue(backoff.schedule())
    backoff.cancel()
    scheduler.advanceBy(60_000)
    assertTrue(attempts.isEmpty())
    assertEquals(0, scheduler.pendingCount)
  }
}
