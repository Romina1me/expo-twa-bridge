package expo.modules.twabridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TwaPostMessageChannelTest {

  @Test
  fun `initial connection validates then opens one channel after navigation`() {
    val f = PostMessageFixture()
    val session = f.prepareLaunch()

    assertEquals(listOf(PostMessageFixture.SOURCE_ORIGIN), session.validatedOrigins)
    assertEquals(1, f.scheduler.pendingCount)

    f.channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, true)
    assertFalse(f.channel.isReady())
    assertEquals(0, session.requestCount)

    f.launchSettled = true
    f.channel.onLaunchSettled()
    assertEquals(0, session.requestCount)

    f.channel.onNavigationFinished()
    assertEquals(1, session.requestCount)
    assertEquals(
      listOf(PostMessageFixture.SOURCE_ORIGIN to PostMessageFixture.TARGET_ORIGIN),
      session.requestOrigins
    )
    assertEquals(1, f.scheduler.pendingCount)
    assertTrue(f.channel.isReady().not())

    f.channel.onMessageChannelReady()
    assertTrue(f.channel.isReady())
    assertEquals(PostMessageChannelStatus.CHANNEL_READY, f.channel.status())
    assertEquals(listOf("channelReady"), f.callback.events)
    assertEquals(0, f.scheduler.pendingCount)
    assertTrue(f.recoveryReasons.isEmpty())
  }

  @Test
  fun `service disconnect invalidates the channel and reconnect restores it`() {
    val f = PostMessageFixture()
    val first = f.openInitialChannel()
    assertEquals("channelReady", f.callback.events.last())

    f.channel.onServiceDisconnected()
    assertFalse(f.channel.isReady())
    assertEquals(PostMessageChannelStatus.SESSION_INVALIDATED, f.channel.status())
    assertTrue(f.channel.shouldRecoverSessionAfterDisconnect())
    assertTrue(f.callback.events.contains("channelClosed"))
    assertEquals("serviceDisconnected", f.callback.events.last())

    // Production clears the browser session and ignores callbacks from it.
    f.session = null
    f.channel.onMessageChannelReady()
    assertFalse(f.channel.isReady())
    assertEquals(0, f.scheduler.pendingCount)

    val replacement = FakePostMessageSession("replacement")
    f.session = replacement
    assertTrue(f.channel.beginRecovery())
    assertFalse(f.channel.beginRecovery())
    f.channel.submitValidation(replacement)
    f.channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, true)
    assertEquals(1, replacement.requestCount)
    f.channel.onMessageChannelReady()

    assertTrue(f.channel.isReady())
    assertEquals("channelReady", f.callback.events.last())
    assertEquals("channelReady", f.callback.events.first())
    assertEquals(2, f.callback.events.count { it == "channelReady" })
    assertEquals(0, f.scheduler.pendingCount)
    assertTrue(f.recoveryReasons.isEmpty())
    assertEquals(1, first.requestCount)
    assertEquals(1, replacement.validatedOrigins.size)
  }

  @Test
  fun `navigation finished during service reconnect does not spend recovery budget`() {
    val f = PostMessageFixture()
    f.openInitialChannel(autoReconnect = true)
    f.channel.onServiceDisconnected()
    // Production clears the browser session while the binding reconnects.
    f.session = null

    f.channel.onNavigationFinished()

    assertTrue(f.recoveryReasons.isEmpty())
    assertFalse(f.channel.isReady())
    assertFalse(f.channel.isRecoveryInProgress())
    assertEquals(0, f.scheduler.pendingCount)

    // The reconnect coordinator rebuilds the session and channel without the
    // navigation having consumed one of the bounded automatic attempts.
    val replacement = FakePostMessageSession("replacement")
    f.session = replacement
    assertTrue(f.channel.beginRecovery())
    f.channel.submitValidation(replacement)
    f.channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, true)
    assertEquals(1, replacement.requestCount)
    f.channel.onMessageChannelReady()
    assertTrue(f.channel.isReady())
    assertTrue(f.recoveryReasons.isEmpty())
    assertEquals(0, f.scheduler.pendingCount)
  }

  @Test
  fun `accepted channel request falls back to ready without waiting for onMessageChannelReady`() {
    val f = PostMessageFixture()
    val first = f.prepareLaunch()
    f.settleLaunch()
    f.channel.onNavigationFinished()
    assertEquals(1, first.requestCount)
    assertEquals(
      PostMessageInitializationTimeouts.CHANNEL_READY_FALLBACK_MS,
      f.scheduler.nextDelayMs
    )

    f.scheduler.advanceBy(
      PostMessageInitializationTimeouts.CHANNEL_READY_FALLBACK_MS - 1
    )
    assertFalse(f.channel.isReady())
    assertTrue(f.callback.events.isEmpty())

    f.scheduler.advanceBy(1)
    assertTrue(f.channel.isReady())
    assertEquals(PostMessageChannelStatus.CHANNEL_READY, f.channel.status())
    assertEquals(listOf("channelReady"), f.callback.events)
    assertTrue(f.recoveryReasons.isEmpty())
    assertEquals(0, f.scheduler.pendingCount)

    // A late browser callback confirms the announcement without repeating it.
    f.channel.onMessageChannelReady()
    assertTrue(f.channel.isReady())
    assertEquals(listOf("channelReady"), f.callback.events)
  }

  @Test
  fun `page message before the browser ready callback completes readiness`() {
    val f = PostMessageFixture()
    f.prepareLaunch()
    f.settleLaunch()
    f.channel.onNavigationFinished()
    assertEquals(1, f.scheduler.pendingCount)

    f.channel.onPostMessage("hello-from-page")

    assertTrue(f.channel.isReady())
    assertEquals(
      listOf("channelReady", "message:hello-from-page"),
      f.callback.events
    )
    assertTrue(f.recoveryReasons.isEmpty())
    assertEquals(0, f.scheduler.pendingCount)
  }

  @Test
  fun `fallback readiness does not reset the recovery budget until a send confirms the channel`() {
    val f = PostMessageFixture()
    val initial = f.prepareLaunch()
    f.settleLaunch()
    f.channel.onNavigationFinished()
    f.scheduler.advanceBy(
      PostMessageInitializationTimeouts.CHANNEL_READY_FALLBACK_MS
    )
    assertTrue(f.channel.isReady())

    // One failed cycle spends the first recovery attempt. The fallback-ready
    // channel was never confirmed, so it must not reset the budget.
    initial.sendResult = -3
    assertEquals(-3, f.channel.postMessage("early"))
    f.channel.onPostMessageFailure("delivery failed")
    assertEquals(1, f.recoveryReasons.size)
    assertFalse(f.channel.isReady())

    val replacement = FakePostMessageSession("replacement")
    f.session = replacement
    assertTrue(f.channel.beginRecovery())
    f.channel.submitValidation(replacement)
    f.channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, true)
    f.scheduler.advanceBy(
      PostMessageInitializationTimeouts.CHANNEL_READY_FALLBACK_MS
    )
    assertTrue(f.channel.isReady())

    // A successful delivery proves the port is attached and resets the budget.
    assertEquals(0, f.channel.postMessage("confirmed"))
    replacement.sendResult = -3
    assertEquals(-3, f.channel.postMessage("early-again"))
    f.channel.onPostMessageFailure("delivery failed")
    assertEquals(2, f.recoveryReasons.size)
  }

  @Test
  fun `validation timeout recovers without leaving a pending request`() {
    val f = PostMessageFixture()
    f.prepareLaunch()
    f.launchSettled = true
    f.channel.onLaunchSettled()
    assertEquals(1, f.scheduler.pendingCount)

    f.scheduler.advanceBy(PostMessageInitializationTimeouts.VALIDATION_TIMEOUT_MS)

    assertEquals(1, f.recoveryReasons.size)
    assertEquals(0, f.scheduler.pendingCount)
    assertFalse(f.channel.isReady())

    val replacement = f.beginRecoveryWith()
    assertTrue(f.channel.isReady())
    assertEquals(1, replacement.validatedOrigins.size)
    assertEquals(1, replacement.requestCount)
    assertEquals(0, f.scheduler.pendingCount)
  }

  @Test
  fun `stale MessagePort is detected on send and receive and rebuilt`() {
    val f = PostMessageFixture()
    val first = f.openInitialChannel()
    val replacement = FakePostMessageSession("replacement")
    f.session = replacement

    // Calls must not touch the replaced session.
    assertNull(f.channel.postMessage("outbound"))
    assertTrue(first.sentMessages.isEmpty())
    assertTrue(replacement.sentMessages.isEmpty())
    assertEquals(1, f.recoveryReasons.size)
    assertTrue(f.callback.events.contains("channelClosed"))
    assertFalse(f.channel.isReady())
    assertEquals(0, f.scheduler.pendingCount)

    val recovered = f.beginRecoveryWith(replacement)
    assertTrue(f.channel.isReady())
    assertEquals(1, recovered.requestCount)
    assertEquals(2, f.callback.events.count { it == "channelReady" })

    // A late message from the stale session must be dropped and trigger recovery.
    val third = FakePostMessageSession("third")
    f.session = third
    f.channel.onPostMessage("late")
    assertFalse(f.channel.isReady())
    assertEquals(2, f.recoveryReasons.size)
    assertTrue(f.callback.messages.isEmpty())

    f.beginRecoveryWith(third)
    assertTrue(f.channel.isReady())
    assertEquals(0, f.scheduler.pendingCount)
  }

  @Test
  fun `a throwing or rejected send invalidates the channel`() {
    val f = PostMessageFixture()
    val session = f.openInitialChannel()
    session.throwOnSend = true

    assertNull(f.channel.postMessage("boom"))
    assertFalse(f.channel.isReady())
    assertEquals(1, f.recoveryReasons.size)

    f.beginRecoveryWith(FakePostMessageSession("second"))
    val second = f.session!!
    second.sendResult = -1
    assertEquals(-1, f.channel.postMessage("rejected"))
    assertFalse(f.channel.isReady())
    assertEquals(2, f.recoveryReasons.size)
  }

  @Test
  fun `messaging error from an early send keeps the channel ready`() {
    val f = PostMessageFixture()
    val session = f.openInitialChannel(autoReconnect = true)

    session.sendResult = -3
    assertEquals(-3, f.channel.postMessage("ready-too-early"))
    assertTrue(f.channel.isReady())
    assertTrue(f.recoveryReasons.isEmpty())

    session.sendResult = 0
    assertEquals(0, f.channel.postMessage("ready"))
    assertTrue(f.recoveryReasons.isEmpty())
  }

  @Test
  fun `navigation during channel initialization replaces the pending request`() {
    val f = PostMessageFixture()
    val session = f.prepareLaunch()
    f.settleLaunch()
    f.channel.onNavigationFinished()
    assertEquals(1, session.requestCount)
    val firstDeadline = f.scheduler.nextDelayMs

    f.channel.onNavigationStarted()
    f.channel.onNavigationFinished()

    assertEquals(2, session.requestCount)
    assertFalse(f.channel.isReady())
    assertEquals(1, f.scheduler.pendingCount)
    assertEquals(firstDeadline, f.scheduler.nextDelayMs)
    assertEquals(0, f.callback.events.count { it == "channelClosed" })

    f.channel.onMessageChannelReady()
    assertTrue(f.channel.isReady())
    assertEquals(1, f.callback.events.count { it == "channelReady" })
    assertEquals(0, f.scheduler.pendingCount)
  }

  @Test
  fun `navigation that never reports completion falls back to opening the channel after the settle timeout`() {
    val f = PostMessageFixture()
    val session = f.prepareLaunch()
    f.settleLaunch()
    f.channel.onNavigationStarted()
    assertEquals(1, f.scheduler.pendingCount)
    assertEquals(0, session.requestCount)

    f.scheduler.advanceBy(PostMessageInitializationTimeouts.NAVIGATION_SETTLE_TIMEOUT_MS - 1)
    assertEquals(0, session.requestCount)
    f.scheduler.advanceBy(1)

    assertEquals(1, session.requestCount)
    assertEquals(1, f.scheduler.pendingCount)
    assertFalse(f.channel.isReady())

    f.channel.onMessageChannelReady()
    assertTrue(f.channel.isReady())
    assertEquals(0, f.scheduler.pendingCount)
    assertTrue(f.recoveryReasons.isEmpty())
  }

  @Test
  fun `late navigation completion after fallback reopens the channel for the committed document`() {
    val f = PostMessageFixture()
    val session = f.openInitialChannel(autoReconnect = true)
    assertEquals(1, session.requestCount)

    f.channel.onNavigationStarted()
    assertEquals(1, f.callback.events.count { it == "channelClosed" })
    f.scheduler.advanceBy(PostMessageInitializationTimeouts.NAVIGATION_SETTLE_TIMEOUT_MS)
    assertEquals(2, session.requestCount)
    assertEquals(1, f.scheduler.pendingCount)

    // The fallback opened a channel before the real completion arrived.
    f.channel.onMessageChannelReady()
    assertTrue(f.channel.isReady())
    assertEquals(2, f.callback.events.count { it == "channelReady" })

    f.channel.onNavigationFinished()
    assertFalse(f.channel.isReady())
    assertEquals(3, session.requestCount)
    assertEquals(1, f.scheduler.pendingCount)

    f.channel.onMessageChannelReady()
    assertTrue(f.channel.isReady())
    assertEquals(3, f.callback.events.count { it == "channelReady" })
    assertEquals(0, f.scheduler.pendingCount)
  }

  @Test
  fun `page reload closes a ready channel without reopening unless autoReconnect is set`() {
    val f = PostMessageFixture()
    val session = f.openInitialChannel(autoReconnect = false)
    val readyCount = f.callback.events.count { it == "channelReady" }

    f.channel.onNavigationStarted()
    f.channel.onNavigationFinished()

    assertEquals(1, session.requestCount)
    assertFalse(f.channel.isReady())
    assertEquals(PostMessageChannelStatus.CHANNEL_CLOSED, f.channel.status())
    assertEquals(1, f.callback.events.count { it == "channelClosed" })
    assertEquals(readyCount, f.callback.events.count { it == "channelReady" })
    assertEquals(0, f.scheduler.pendingCount)
    assertTrue(f.recoveryReasons.isEmpty())
  }

  @Test
  fun `page reload reopens the channel when autoReconnect is enabled`() {
    val f = PostMessageFixture()
    val session = f.openInitialChannel(autoReconnect = true)

    f.channel.onNavigationStarted()
    f.channel.onNavigationFinished()

    assertEquals(2, session.requestCount)
    assertFalse(f.channel.isReady())
    assertEquals(1, f.callback.events.count { it == "channelClosed" })
    assertEquals(1, f.scheduler.pendingCount)

    f.channel.onMessageChannelReady()
    assertTrue(f.channel.isReady())
    assertEquals(2, f.callback.events.count { it == "channelReady" })
    assertEquals("channelClosed", f.callback.events[1])
    assertEquals("channelReady", f.callback.events[2])
    assertEquals(0, f.scheduler.pendingCount)
  }

  @Test
  fun `repeated foreground checks do not duplicate a pending request or healthy channel`() {
    val f = PostMessageFixture()
    val session = f.prepareLaunch()
    f.settleLaunch()
    f.channel.onNavigationFinished()
    assertEquals(1, session.requestCount)

    repeat(6) {
      assertFalse(f.channel.needsForegroundRecovery(true, true))
      assertNull(f.channel.healthIssue(true, true))
    }
    assertEquals(1, session.requestCount)
    assertEquals(1, f.scheduler.pendingCount)

    f.channel.onMessageChannelReady()
    repeat(6) {
      assertFalse(f.channel.needsForegroundRecovery(true, true))
      assertNull(f.channel.healthIssue(true, true))
      assertEquals(0, f.channel.postMessage("message-$it"))
    }
    assertEquals(1, session.requestCount)
    assertEquals(6, session.sentMessages.size)
    assertEquals(0, f.scheduler.pendingCount)
    assertTrue(f.recoveryReasons.isEmpty())
  }

  @Test
  fun `concurrent recovery requests are single flight`() {
    val f = PostMessageFixture()
    val first = f.prepareLaunch()
    f.settleLaunch()
    f.channel.onNavigationFinished()
    f.scheduler.advanceBy(
      PostMessageInitializationTimeouts.CHANNEL_READY_FALLBACK_MS
    )
    assertTrue(f.channel.isReady())
    f.channel.onPostMessageFailure("delivery failed")
    assertEquals(1, f.recoveryReasons.size)

    val replacement = FakePostMessageSession("replacement")
    f.session = replacement
    assertTrue(f.channel.beginRecovery())
    assertFalse(f.channel.beginRecovery())
    assertFalse(f.channel.beginAutomaticRecovery("duplicate"))
    assertTrue(f.channel.isRecoveryInProgress())

    repeat(4) { f.channel.submitValidation(replacement) }
    assertEquals(1, replacement.validatedOrigins.size)
    f.channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, true)
    f.channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, true)
    assertEquals(1, replacement.requestCount)
    assertEquals(1, f.scheduler.pendingCount)

    f.channel.onMessageChannelReady()
    f.channel.onMessageChannelReady()
    assertTrue(f.channel.isReady())
    // One ready from the fallback of the initial request and one from recovery.
    assertEquals(2, f.callback.events.count { it == "channelReady" })
    assertEquals(0, f.scheduler.pendingCount)
    assertEquals(1, first.requestCount)
  }

  @Test
  fun `repeated channel failures stop at the automatic retry budget`() {
    val f = PostMessageFixture()
    val initial = f.prepareLaunch()
    f.settleLaunch()
    f.channel.onNavigationFinished()
    var active = initial

    repeat(PostMessageInitializationTimeouts.MAX_AUTOMATIC_RECOVERY_ATTEMPTS) { attempt ->
      f.scheduler.advanceBy(
        PostMessageInitializationTimeouts.CHANNEL_READY_FALLBACK_MS
      )
      assertTrue(f.channel.isReady())
      active.sendResult = -3
      assertEquals(-3, f.channel.postMessage("early-$attempt"))
      f.channel.onPostMessageFailure("delivery failed")
      assertEquals(attempt + 1, f.recoveryReasons.size)

      val replacement = FakePostMessageSession("recovery-$attempt")
      f.session = replacement
      active = replacement
      assertTrue(f.channel.beginRecovery())
      f.channel.submitValidation(replacement)
      f.channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, true)
      assertEquals(1, replacement.requestCount)
    }

    f.scheduler.advanceBy(
      PostMessageInitializationTimeouts.CHANNEL_READY_FALLBACK_MS
    )
    assertTrue(f.channel.isReady())
    active.sendResult = -3
    assertEquals(-3, f.channel.postMessage("early-final"))
    f.channel.onPostMessageFailure("delivery failed")
    assertEquals(
      PostMessageInitializationTimeouts.MAX_AUTOMATIC_RECOVERY_ATTEMPTS,
      f.recoveryReasons.size
    )
    assertTrue(f.channel.status() == PostMessageChannelStatus.CHANNEL_FAILED)
    assertEquals(1, f.callback.errors.size)
    assertEquals("ERR_TWA_POSTMESSAGE_UNAVAILABLE", f.callback.errors.single().first)
    assertEquals(0, f.scheduler.pendingCount)
    assertFalse(f.channel.isReady())
    assertFalse(f.channel.isRecoveryInProgress())
  }

  @Test
  fun `navigating back after the recovery budget is exhausted starts a fresh cycle`() {
    val f = PostMessageFixture()
    val session = f.prepareLaunch()
    f.settleLaunch()
    f.channel.onNavigationFinished()
    session.sendResult = -3

    repeat(PostMessageInitializationTimeouts.MAX_AUTOMATIC_RECOVERY_ATTEMPTS) { attempt ->
      f.scheduler.advanceBy(
        PostMessageInitializationTimeouts.CHANNEL_READY_FALLBACK_MS
      )
      assertEquals(-3, f.channel.postMessage("early-$attempt"))
      f.channel.onPostMessageFailure("delivery failed")
      assertEquals(attempt + 1, f.recoveryReasons.size)
      assertTrue(f.channel.beginRecovery())
      f.channel.submitValidation(session)
      f.channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, true)
    }
    f.scheduler.advanceBy(
      PostMessageInitializationTimeouts.CHANNEL_READY_FALLBACK_MS
    )
    assertEquals(-3, f.channel.postMessage("early-final"))
    f.channel.onPostMessageFailure("delivery failed")
    assertEquals(
      PostMessageInitializationTimeouts.MAX_AUTOMATIC_RECOVERY_ATTEMPTS,
      f.recoveryReasons.size
    )
    assertEquals(PostMessageChannelStatus.CHANNEL_FAILED, f.channel.status())
    val errorsBefore = f.callback.errors.size
    assertEquals(1, errorsBefore)

    // Returning from a foreign origin (for example a payment gateway) is a
    // new navigation and must not stay permanently failed.
    val validatedBefore = session.validatedOrigins.size
    val requestsBefore = session.requestCount
    val recoveriesBefore = f.recoveryReasons.size
    f.channel.onNavigationStarted()
    f.channel.onNavigationFinished()
    assertEquals(validatedBefore + 1, session.validatedOrigins.size)
    f.channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, true)
    assertEquals(requestsBefore + 1, session.requestCount)
    assertEquals(errorsBefore, f.callback.errors.size)
    assertFalse(f.channel.isReady())

    f.scheduler.advanceBy(
      PostMessageInitializationTimeouts.CHANNEL_READY_FALLBACK_MS
    )
    assertTrue(f.channel.isReady())
    assertEquals(recoveriesBefore, f.recoveryReasons.size)
    assertEquals(errorsBefore, f.callback.errors.size)

    // The fresh cycle has its full bounded recovery budget again.
    session.sendResult = -3
    assertEquals(-3, f.channel.postMessage("fresh-failure"))
    f.channel.onPostMessageFailure("delivery failed")
    assertEquals(recoveriesBefore + 1, f.recoveryReasons.size)
  }

  @Test
  fun `destruction during recovery cancels pending callbacks and scheduled work`() {
    val f = PostMessageFixture()
    f.prepareLaunch()
    f.settleLaunch()
    f.channel.onNavigationFinished()
    f.scheduler.advanceBy(
      PostMessageInitializationTimeouts.CHANNEL_READY_FALLBACK_MS
    )
    f.channel.onPostMessageFailure("delivery failed")
    f.session = FakePostMessageSession("replacement")
    assertTrue(f.channel.beginRecovery())
    f.channel.submitValidation(f.session!!)
    assertTrue(f.scheduler.pendingCount > 0)

    val eventsBeforeDestroy = f.callback.events.toList()
    f.channel.destroy()
    f.destroyed = true

    assertEquals(0, f.scheduler.pendingCount)
    assertFalse(f.channel.isEnabled())
    assertFalse(f.channel.isReady())
    assertFalse(f.channel.isRecoveryInProgress())
    assertEquals(eventsBeforeDestroy, f.callback.events)

    f.scheduler.advanceBy(60_000)
    assertEquals(eventsBeforeDestroy, f.callback.events)
    assertTrue(f.recoveryReasons.size == 1)
  }

  @Test
  fun `destroying a ready channel reports it closed once and cleans deadlines`() {
    val f = PostMessageFixture()
    f.openInitialChannel()
    assertTrue(f.channel.destroy())
    assertFalse(f.channel.isReady())
    assertEquals(1, f.callback.events.count { it == "channelClosed" })
    assertEquals(0, f.scheduler.pendingCount)

    f.destroyed = true
    assertFalse(f.channel.destroy())
    assertEquals(1, f.callback.events.count { it == "channelClosed" })
  }

  @Test
  fun `process recreation and a fresh launch reset all previous state`() {
    val f = PostMessageFixture()
    f.openInitialChannel()
    assertEquals(1, f.callback.events.count { it == "channelReady" })

    f.launchSettled = false
    val second = f.prepareLaunch(FakePostMessageSession("second"), autoReconnect = true)
    // A callback from the old launch must not complete the new request.
    f.channel.onMessageChannelReady()
    assertEquals(1, f.callback.events.count { it == "channelReady" })
    assertFalse(f.channel.isReady())

    f.channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, true)
    f.launchSettled = true
    f.channel.onLaunchSettled()
    f.channel.onNavigationFinished()
    assertEquals(1, second.requestCount)
    f.channel.onMessageChannelReady()
    assertTrue(f.channel.isReady())
    assertEquals(2, f.callback.events.count { it == "channelReady" })
    assertEquals(0, f.scheduler.pendingCount)

    // A completely fresh fixture behaves like a newly created process.
    val recreated = PostMessageFixture()
    recreated.openInitialChannel()
    assertTrue(recreated.channel.isReady())
    assertEquals(0, recreated.scheduler.pendingCount)
  }

  @Test
  fun `health checks classify disconnected stale missing and failed states`() {
    val pending = PostMessageFixture()
    val pendingSession = pending.prepareLaunch()
    pending.settleLaunch()
    pending.channel.onNavigationFinished()
    assertEquals(
      PostMessageHealthIssue.SERVICE_DISCONNECTED,
      pending.channel.healthIssue(serviceConnected = false, sessionAvailable = false)
    )
    pending.session = null
    assertEquals(
      PostMessageHealthIssue.SESSION_MISSING,
      pending.channel.healthIssue(serviceConnected = true, sessionAvailable = false)
    )
    assertEquals(1, pendingSession.requestCount)

    val stale = PostMessageFixture()
    stale.openInitialChannel()
    stale.session = FakePostMessageSession("stale")
    assertEquals(
      PostMessageHealthIssue.STALE_MESSAGE_PORT,
      stale.channel.healthIssue(serviceConnected = true, sessionAvailable = true)
    )

    val failedValidation = PostMessageFixture()
    failedValidation.prepareLaunch()
    failedValidation.settleLaunch(validate = false)
    repeat(3) {
      failedValidation.channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, false)
    }
    assertEquals(
      PostMessageHealthIssue.VALIDATION_FAILED,
      failedValidation.channel.healthIssue(serviceConnected = true, sessionAvailable = true)
    )

    val unrequested = PostMessageFixture()
    val unrequestedSession = unrequested.prepareLaunch()
    unrequested.channel.onNavigationFinished()
    unrequested.channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, true)
    assertEquals(0, unrequestedSession.requestCount)
    unrequested.launchSettled = true
    assertEquals(
      PostMessageHealthIssue.CHANNEL_NOT_REQUESTED,
      unrequested.channel.healthIssue(serviceConnected = true, sessionAvailable = true)
    )
    unrequested.channel.onLaunchSettled()
    assertEquals(1, unrequestedSession.requestCount)
    assertNull(unrequested.channel.healthIssue(serviceConnected = true, sessionAvailable = true))
  }

  @Test
  fun `missing session when requesting the channel starts automatic recovery`() {
    val f = PostMessageFixture()
    f.prepareLaunch()
    f.channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, true)
    f.launchSettled = true
    f.channel.onLaunchSettled()
    f.session = null
    f.channel.onNavigationFinished()

    assertEquals(1, f.recoveryReasons.size)
    assertEquals(0, f.scheduler.pendingCount)
    assertFalse(f.channel.isReady())
    assertEquals(PostMessageChannelStatus.SESSION_INVALIDATED, f.channel.status())

    val replacement = f.beginRecoveryWith(FakePostMessageSession("replacement"))
    assertTrue(f.channel.isReady())
    assertEquals(1, replacement.requestCount)
  }

  @Test
  fun `reporting a channel error cancels pending initialization deadlines`() {
    val f = PostMessageFixture()
    f.prepareLaunch()
    assertEquals(1, f.scheduler.pendingCount)

    f.channel.emitChannelError(
      "ERR_TWA_POSTMESSAGE_UNAVAILABLE",
      "The browser could not create a session.",
      null
    )

    assertEquals(0, f.scheduler.pendingCount)
    assertEquals(1, f.callback.errors.size)
    assertEquals(PostMessageChannelStatus.CHANNEL_FAILED, f.channel.status())
    f.scheduler.advanceBy(60_000)
    assertTrue(f.recoveryReasons.isEmpty())
  }

  @Test
  fun `destroy suppresses callbacks from late browser events`() {
    val f = PostMessageFixture()
    f.openInitialChannel()
    val eventsBeforeDestroy = f.callback.events.toList()

    assertTrue(f.channel.destroy())
    f.channel.onMessageChannelReady()
    f.channel.onPostMessage("late")
    f.channel.emitChannelError("ERR_TWA_POSTMESSAGE_UNAVAILABLE", "late", null)
    f.channel.onServiceDisconnected()
    f.channel.onNavigationFinished()
    f.scheduler.advanceBy(60_000)

    assertEquals(eventsBeforeDestroy + "channelClosed", f.callback.events)
    assertEquals(0, f.scheduler.pendingCount)
    assertFalse(f.channel.isEnabled())
    assertFalse(f.channel.destroy())
  }

  @Test
  fun `synchronous rejection allows a later navigation to validate and request again`() {
    val f = PostMessageFixture()
    val session = FakePostMessageSession()
    session.validationAccepted = false
    f.prepareLaunch(session)
    assertEquals(3, session.validatedOrigins.size)
    assertEquals("ERR_TWA_POSTMESSAGE_UNAVAILABLE", f.callback.errors.single().first)
    assertEquals(0, f.scheduler.pendingCount)

    session.validationAccepted = true
    session.channelAccepted = false
    f.launchSettled = true
    f.channel.onNavigationFinished()
    assertEquals(4, session.validatedOrigins.size)
    f.channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, true)
    assertEquals(1, session.requestCount)
    assertFalse(f.channel.isReady())
    assertEquals(2, f.callback.errors.size)
    assertEquals("ERR_TWA_POSTMESSAGE_UNAVAILABLE", f.callback.errors.last().first)
    assertEquals(0, f.scheduler.pendingCount)

    session.channelAccepted = true
    f.channel.onNavigationStarted()
    f.channel.onNavigationFinished()
    assertEquals(2, session.requestCount)
    f.channel.onMessageChannelReady()
    assertTrue(f.channel.isReady())
    assertEquals(0, f.scheduler.pendingCount)
  }

  @Test
  fun `negative origin validation retries and succeeds within three attempts`() {
    val f = PostMessageFixture()
    val session = f.prepareLaunch()
    assertEquals(1, session.validatedOrigins.size)

    f.channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, false)
    assertEquals(2, session.validatedOrigins.size)
    assertEquals(PostMessageChannelStatus.VALIDATION_PENDING, f.channel.status())
    assertEquals(1, f.scheduler.pendingCount)
    assertTrue(f.callback.errors.isEmpty())

    f.channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, false)
    assertEquals(3, session.validatedOrigins.size)
    assertEquals(PostMessageChannelStatus.VALIDATION_PENDING, f.channel.status())
    assertEquals(1, f.scheduler.pendingCount)
    assertTrue(f.callback.errors.isEmpty())

    f.channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, true)
    f.settleLaunch(validate = false)
    f.channel.onNavigationFinished()
    assertEquals(1, session.requestCount)
    f.channel.onMessageChannelReady()
    assertTrue(f.channel.isReady())
    assertTrue(f.callback.errors.isEmpty())
    assertEquals(0, f.scheduler.pendingCount)
  }

  @Test
  fun `negative origin validation reports failure only after three attempts`() {
    val f = PostMessageFixture()
    val session = f.prepareLaunch()

    repeat(2) { attempt ->
      f.channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, false)
      assertEquals(attempt + 2, session.validatedOrigins.size)
      assertTrue(f.callback.errors.isEmpty())
    }
    f.channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, false)

    assertEquals(3, session.validatedOrigins.size)
    assertEquals(1, f.callback.errors.size)
    assertEquals(
      "ERR_TWA_POSTMESSAGE_VERIFICATION_FAILED",
      f.callback.errors.single().first
    )
    assertEquals(PostMessageChannelStatus.VALIDATION_FAILED, f.channel.status())
    assertEquals(0, f.scheduler.pendingCount)
  }

  @Test
  fun `synchronously rejected validation retries and then succeeds`() {
    val f = PostMessageFixture()
    val session = FakePostMessageSession()
    session.validationRejectionsRemaining = 2
    f.prepareLaunch(session)

    assertEquals(3, session.validatedOrigins.size)
    assertEquals(PostMessageChannelStatus.VALIDATION_PENDING, f.channel.status())
    assertEquals(1, f.scheduler.pendingCount)
    assertTrue(f.callback.errors.isEmpty())

    f.channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, true)
    f.settleLaunch(validate = false)
    f.channel.onNavigationFinished()
    assertEquals(1, session.requestCount)
    f.channel.onMessageChannelReady()
    assertTrue(f.channel.isReady())
  }

  @Test
  fun `throwing validation retries three times and reports unavailable`() {
    val f = PostMessageFixture()
    val session = FakePostMessageSession()
    session.throwOnValidation = true
    f.prepareLaunch(session)

    assertEquals(3, session.validatedOrigins.size)
    assertEquals(1, f.callback.errors.size)
    assertEquals("ERR_TWA_POSTMESSAGE_UNAVAILABLE", f.callback.errors.single().first)
    assertEquals(PostMessageChannelStatus.VALIDATION_FAILED, f.channel.status())
    assertEquals(0, f.scheduler.pendingCount)
  }

  @Test
  fun `delivery failure while device is locked defers recovery until unlock`() {
    val f = PostMessageFixture()
    val first = f.prepareLaunch()
    f.settleLaunch()
    f.channel.onNavigationFinished()
    assertEquals(1, first.requestCount)
    f.scheduler.advanceBy(
      PostMessageInitializationTimeouts.CHANNEL_READY_FALLBACK_MS
    )
    assertTrue(f.channel.isReady())

    f.deviceInteractive = false
    f.channel.onPostMessageFailure("delivery failed")

    assertTrue(f.recoveryReasons.isEmpty())
    assertFalse(f.channel.isRecoveryInProgress())
    assertFalse(f.channel.isReady())
    assertEquals(0, f.scheduler.pendingCount)
    assertEquals(PostMessageChannelStatus.SESSION_INVALIDATED, f.channel.status())
    assertTrue(f.callback.events.contains("channelClosed"))

    // Still locked: nothing starts yet.
    assertFalse(f.channel.onDeviceInteractive())
    assertTrue(f.recoveryReasons.isEmpty())

    f.deviceInteractive = true
    assertTrue(f.channel.onDeviceInteractive())
    assertEquals(1, f.recoveryReasons.size)
    assertEquals(0, f.scheduler.pendingCount)

    val replacement = f.beginRecoveryWith(FakePostMessageSession("replacement"))
    assertTrue(f.channel.isReady())
    assertEquals(1, replacement.requestCount)
    assertEquals(0, f.scheduler.pendingCount)
  }

  @Test
  fun `locked validation timeout defers recovery and does not consume retry budget`() {
    val f = PostMessageFixture()
    val session = f.prepareLaunch()
    f.deviceInteractive = false
    f.settleLaunch(validate = false)

    f.scheduler.advanceBy(PostMessageInitializationTimeouts.VALIDATION_TIMEOUT_MS)
    assertTrue(f.recoveryReasons.isEmpty())
    assertFalse(f.channel.isRecoveryInProgress())
    assertEquals(0, f.scheduler.pendingCount)
    assertEquals(1, session.validatedOrigins.size)

    f.deviceInteractive = true
    assertTrue(f.channel.onDeviceInteractive())
    assertEquals(1, f.recoveryReasons.size)

    // The deferred recovery still has the full automatic retry budget: a
    // failed recovery does not immediately jump to a terminal error.
    val replacement = FakePostMessageSession("replacement")
    f.session = replacement
    assertTrue(f.channel.beginRecovery())
    f.channel.submitValidation(replacement)
    assertEquals(1, replacement.validatedOrigins.size)
    assertEquals(0, f.callback.errors.size)
  }
}
