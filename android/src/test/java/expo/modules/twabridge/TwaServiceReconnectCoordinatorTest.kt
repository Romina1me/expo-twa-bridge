package expo.modules.twabridge

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsServiceConnection
import androidx.browser.customtabs.CustomTabsSession
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Creates AndroidX client/session instances on the JVM without a browser. */
private object AndroidXStubs {
  private const val SERVICE_CLASS = "android.support.customtabs.ICustomTabsService"
  private const val CALLBACK_CLASS = "android.support.customtabs.ICustomTabsCallback"

  private fun defaultValue(type: Class<*>): Any? = when (type) {
    Boolean::class.javaPrimitiveType -> false
    Byte::class.javaPrimitiveType -> 0.toByte()
    Short::class.javaPrimitiveType -> 0.toShort()
    Int::class.javaPrimitiveType -> 0
    Long::class.javaPrimitiveType -> 0L
    Float::class.javaPrimitiveType -> 0f
    Double::class.javaPrimitiveType -> 0.0
    Char::class.javaPrimitiveType -> '\u0000'
    else -> null
  }

  private fun proxy(className: String, onMethod: (String, Array<out Any?>?) -> Any?): Any {
    val type = Class.forName(className)
    return Proxy.newProxyInstance(
      type.classLoader,
      arrayOf(type)
    ) { proxy, method, args ->
      when (method.name) {
        "toString" -> "Stub($className)"
        "hashCode" -> System.identityHashCode(proxy)
        "equals" -> proxy === args?.firstOrNull()
        "asBinder" -> null
        else -> onMethod(method.name, args) ?: defaultValue(method.returnType)
      }
    }
  }

  fun newClient(): CustomTabsClient {
    val service = proxy(SERVICE_CLASS) { name, _ ->
      if (name == "warmup") true else null
    }
    val constructor = CustomTabsClient::class.java.getDeclaredConstructor(
      Class.forName(SERVICE_CLASS),
      ComponentName::class.java,
      Context::class.java
    )
    constructor.isAccessible = true
    return constructor.newInstance(
      service,
      ComponentName("com.example.browser", "BrowserService"),
      ContextWrapper(null)
    )
  }

  fun newSession(): CustomTabsSession {
    val service = proxy(SERVICE_CLASS) { _, _ -> null }
    val callback = proxy(CALLBACK_CLASS) { name, _ ->
      if (name == "getInterfaceVersion") 1 else null
    }
    val constructor = CustomTabsSession::class.java.getDeclaredConstructor(
      Class.forName(SERVICE_CLASS),
      Class.forName(CALLBACK_CLASS),
      ComponentName::class.java,
      PendingIntent::class.java
    )
    constructor.isAccessible = true
    return constructor.newInstance(
      service,
      callback,
      ComponentName("com.example.browser", "BrowserService"),
      null
    )
  }
}

/**
 * Wires the real browser connection, PostMessage channel and reconnect
 * coordinator together, substituting only the Android service binding and
 * browser session objects.
 */
private class RecoveryHarness {
  val scheduler = FakeTwaScheduler()
  val callback = RecordingCallback()
  val component = ComponentName("com.example.browser", "BrowserService")
  val client = AndroidXStubs.newClient()
  val dummySession = AndroidXStubs.newSession()

  var launchSettled = false
  var destroyed = false
  var currentSession: FakePostMessageSession? = null
  var bindAccepted = true
  var createSessionSucceeds = true

  var bindCount = 0
  var unbindCount = 0
  var createSessionCount = 0
  var latestConnection: CustomTabsServiceConnection? = null
  var coordinatorRef: TwaServiceReconnectCoordinator? = null
  val hostEvents = mutableListOf<String>()

  val browserConnection: TwaBrowserConnection = TwaBrowserConnection(
    appContext = ContextWrapper(null),
    timelineProvider = { LaunchTimeline() },
    scheduler = scheduler,
    host = object : TwaBrowserConnection.Host {
      override val isLaunchSettled: Boolean
        get() = this@RecoveryHarness.launchSettled

      override val isDestroyed: Boolean
        get() = this@RecoveryHarness.destroyed

      override fun onServiceConnectedAfterLaunch(client: CustomTabsClient) {
        hostEvents.add("connected")
        coordinatorRef?.handle(client)
      }

      override fun onServiceDisconnectedBeforeLaunch() {
        hostEvents.add("disconnectedBeforeLaunch")
      }

      override fun onServiceDisconnectedAfterLaunch() {
        hostEvents.add("disconnected")
        channel.onServiceDisconnected()
      }

      override fun onServiceReconnectExhausted(message: String, cause: Throwable?) {
        hostEvents.add("reconnectExhausted")
        channel.recoveryFailed(message, cause)
      }

      override fun onConnectFailure(message: String, cause: Throwable?) {
        hostEvents.add("connectFailure")
        if (launchSettled) channel.recoveryFailed(message, cause)
      }

      override fun onBindRejected() {
        hostEvents.add("bindRejected")
        if (launchSettled) {
          channel.recoveryFailed(
            "Could not reconnect to the browser's Custom Tabs service.",
            null
          )
        }
      }

      override fun onSessionUnavailable() {
        hostEvents.add("sessionUnavailable")
        if (launchSettled) channel.recoveryFailed("No browser session.", null)
      }

      override fun onRelationshipValidation(
        relation: Int,
        origin: String,
        result: Boolean
      ) = Unit

      override fun onNavigationEvent(signal: NavigationSignal) = Unit

      override fun onMessageChannelReady() {
        channel.onMessageChannelReady()
      }

      override fun onPostMessage(data: String) {
        channel.onPostMessage(data)
      }
    },
    binder = { _, _, connection ->
      bindCount += 1
      latestConnection = connection
      bindAccepted
    },
    unbinder = { _, _ -> unbindCount += 1 },
    sessionFactory = { _, _ ->
      createSessionCount += 1
      if (createSessionSucceeds) dummySession else null
    }
  )

  val channel: TwaPostMessageChannel = TwaPostMessageChannel(
    scheduler = scheduler,
    sessionProvider = { currentSession },
    callbackProvider = { callback },
    launchSettledProvider = { launchSettled },
    destroyedProvider = { destroyed },
    clock = { scheduler.now },
    onRecoveryRequired = { reason -> coordinatorRef?.recoverAutomatically(reason) },
    sessionAdapter = { currentSession ?: error("No fake PostMessage session") }
  )

  val coordinator = TwaServiceReconnectCoordinator(
    browserConnection = browserConnection,
    postMessageChannel = channel
  ).also { coordinatorRef = it }

  fun startReadyLaunch(autoReconnect: Boolean = false): FakePostMessageSession {
    val initial = FakePostMessageSession("initial")
    currentSession = initial
    channel.reset(
      PostMessageFixture.SOURCE_ORIGIN,
      PostMessageFixture.TARGET_ORIGIN,
      autoReconnect
    )
    channel.submitValidation(initial)

    browserConnection.connect("com.example.browser") { }
    latestConnection!!.onCustomTabsServiceConnected(component, client)
    assertEquals(dummySession, browserConnection.session)

    channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, true)
    launchSettled = true
    channel.onLaunchSettled()
    channel.onNavigationFinished()
    channel.onMessageChannelReady()
    assertTrue(channel.isReady())
    return initial
  }

  fun startPendingLaunch(): FakePostMessageSession {
    val initial = FakePostMessageSession("initial")
    currentSession = initial
    channel.reset(
      PostMessageFixture.SOURCE_ORIGIN,
      PostMessageFixture.TARGET_ORIGIN,
      false
    )
    channel.submitValidation(initial)
    browserConnection.connect("com.example.browser") { }
    latestConnection!!.onCustomTabsServiceConnected(component, client)
    channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, true)
    launchSettled = true
    channel.onLaunchSettled()
    channel.onNavigationFinished()
    return initial
  }

  fun disconnectService() {
    latestConnection!!.onServiceDisconnected(component)
  }

  fun completeReconnect(
    session: FakePostMessageSession,
    duplicateCallback: Boolean = false
  ) {
    scheduler.advanceBy(ServiceReconnectPolicy.delayForAttempt(1)!!)
    currentSession = session
    val connection = latestConnection!!
    connection.onCustomTabsServiceConnected(component, client)
    if (duplicateCallback) {
      connection.onCustomTabsServiceConnected(component, client)
    }
  }
}

class TwaServiceReconnectCoordinatorTest {

  @Test
  fun `service disconnect reconnects with backoff and restores the channel`() {
    val h = RecoveryHarness()
    val initial = h.startReadyLaunch()
    assertEquals(0, h.channel.postMessage("before-disconnect"))

    h.disconnectService()
    assertFalse(h.channel.isReady())
    assertFalse(h.browserConnection.isServiceConnected)
    assertNull(h.browserConnection.session)
    assertEquals(1, h.scheduler.pendingCount)
    assertEquals(ServiceReconnectPolicy.INITIAL_BACKOFF_MS, h.scheduler.nextDelayMs)
    assertTrue(h.callback.events.contains("serviceDisconnected"))

    val replacement = FakePostMessageSession("replacement")
    val bindsBefore = h.bindCount
    h.completeReconnect(replacement)

    assertEquals(bindsBefore + 1, h.bindCount)
    assertEquals(1, replacement.validatedOrigins.size)
    assertTrue(h.channel.isRecoveryInProgress())
    assertEquals(1, h.scheduler.pendingCount) // validation deadline
    assertTrue(h.browserConnection.isServiceConnected)

    h.channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, true)
    assertEquals(1, replacement.requestCount)
    assertEquals(1, h.scheduler.pendingCount) // channel deadline
    h.channel.onMessageChannelReady()

    assertTrue(h.channel.isReady())
    assertEquals(0, h.scheduler.pendingCount)
    assertEquals(1, h.callback.events.count { it == "channelReady" && true } - 1)
    assertEquals(2, h.callback.events.count { it == "channelReady" })
    assertEquals(1, initial.requestCount)
    assertEquals(0, h.channel.postMessage("after-reconnect"))
    assertEquals(listOf("after-reconnect"), replacement.sentMessages)
  }

  @Test
  fun `delivery failure reuses the live session without a foreground callback`() {
    val h = RecoveryHarness()
    val initial = h.startReadyLaunch(autoReconnect = true)
    h.channel.onNavigationStarted()
    h.channel.onNavigationFinished()
    assertEquals(2, initial.requestCount)
    assertFalse(h.channel.isReady())

    h.scheduler.advanceBy(
      PostMessageInitializationTimeouts.CHANNEL_READY_FALLBACK_MS
    )
    assertTrue(h.channel.isReady())
    assertEquals(2, h.callback.events.count { it == "channelReady" })

    val replacement = FakePostMessageSession("replacement")
    h.currentSession = replacement
    val sessionsBefore = h.createSessionCount
    h.channel.onPostMessageFailure("delivery failed")

    assertTrue(h.channel.isRecoveryInProgress())
    assertEquals(sessionsBefore, h.createSessionCount)
    assertEquals(1, replacement.validatedOrigins.size)
    assertEquals(listOf("channelClosed"), h.callback.events.takeLast(1))

    h.channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, true)
    assertEquals(1, replacement.requestCount)
    h.channel.onMessageChannelReady()
    assertTrue(h.channel.isReady())
    assertEquals(3, h.callback.events.count { it == "channelReady" })
    assertEquals(2, h.callback.events.count { it == "channelClosed" })
    assertEquals(0, h.scheduler.pendingCount)
  }

  @Test
  fun `stale port receive reuses the live session on the connected service`() {
    val h = RecoveryHarness()
    val initial = h.startReadyLaunch()
    val replacement = FakePostMessageSession("replacement")
    h.currentSession = replacement
    val sessionsBefore = h.createSessionCount

    h.channel.onPostMessage("from-stale-port")

    assertEquals(1, h.callback.events.count { it == "channelClosed" })
    assertEquals(sessionsBefore, h.createSessionCount)
    assertTrue(h.channel.isRecoveryInProgress())
    assertEquals(1, replacement.validatedOrigins.size)
    assertEquals(1, initial.requestCount)
    assertTrue(h.callback.messages.isEmpty())

    h.channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, true)
    h.channel.onMessageChannelReady()
    assertTrue(h.channel.isReady())
    assertEquals(0, h.scheduler.pendingCount)
  }

  @Test
  fun `foreground health audit restores a missing session while connected`() {
    val h = RecoveryHarness()
    h.startReadyLaunch()
    val replacement = FakePostMessageSession("replacement")
    h.currentSession = replacement
    h.browserConnection.clearSession()
    assertNull(h.browserConnection.session)
    val sessionsBefore = h.createSessionCount

    h.coordinator.onForeground()

    assertEquals(sessionsBefore + 1, h.createSessionCount)
    assertTrue(h.channel.isRecoveryInProgress())
    assertEquals(1, replacement.validatedOrigins.size)
    assertTrue(h.callback.events.contains("channelClosed"))
    assertEquals(0, h.channel.postMessage("not-ready-yet").let { if (it == null) 0 else it })

    h.channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, true)
    h.channel.onMessageChannelReady()
    assertTrue(h.channel.isReady())
    assertEquals(0, h.channel.postMessage("restored"))
    assertEquals(listOf("restored"), replacement.sentMessages)
  }

  @Test
  fun `foreground audit restarts recovery when the session disappears mid-recovery`() {
    val h = RecoveryHarness()
    h.startReadyLaunch()
    val firstReplacement = FakePostMessageSession("first-replacement")
    h.currentSession = firstReplacement

    h.channel.onPostMessage("from-stale-port")
    val sessionsAfterStart = h.createSessionCount
    assertTrue(h.channel.isRecoveryInProgress())
    assertEquals(1, h.callback.events.count { it == "channelClosed" })

    h.browserConnection.clearSession()
    val secondReplacement = FakePostMessageSession("second-replacement")
    h.currentSession = secondReplacement
    h.coordinator.onForeground()

    assertEquals(sessionsAfterStart + 1, h.createSessionCount)
    assertTrue(h.channel.isRecoveryInProgress())
    assertEquals(1, secondReplacement.validatedOrigins.size)
    assertEquals(1, h.callback.events.count { it == "channelClosed" })

    h.channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, true)
    assertEquals(1, secondReplacement.requestCount)
    h.channel.onMessageChannelReady()

    assertTrue(h.channel.isReady())
    assertEquals(0, h.scheduler.pendingCount)
  }

  @Test
  fun `duplicate reconnect callbacks do not create a second session or channel`() {
    val h = RecoveryHarness()
    h.startReadyLaunch()
    h.disconnectService()
    val replacement = FakePostMessageSession("replacement")
    val sessionsBefore = h.createSessionCount

    h.completeReconnect(replacement, duplicateCallback = true)

    assertEquals(sessionsBefore + 1, h.createSessionCount)
    assertEquals(1, replacement.validatedOrigins.size)
    h.channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, true)
    assertEquals(1, replacement.requestCount)
    h.channel.onMessageChannelReady()
    h.channel.onMessageChannelReady()
    assertTrue(h.channel.isReady())
    assertEquals(2, h.callback.events.count { it == "channelReady" })
    assertEquals(0, h.scheduler.pendingCount)
  }

  @Test
  fun `failed session creation reports an error and cleans up pending work`() {
    val h = RecoveryHarness()
    h.startReadyLaunch()
    h.disconnectService()
    h.createSessionSucceeds = false
    val replacement = FakePostMessageSession("unused")
    val sessionsBefore = h.createSessionCount

    h.completeReconnect(replacement)

    assertEquals(sessionsBefore + 1, h.createSessionCount)
    assertNull(h.browserConnection.session)
    assertFalse(h.channel.isReady())
    assertFalse(h.channel.isRecoveryInProgress())
    assertEquals(0, h.scheduler.pendingCount)
    assertEquals(
      "ERR_TWA_POSTMESSAGE_UNAVAILABLE",
      h.callback.errors.last().first
    )
    assertEquals(0, replacement.validatedOrigins.size)
  }

  @Test
  fun `exhausted reconnect budget reports one channel error and stops binding`() {
    val h = RecoveryHarness()
    h.startReadyLaunch()
    val bindsBefore = h.bindCount
    h.bindAccepted = false

    h.disconnectService()
    assertEquals(1, h.scheduler.pendingCount)

    val delays = listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L)
    delays.forEach { delay ->
      assertEquals(delay, h.scheduler.nextDelayMs)
      h.scheduler.advanceBy(delay)
    }

    assertEquals(bindsBefore + ServiceReconnectPolicy.MAX_ATTEMPTS, h.bindCount)
    assertEquals(0, h.scheduler.pendingCount)
    assertEquals(1, h.hostEvents.count { it == "disconnected" })
    assertEquals(1, h.hostEvents.count { it == "reconnectExhausted" })
    assertFalse(h.browserConnection.isReconnectInProgress)
    assertEquals(
      "ERR_TWA_POSTMESSAGE_UNAVAILABLE",
      h.callback.errors.last().first
    )
    assertTrue(h.callback.errors.single().second.contains("5 attempts"))
    assertFalse(h.channel.isReady())
    assertEquals(PostMessageChannelStatus.CHANNEL_FAILED, h.channel.status())

    h.scheduler.advanceBy(60_000)
    assertEquals(bindsBefore + ServiceReconnectPolicy.MAX_ATTEMPTS, h.bindCount)
  }

  @Test
  fun `destruction during reconnect cancels pending callbacks and scheduled work`() {
    val h = RecoveryHarness()
    h.startReadyLaunch()
    h.disconnectService()
    assertEquals(1, h.scheduler.pendingCount)
    val eventsBeforeDestroy = h.callback.events.toList()
    val bindsBefore = h.bindCount

    h.channel.destroy()
    h.destroyed = true
    h.launchSettled = true
    h.browserConnection.unbind()

    assertEquals(0, h.scheduler.pendingCount)
    assertEquals(eventsBeforeDestroy, h.callback.events)
    h.scheduler.advanceBy(60_000)
    assertEquals(bindsBefore, h.bindCount)
    assertEquals(eventsBeforeDestroy, h.callback.events)
    assertFalse(h.channel.isEnabled())
    assertFalse(h.channel.isReady())
  }
}
