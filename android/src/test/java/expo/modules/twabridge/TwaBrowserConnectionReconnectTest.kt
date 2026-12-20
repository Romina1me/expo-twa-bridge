package expo.modules.twabridge

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsServiceConnection
import androidx.browser.customtabs.CustomTabsSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TwaBrowserConnectionReconnectTest {

  private class RecordingHost(var settled: Boolean = true) : TwaBrowserConnection.Host {
    override var isLaunchSettled: Boolean = settled
    override var isDestroyed: Boolean = false

    val events = mutableListOf<String>()
    var exhaustedMessages = mutableListOf<String>()

    override fun onServiceConnectedAfterLaunch(client: CustomTabsClient) {
      events.add("connectedAfterLaunch")
    }

    override fun onServiceDisconnectedBeforeLaunch() {
      events.add("disconnectedBeforeLaunch")
    }

    override fun onServiceDisconnectedAfterLaunch() {
      events.add("disconnectedAfterLaunch")
    }

    override fun onServiceReconnectExhausted(message: String, cause: Throwable?) {
      events.add("reconnectExhausted")
      exhaustedMessages.add(message)
    }

    override fun onConnectFailure(message: String, cause: Throwable?) {
      events.add("connectFailure")
    }

    override fun onBindRejected() {
      events.add("bindRejected")
    }

    override fun onSessionUnavailable() {
      events.add("sessionUnavailable")
    }

    override fun onRelationshipValidation(relation: Int, origin: String, result: Boolean) = Unit
    override fun onNavigationEvent(signal: NavigationSignal) = Unit
    override fun onMessageChannelReady() = Unit
    override fun onPostMessage(data: String) = Unit
  }

  @Test
  fun `post-launch service disconnect schedules bounded automatic reconnects`() {
    val scheduler = FakeTwaScheduler()
    val host = RecordingHost(settled = true)
    val context = ContextWrapper(null)
    var bindCalls = 0
    var unbindCalls = 0
    var lastConnection: CustomTabsServiceConnection? = null
    var acceptBind = true
    val connection = TwaBrowserConnection(
      appContext = context,
      timelineProvider = { LaunchTimeline() },
      host = host,
      binder = { _, _, serviceConnection ->
        bindCalls += 1
        lastConnection = serviceConnection
        acceptBind
      },
      unbinder = { _, _ -> unbindCalls += 1 },
      sessionFactory = { _, _ -> null },
      scheduler = scheduler
    )

    // Initial post-launch connect accepted; then Android reports a disconnect.
    connection.connect("com.example.browser") { }
    assertEquals(1, bindCalls)
    assertTrue(connection.isBound)
    val component = ComponentName("com.example.browser", "BrowserService")
    lastConnection!!.onServiceDisconnected(component)

    assertFalse(connection.isServiceConnected)
    assertEquals(1, unbindCalls)
    assertEquals(listOf("disconnectedAfterLaunch"), host.events)
    assertEquals(1, scheduler.pendingCount)
    assertEquals(500L, scheduler.nextDelayMs)

    // First automatic attempt is accepted.
    scheduler.advanceBy(500)
    assertEquals(2, bindCalls)
    assertTrue(connection.isBound)
    assertEquals(1, scheduler.pendingCount) // connect callback deadline
    assertEquals(ServiceReconnectPolicy.CONNECT_TIMEOUT_MS, scheduler.nextDelayMs)

    // The reconnect callback never arrives: it times out and schedules backoff.
    scheduler.advanceBy(ServiceReconnectPolicy.CONNECT_TIMEOUT_MS)
    assertEquals(1, scheduler.pendingCount)
    assertEquals(1_000L, scheduler.nextDelayMs)
    assertFalse(connection.isBound)

    // Further failures follow the bounded backoff schedule and stop.
    acceptBind = false
    scheduler.advanceBy(1_000) // attempt 2
    assertEquals(3, bindCalls)
    scheduler.advanceBy(2_000) // attempt 3
    scheduler.advanceBy(4_000) // attempt 4
    scheduler.advanceBy(8_000) // attempt 5
    assertEquals(6, bindCalls)
    assertEquals(1, host.events.count { it == "disconnectedAfterLaunch" })
    assertEquals(1, host.events.count { it == "reconnectExhausted" })
    assertEquals(0, scheduler.pendingCount)
    assertFalse(connection.isReconnectInProgress)

    connection.unbind()
    assertEquals(0, scheduler.pendingCount)
    // Only the disconnected initial binding and the accepted reconnect attempt
    // were handed to Android's unbindService; rejected binds never became active.
    assertEquals(2, unbindCalls)
  }

  @Test
  fun `binding death during reconnect continues the bounded backoff cycle`() {
    val scheduler = FakeTwaScheduler()
    val host = RecordingHost(settled = true)
    val context = ContextWrapper(null)
    var bindCalls = 0
    var lastConnection: CustomTabsServiceConnection? = null
    val connection = TwaBrowserConnection(
      appContext = context,
      timelineProvider = { LaunchTimeline() },
      host = host,
      scheduler = scheduler,
      binder = { _, _, serviceConnection ->
        bindCalls += 1
        lastConnection = serviceConnection
        true
      },
      unbinder = { _, _ -> },
      sessionFactory = { _, _ -> null }
    )

    connection.connect("com.example.browser") { }
    val component = ComponentName("com.example.browser", "BrowserService")
    lastConnection!!.onServiceDisconnected(component)
    scheduler.advanceBy(500)
    assertEquals(2, bindCalls)
    assertEquals(1, scheduler.pendingCount) // connect timeout

    lastConnection!!.onBindingDied(component)

    assertEquals(2, bindCalls)
    assertTrue(connection.isReconnectInProgress)
    assertEquals(1, scheduler.pendingCount)
    assertEquals(1_000L, scheduler.nextDelayMs)
    scheduler.advanceBy(1_000)
    assertEquals(3, bindCalls)
    assertEquals(ServiceReconnectPolicy.CONNECT_TIMEOUT_MS, scheduler.nextDelayMs)

    connection.unbind()
    assertEquals(0, scheduler.pendingCount)
  }

  @Test
  fun `post-launch binding death rebinds once with a connect timeout`() {
    val scheduler = FakeTwaScheduler()
    val host = RecordingHost(settled = true)
    val context = ContextWrapper(null)
    var bindCalls = 0
    var lastConnection: CustomTabsServiceConnection? = null
    val connection = TwaBrowserConnection(
      appContext = context,
      timelineProvider = { LaunchTimeline() },
      host = host,
      scheduler = scheduler,
      binder = { _, _, serviceConnection ->
        bindCalls += 1
        lastConnection = serviceConnection
        true
      },
      unbinder = { _, _ -> },
      sessionFactory = { _, _ -> null }
    )

    connection.connect("com.example.browser") { }
    val component = ComponentName("com.example.browser", "BrowserService")
    lastConnection!!.onBindingDied(component)

    assertEquals(2, bindCalls)
    assertEquals(listOf("disconnectedAfterLaunch"), host.events)
    assertEquals(1, scheduler.pendingCount)
    assertEquals(ServiceReconnectPolicy.CONNECT_TIMEOUT_MS, scheduler.nextDelayMs)
    assertFalse(connection.isReconnectInProgress)

    scheduler.advanceBy(ServiceReconnectPolicy.CONNECT_TIMEOUT_MS)

    assertEquals(2, bindCalls)
    assertTrue(connection.isReconnectInProgress)
    assertEquals(1, scheduler.pendingCount)
    assertEquals(ServiceReconnectPolicy.INITIAL_BACKOFF_MS, scheduler.nextDelayMs)

    connection.unbind()
    assertEquals(0, scheduler.pendingCount)
  }

  @Test
  fun `pre-launch disconnect keeps the existing failure path unchanged`() {
    val scheduler = FakeTwaScheduler()
    val host = RecordingHost(settled = false)
    val context = ContextWrapper(null)
    var lastConnection: CustomTabsServiceConnection? = null
    var unbindCalls = 0
    var bindCalls = 0
    val connection = TwaBrowserConnection(
      appContext = context,
      timelineProvider = { LaunchTimeline() },
      host = host,
      binder = { _, _, serviceConnection ->
        bindCalls += 1
        lastConnection = serviceConnection
        true
      },
      unbinder = { _, _ -> unbindCalls += 1 },
      sessionFactory = { _, _ -> null },
      scheduler = scheduler
    )

    connection.connect("com.example.browser") { }
    val component = ComponentName("com.example.browser", "BrowserService")
    lastConnection!!.onServiceDisconnected(component)

    assertEquals(listOf("disconnectedBeforeLaunch"), host.events)
    assertEquals(0, scheduler.pendingCount)
    assertEquals(1, unbindCalls)
    assertEquals(1, bindCalls)
  }

  @Test
  fun `rejected rebind is single-flight and cleanup cancels scheduled work`() {
    val scheduler = FakeTwaScheduler()
    val host = RecordingHost(settled = true)
    val context = ContextWrapper(null)
    var bindCalls = 0
    var unbindCalls = 0
    var acceptBind = true
    val connection = TwaBrowserConnection(
      appContext = context,
      timelineProvider = { LaunchTimeline() },
      host = host,
      binder = { _, _, _ ->
        bindCalls += 1
        acceptBind
      },
      unbinder = { _, _ -> unbindCalls += 1 },
      sessionFactory = { _, _ -> null },
      scheduler = scheduler
    )

    // Establish the provider package through the normal initial connection,
    // then release that binding and make subsequent binds fail.
    connection.connect("com.example.browser") { }
    assertEquals(1, bindCalls)
    connection.unbind()
    host.events.clear()
    bindCalls = 0
    acceptBind = false

    connection.forceServiceReconnect()
    connection.forceServiceReconnect()
    connection.rebind()
    assertEquals(1, scheduler.pendingCount)
    assertEquals(0, bindCalls)
    assertTrue(host.events.isEmpty())

    scheduler.advanceBy(500)
    assertEquals(1, bindCalls)
    assertFalse(connection.isBound)
    assertEquals(1, scheduler.pendingCount) // next attempt scheduled after rejection
    assertEquals(1_000L, scheduler.nextDelayMs)
    assertEquals(listOf("disconnectedAfterLaunch"), host.events)

    connection.unbind()
    assertEquals(0, scheduler.pendingCount)
    scheduler.advanceBy(60_000)
    assertEquals(1, bindCalls)
    assertTrue(unbindCalls >= 1)
  }
}
