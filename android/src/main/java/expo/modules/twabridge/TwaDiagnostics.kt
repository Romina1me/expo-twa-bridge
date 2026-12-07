package expo.modules.twabridge

import android.os.SystemClock
import androidx.browser.customtabs.CustomTabsCallback

/**
 * A browser-emitted navigation event, normalized for logging and for the
 * `onNavigationEvent` event exposed to TypeScript.
 *
 * These signals describe the browser's loading state only. [FINISHED] means the
 * browser finished the navigation, **not** that the page painted anything:
 * Android has no API that reports whether the web content actually rendered.
 */
internal enum class NavigationSignal(val value: String) {
  STARTED("started"),
  FINISHED("finished"),
  FAILED("failed"),
  ABORTED("aborted"),
  TAB_SHOWN("tab-shown"),
  TAB_HIDDEN("tab-hidden"),

  /**
   * Emitted by this module, never by the browser: the Trusted Web Activity was
   * started but no navigation callback arrived in time. This is the closest
   * native signal to "the page never started loading". It is reported, never
   * acted upon.
   */
  FIRST_NAVIGATION_TIMEOUT("first-navigation-timeout");

  companion object {
    /** Maps a [CustomTabsCallback] navigation event, or null for unknown values. */
    fun fromNavigationEvent(navigationEvent: Int): NavigationSignal? = when (navigationEvent) {
      CustomTabsCallback.NAVIGATION_STARTED -> STARTED
      CustomTabsCallback.NAVIGATION_FINISHED -> FINISHED
      CustomTabsCallback.NAVIGATION_FAILED -> FAILED
      CustomTabsCallback.NAVIGATION_ABORTED -> ABORTED
      CustomTabsCallback.TAB_SHOWN -> TAB_SHOWN
      CustomTabsCallback.TAB_HIDDEN -> TAB_HIDDEN
      else -> null
    }
  }
}

/**
 * Records the stages of a single launch attempt on a monotonic clock and
 * renders them as one diagnostic line.
 *
 * The stages are the ones the platform can actually observe. Design, warmup,
 * connection, session creation and dispatch are app-side facts; everything from
 * [NavigationSignal.STARTED] onwards is reported by the browser and says
 * nothing about rendering.
 */
internal class LaunchTimeline(
  private val clock: () -> Long = { SystemClock.elapsedRealtime() }
) {
  private val startedAt = clock()
  private val stages = linkedMapOf<String, Long>()

  /** Records [stage] with the time elapsed since this timeline was created. */
  fun mark(stage: String) {
    stages[stage] = clock() - startedAt
  }

  fun has(stage: String): Boolean = stages.containsKey(stage)

  fun elapsedMs(): Long = clock() - startedAt

  fun summary(): String =
    if (stages.isEmpty()) {
      "no stages"
    } else {
      stages.entries.joinToString(", ") { "${it.key}=${it.value}ms" }
    }
}
