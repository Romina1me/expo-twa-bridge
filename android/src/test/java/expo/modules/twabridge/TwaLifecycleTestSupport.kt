package expo.modules.twabridge

import androidx.browser.customtabs.CustomTabsService

/** Deterministic scheduler/clock for JVM unit tests. */
internal class FakeTwaScheduler(startMs: Long = 0L) : TwaScheduler {
  private data class Entry(
    val id: Long,
    val dueAt: Long,
    val action: () -> Unit,
    var cancelled: Boolean = false
  )

  var now: Long = startMs
    private set

  private var nextId = 0L
  private val entries = mutableListOf<Entry>()

  override fun postDelayed(delayMs: Long, action: () -> Unit): TwaScheduledTask {
    val entry = Entry(++nextId, now + delayMs, action)
    entries.add(entry)
    return TwaScheduledTask { entry.cancelled = true }
  }

  val pendingCount: Int
    get() = entries.count { !it.cancelled }

  val nextDelayMs: Long?
    get() = entries
      .filter { !it.cancelled }
      .minByOrNull { it.dueAt }
      ?.let { it.dueAt - now }

  fun advanceBy(ms: Long) {
    val target = now + ms
    while (true) {
      val next = entries
        .filter { !it.cancelled && it.dueAt <= target }
        .minByOrNull { it.dueAt } ?: break
      entries.remove(next)
      now = next.dueAt
      next.action()
    }
    now = target
  }
}

internal class RecordingCallback : StrictTwaLauncher.Callback {
  val events = mutableListOf<String>()
  val messages = mutableListOf<String>()
  val errors = mutableListOf<Pair<String, String>>()

  override fun onLaunched() {
    events.add("launched")
  }

  override fun onError(
    code: String,
    message: String,
    cause: Throwable?,
    fallbackEligible: Boolean
  ) {
    events.add("error:$code")
  }

  override fun onNavigationEvent(signal: NavigationSignal) {
    events.add("navigation:${signal.value}")
  }

  override fun onServiceDisconnected() {
    events.add("serviceDisconnected")
  }

  override fun onChannelReady() {
    events.add("channelReady")
  }

  override fun onChannelError(code: String, message: String) {
    events.add("channelError:$code")
    errors.add(code to message)
  }

  override fun onChannelClosed() {
    events.add("channelClosed")
  }

  override fun onMessage(data: String) {
    events.add("message:$data")
    messages.add(data)
  }
}

internal class FakePostMessageSession(
  val label: String = "session"
) : TwaPostMessageSession {
  override val identity: Any = Any()

  var validationAccepted = true
  var validationRejectionsRemaining = 0
  var throwOnValidation = false
  var channelAccepted = true
  var sendResult = CustomTabsService.RESULT_SUCCESS
  var throwOnSend = false

  val validatedOrigins = mutableListOf<String>()
  var requestCount = 0
  val requestOrigins = mutableListOf<Pair<String, String>>()
  val sentMessages = mutableListOf<String>()

  override fun validateRelationship(relation: Int, origin: String): Boolean {
    validatedOrigins.add(origin)
    if (throwOnValidation) {
      throw IllegalStateException("validation request failed")
    }
    if (validationRejectionsRemaining > 0) {
      validationRejectionsRemaining -= 1
      return false
    }
    return validationAccepted
  }

  override fun requestPostMessageChannel(
    sourceOrigin: String,
    targetOrigin: String
  ): Boolean {
    requestCount += 1
    requestOrigins.add(sourceOrigin to targetOrigin)
    return channelAccepted
  }

  override fun postMessage(message: String): Int {
    if (throwOnSend) {
      throw IllegalStateException("stale port")
    }
    sentMessages.add(message)
    return sendResult
  }
}

internal class PostMessageFixture {
  val scheduler = FakeTwaScheduler()
  val callback = RecordingCallback()
  val recoveryReasons = mutableListOf<String>()

  var session: FakePostMessageSession? = null
  var launchSettled = false
  var destroyed = false
  var deviceInteractive = true

  val channel = TwaPostMessageChannel(
    scheduler = scheduler,
    sessionProvider = { session },
    callbackProvider = { callback },
    launchSettledProvider = { launchSettled },
    destroyedProvider = { destroyed },
    clock = { scheduler.now },
    isDeviceInteractive = { deviceInteractive },
    onRecoveryRequired = { recoveryReasons.add(it) }
  )

  fun prepareLaunch(
    newSession: FakePostMessageSession = FakePostMessageSession(),
    autoReconnect: Boolean = false
  ): FakePostMessageSession {
    session = newSession
    channel.reset(SOURCE_ORIGIN, TARGET_ORIGIN, autoReconnect)
    channel.submitValidation(newSession)
    return newSession
  }

  fun settleLaunch(validate: Boolean = true) {
    if (validate) {
      channel.onValidationResult(SOURCE_ORIGIN, true)
    }
    launchSettled = true
    channel.onLaunchSettled()
  }

  fun openInitialChannel(
    autoReconnect: Boolean = false,
    activeSession: FakePostMessageSession = FakePostMessageSession()
  ): FakePostMessageSession {
    prepareLaunch(activeSession, autoReconnect)
    settleLaunch(validate = true)
    channel.onNavigationFinished()
    channel.onMessageChannelReady()
    return activeSession
  }

  companion object {
    const val SOURCE_ORIGIN = "https://app.example"
    const val TARGET_ORIGIN = "https://web.example"
  }
}

internal fun PostMessageFixture.beginRecoveryWith(
  newSession: FakePostMessageSession = FakePostMessageSession()
): FakePostMessageSession {
  session = newSession
  channel.beginRecovery()
  channel.submitValidation(newSession)
  channel.onValidationResult(PostMessageFixture.SOURCE_ORIGIN, true)
  channel.onMessageChannelReady()
  return newSession
}
