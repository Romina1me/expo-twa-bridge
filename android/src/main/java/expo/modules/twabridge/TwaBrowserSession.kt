package expo.modules.twabridge

import android.net.Uri
import android.os.Bundle
import androidx.browser.customtabs.CustomTabsCallback
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsService
import androidx.browser.customtabs.CustomTabsSession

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
    // Stable id used by android-browser-helper's TwaLauncher so the browser can
    // restore session state across process restarts.
    const val SESSION_ID = 96375

    fun requestSessionCompat(
      client: CustomTabsClient,
      callback: CustomTabsCallback
    ): CustomTabsSession? {
      runCatching { client.newSession(callback, SESSION_ID) }
        .getOrNull()
        ?.let { return it }
      return runCatching { client.newSession(callback) }.getOrNull()
    }
  }
}
