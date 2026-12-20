package expo.modules.twabridge

import android.net.Uri
import android.os.Bundle
import androidx.browser.customtabs.CustomTabsCallback
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsService
import androidx.browser.customtabs.CustomTabsSession
import java.util.Random
import java.util.concurrent.atomic.AtomicInteger

/**
 * Owns the current Custom Tabs session and the generation that discards
 * callbacks queued by a previous browser session.
 */
internal class TwaBrowserSession(
  private val sessionFactory: (CustomTabsClient, CustomTabsCallback) -> CustomTabsSession? =
    { client, callback -> requestSessionCompat(client, callback) },
  private val listener: Listener
) {
  interface Listener {
    fun onRelationshipValidation(relation: Int, origin: String, result: Boolean)
    fun onNavigationEvent(signal: NavigationSignal)
    fun onMessageChannelReady()
    fun onPostMessage(data: String)
  }

  var session: CustomTabsSession? = null
    private set

  private var generation = 0

  fun create(client: CustomTabsClient): CustomTabsSession? {
    generation += 1
    session = null
    val sessionGeneration = generation
    val callback = createCallback(sessionGeneration)
    val created = sessionFactory(client, callback)
    if (sessionGeneration != generation) {
      return null
    }
    session = created
    return created
  }

  fun clear() {
    generation += 1
    session = null
  }

  private fun createCallback(sessionGeneration: Int): CustomTabsCallback =
    object : CustomTabsCallback() {
      private fun isCurrent(): Boolean = sessionGeneration == generation

      override fun onRelationshipValidationResult(
        relation: Int,
        requestedOrigin: Uri,
        result: Boolean,
        extras: Bundle?
      ) {
        if (!isCurrent()) return
        val origin = originOf(requestedOrigin) ?: return
        listener.onRelationshipValidation(relation, origin, result)
      }

      override fun onNavigationEvent(navigationEvent: Int, extras: Bundle?) {
        if (!isCurrent()) return
        val signal = NavigationSignal.fromNavigationEvent(navigationEvent) ?: return
        listener.onNavigationEvent(signal)
      }

      override fun onMessageChannelReady(extras: Bundle?) {
        if (!isCurrent()) return
        listener.onMessageChannelReady()
      }

      override fun onPostMessage(message: String, extras: Bundle?) {
        if (!isCurrent()) return
        listener.onPostMessage(message)
      }
    }

  companion object {
    /**
     * Chrome keys a session with a PendingIntent id across app process
     * restarts and, when the id matches an existing session, keeps the old
     * PostMessageServiceConnection. Its callback binder died with the previous
     * process, so onMessageChannelReady is delivered to a dead binder and the
     * newly launched page never receives the ready announcement. Use an
     * id-less session so every launch gets fresh session and PostMessage
     * state. If the browser refuses that, fall back to a unique id per request
     * instead of reusing a fixed one.
     */
    private val nextFallbackSessionId = AtomicInteger(
      Random().nextInt(Int.MAX_VALUE - 2) + 1
    )

    fun requestSessionCompat(
      client: CustomTabsClient,
      callback: CustomTabsCallback
    ): CustomTabsSession? = createSessionCompat(
      newSessionWithoutId = { client.newSession(callback) },
      newSessionWithId = { sessionId -> client.newSession(callback, sessionId) }
    )

    internal fun <T : Any> createSessionCompat(
      newSessionWithoutId: () -> T?,
      newSessionWithId: (Int) -> T?,
      nextSessionId: () -> Int = { nextFallbackSessionId.getAndIncrement() }
    ): T? {
      val primary = runCatching { newSessionWithoutId() }.getOrNull()
      if (primary != null) return primary

      val sessionId = nextSessionId()
      if (sessionId <= 0) return null

      return runCatching { newSessionWithId(sessionId) }.getOrNull()
    }
  }
}
