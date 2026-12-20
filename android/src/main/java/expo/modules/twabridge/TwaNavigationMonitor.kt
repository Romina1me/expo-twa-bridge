package expo.modules.twabridge

import android.util.Log

/**
 * Forwards browser navigation events for one launch and notifies the channel
 * when a document starts loading and when the first document finishes loading.
 */
internal class TwaNavigationMonitor(
  private val host: Host
) {
  internal interface Host {
    val callback: StrictTwaLauncher.Callback?
    val timeline: LaunchTimeline
    fun onNavigationStarted()
    fun onNavigationFinished()
  }

  fun handle(signal: NavigationSignal) {
    host.timeline.mark(signal.value)
    Log.i(TAG, "Navigation event: ${signal.value} (${host.timeline.summary()})")
    host.callback?.onNavigationEvent(signal)

    when (signal) {
      NavigationSignal.STARTED -> host.onNavigationStarted()
      NavigationSignal.FINISHED -> host.onNavigationFinished()
      else -> Unit
    }
  }

  private companion object {
    const val TAG = "ExpoTwaBridge"
  }
}
