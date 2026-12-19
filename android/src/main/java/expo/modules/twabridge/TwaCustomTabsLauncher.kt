package expo.modules.twabridge

import android.net.Uri
import android.util.Log
import androidx.browser.customtabs.CustomTabsSession

/**
 * Owns the Custom Tabs launch path: binding, optional session creation and the
 * sessionless fallback when the browser refuses a session or a binding.
 */
internal class TwaCustomTabsLauncher(
  private val intentDispatcher: TwaIntentDispatcher,
  private val host: Host
) {
  interface Host {
    val providerPackage: String?
    val uri: Uri?
    val isLaunchSettled: Boolean
    val timeline: LaunchTimeline
    val callback: StrictTwaLauncher.Callback?
    val browserConnection: TwaBrowserConnection
    val postMessageChannel: TwaPostMessageChannel

    fun canLaunchFromActivity(): Boolean
    fun onDispatched()
    fun failLaunch(
      code: String,
      message: String,
      cause: Throwable?,
      fallbackEligible: Boolean
    )
  }

  private var openWithoutSession = false

  fun reset() {
    openWithoutSession = false
  }

  fun start(providerPackage: String, uri: Uri) {
    openWithoutSession = true
    host.browserConnection.connect(providerPackage) { session ->
      host.postMessageChannel.submitValidation(session)
      openWithSession(session, uri)
    }
  }

  fun onSessionUnavailable() {
    if (host.isLaunchSettled) return
    if (openWithoutSession) {
      Log.i(TAG, "The browser does not provide a session; opening Custom Tabs without one.")
      openWithoutSession()
    } else {
      host.failLaunch(
        "ERR_TWA_LAUNCH_FAILED",
        "The browser could not create a Custom Tabs session.",
        null,
        fallbackEligible = true
      )
    }
  }

  fun onConnectFailure(message: String, cause: Throwable?) {
    if (host.isLaunchSettled) return
    if (openWithoutSession) {
      Log.w(TAG, "$message Opening Custom Tabs without a browser session.", cause)
      openWithoutSession()
    } else {
      host.failLaunch(
        "ERR_TWA_LAUNCH_FAILED",
        message,
        cause,
        fallbackEligible = true
      )
    }
  }

  fun onBindRejected() {
    if (host.isLaunchSettled) return
    if (openWithoutSession) {
      openWithoutSession()
    } else {
      host.failLaunch(
        "ERR_TWA_NO_BROWSER",
        "Could not connect to the browser's Custom Tabs service.",
        null,
        fallbackEligible = true
      )
    }
  }

  fun onDisconnectedBeforeLaunch() {
    if (openWithoutSession) {
      openWithoutSession()
    } else {
      host.failLaunch(
        "ERR_TWA_NO_BROWSER",
        "The browser disconnected before the launch completed.",
        null,
        fallbackEligible = true
      )
    }
  }

  private fun openWithSession(session: CustomTabsSession, uri: Uri) {
    val providerPackage = host.providerPackage ?: run {
      host.failLaunch(
        "ERR_TWA_FALLBACK_FAILED",
        "The Custom Tabs fallback has no target browser package.",
        null,
        fallbackEligible = false
      )
      return
    }

    if (!host.canLaunchFromActivity()) {
      host.failLaunch(
        "ERR_TWA_NO_ACTIVITY",
        "The Activity that requested the launch is no longer available.",
        null,
        fallbackEligible = false
      )
      return
    }

    try {
      intentDispatcher.launchCustomTabs(session, uri, providerPackage)
      host.timeline.mark("dispatched")
      Log.i(
        TAG,
        "Custom Tab dispatched to $providerPackage: url=$uri, " +
          "timeline=${host.timeline.summary()}"
      )
      host.onDispatched()
    } catch (error: Exception) {
      host.failLaunch(
        "ERR_TWA_FALLBACK_FAILED",
        error.message ?: "The Custom Tabs fallback could not be launched.",
        error,
        fallbackEligible = false
      )
    }
  }

  /**
   * Last-resort Custom Tabs launch that does not need a browser session.
   * PostMessage is unavailable on this path.
   */
  private fun openWithoutSession() {
    if (host.isLaunchSettled) return

    val providerPackage = host.providerPackage
    val targetUri = host.uri
    if (providerPackage == null || targetUri == null) {
      host.failLaunch(
        "ERR_TWA_FALLBACK_FAILED",
        "The Custom Tabs fallback has no target browser package.",
        null,
        fallbackEligible = false
      )
      return
    }

    if (!host.canLaunchFromActivity()) {
      host.failLaunch(
        "ERR_TWA_NO_ACTIVITY",
        "The Activity that requested the launch is no longer available.",
        null,
        fallbackEligible = false
      )
      return
    }

    try {
      intentDispatcher.launchCustomTabsWithoutSession(targetUri, providerPackage)
      host.timeline.mark("dispatched")
      host.browserConnection.unbind()
      Log.i(
        TAG,
        "Custom Tab (no session) dispatched to $providerPackage: url=$targetUri, " +
          "timeline=${host.timeline.summary()}"
      )

      if (host.postMessageChannel.isEnabled()) {
        host.postMessageChannel.emitChannelError(
          "ERR_TWA_POSTMESSAGE_UNAVAILABLE",
          "The browser could not create a Custom Tabs session, so the PostMessage channel " +
            "is unavailable. The URL was still opened in Custom Tabs.",
          null
        )
      }
      host.onDispatched()
    } catch (error: Exception) {
      host.failLaunch(
        "ERR_TWA_FALLBACK_FAILED",
        error.message ?: "The Custom Tabs fallback could not be launched.",
        error,
        fallbackEligible = false
      )
    }
  }

  private companion object {
    const val TAG = "ExpoTwaBridge"
  }
}
