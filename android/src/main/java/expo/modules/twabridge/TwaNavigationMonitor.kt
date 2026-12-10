package expo.modules.twabridge

import android.os.Handler
import android.util.Log

/**
 * Tracks browser navigation events for one launch.
 *
 * Besides forwarding the events, it reports that no navigation arrived at all.
 * A TWA whose page never starts loading produces no navigation callback, which
 * is otherwise indistinguishable from a healthy launch. This diagnostic reports
 * that absence; it never fails or replaces the launch, because Android cannot
 * tell a slow page from a page that will never paint.
 */
internal class TwaNavigationMonitor(
  private val handler: Handler,
  private val host: Host
) {
  internal interface Host {
    val isLaunchSettled: Boolean
    val callback: StrictTwaLauncher.Callback?
    val timeline: LaunchTimeline
    fun onNavigationFinished()
  }

  private var sawNavigationEvent = false

  private val timeoutRunnable = Runnable {
    if (sawNavigationEvent || !host.isLaunchSettled) {
      return@Runnable
    }
    Log.w(
      TAG,
      "No navigation event arrived within " +
        "${FIRST_NAVIGATION_TIMEOUT_MS / 1000} seconds of the launch. " +
        "The page may not have started loading. Timeline: ${host.timeline.summary()}"
    )
    host.callback?.onNavigationEvent(NavigationSignal.FIRST_NAVIGATION_TIMEOUT)
  }

  fun reset() {
    sawNavigationEvent = false
  }

  fun armAfterDispatch() {
    handler.postDelayed(timeoutRunnable, FIRST_NAVIGATION_TIMEOUT_MS)
  }

  fun cancelTimeout() {
    handler.removeCallbacks(timeoutRunnable)
  }

  fun handle(signal: NavigationSignal) {
    if (!sawNavigationEvent) {
      sawNavigationEvent = true
      handler.removeCallbacks(timeoutRunnable)
    }

    host.timeline.mark(signal.value)
    Log.i(TAG, "Navigation event: ${signal.value} (${host.timeline.summary()})")
    host.callback?.onNavigationEvent(signal)

    if (signal == NavigationSignal.FINISHED) {
      host.onNavigationFinished()
    }
  }

  private companion object {
    // Diagnostic only: report that the browser never reported a navigation.
    const val FIRST_NAVIGATION_TIMEOUT_MS = 12_000L
  }
}
