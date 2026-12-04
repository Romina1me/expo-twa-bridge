package expo.modules.twabridge

import androidx.browser.customtabs.CustomTabsCallback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TwaDiagnosticsTest {

  @Test
  fun `every browser navigation event maps to a signal`() {
    assertEquals(
      NavigationSignal.STARTED,
      NavigationSignal.fromNavigationEvent(CustomTabsCallback.NAVIGATION_STARTED)
    )
    assertEquals(
      NavigationSignal.FINISHED,
      NavigationSignal.fromNavigationEvent(CustomTabsCallback.NAVIGATION_FINISHED)
    )
    assertEquals(
      NavigationSignal.FAILED,
      NavigationSignal.fromNavigationEvent(CustomTabsCallback.NAVIGATION_FAILED)
    )
    assertEquals(
      NavigationSignal.ABORTED,
      NavigationSignal.fromNavigationEvent(CustomTabsCallback.NAVIGATION_ABORTED)
    )
    assertEquals(
      NavigationSignal.TAB_SHOWN,
      NavigationSignal.fromNavigationEvent(CustomTabsCallback.TAB_SHOWN)
    )
    assertEquals(
      NavigationSignal.TAB_HIDDEN,
      NavigationSignal.fromNavigationEvent(CustomTabsCallback.TAB_HIDDEN)
    )
  }

  @Test
  fun `unknown navigation events are ignored`() {
    assertNull(NavigationSignal.fromNavigationEvent(0))
    assertNull(NavigationSignal.fromNavigationEvent(999))
  }

  @Test
  fun `navigation signals keep their documented wire values`() {
    assertEquals("started", NavigationSignal.STARTED.value)
    assertEquals("finished", NavigationSignal.FINISHED.value)
    assertEquals("failed", NavigationSignal.FAILED.value)
    assertEquals("aborted", NavigationSignal.ABORTED.value)
    assertEquals("tab-shown", NavigationSignal.TAB_SHOWN.value)
    assertEquals("tab-hidden", NavigationSignal.TAB_HIDDEN.value)
    assertEquals("first-navigation-timeout", NavigationSignal.FIRST_NAVIGATION_TIMEOUT.value)
  }

  @Test
  fun `timeline records stages in order with elapsed time`() {
    val times = ArrayDeque(listOf(1_000L, 1_100L, 1_250L))
    val timeline = LaunchTimeline { times.removeFirstOrNull() ?: 1_250L }

    timeline.mark("connected")
    timeline.mark("session")
    timeline.mark("dispatch")

    assertTrue(timeline.has("connected"))
    assertTrue(timeline.has("session"))
    assertTrue(timeline.has("dispatch"))
    assertFalse(timeline.has("navigation"))

    assertEquals("connected=100ms, session=250ms, dispatch=250ms", timeline.summary())
  }

  @Test
  fun `an unused timeline reports no stages`() {
    val timeline = LaunchTimeline { 0L }

    assertEquals("no stages", timeline.summary())
    assertFalse(timeline.has("connected"))
  }
}
