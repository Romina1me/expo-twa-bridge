package expo.modules.twabridge

import android.net.Uri
import android.os.Bundle
import androidx.browser.customtabs.CustomTabsSession

/**
 * Browser operations needed by the PostMessage channel. The production adapter
 * wraps [CustomTabsSession]; tests can use a deterministic in-memory session.
 */
internal interface TwaPostMessageSession {
  /** Stable identity of the underlying browser session. */
  val identity: Any

  fun validateRelationship(relation: Int, origin: String): Boolean
  fun requestPostMessageChannel(sourceOrigin: String, targetOrigin: String): Boolean
  fun postMessage(message: String): Int
}

private class CustomTabsPostMessageSession(
  private val session: CustomTabsSession
) : TwaPostMessageSession {
  override val identity: Any
    get() = session

  override fun validateRelationship(relation: Int, origin: String): Boolean =
    session.validateRelationship(relation, Uri.parse(origin), null)

  override fun requestPostMessageChannel(sourceOrigin: String, targetOrigin: String): Boolean =
    session.requestPostMessageChannel(
      Uri.parse(sourceOrigin),
      Uri.parse(targetOrigin),
      Bundle()
    )

  override fun postMessage(message: String): Int = session.postMessage(message, null)
}

internal fun CustomTabsSession.asPostMessageSession(): TwaPostMessageSession =
  CustomTabsPostMessageSession(this)
