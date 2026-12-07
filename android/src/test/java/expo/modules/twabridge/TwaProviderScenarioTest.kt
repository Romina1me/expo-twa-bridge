package expo.modules.twabridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Covers the decision logic for the environments that produce the reported
 * "sometimes white, sometimes nothing" behaviour: several browsers installed, no
 * single default browser, a provider that only supports Custom Tabs, and a
 * provider that is not installed at all.
 */
class TwaProviderScenarioTest {

  private fun capabilities(
    packageName: String? = "com.android.chrome",
    installed: Boolean = true,
    supportsCustomTabs: Boolean = true,
    supportsTwa: Boolean = true,
    isExplicit: Boolean = false
  ) = ProviderCapabilities(packageName, installed, supportsCustomTabs, supportsTwa, isExplicit)

  /**
   * A browser selected from the unordered multi-browser tail has not proven it
   * hosts a TWA. AndroidX only advertises that through the service category, so
   * the resolver reports Custom Tabs support only, and the launch must not
   * pretend to be a TWA.
   */
  @Test
  fun `a provider without the twa category never takes the twa path`() {
    val decision = decideLaunchStrategy(
      capabilities(supportsTwa = false),
      FallbackPolicy.CUSTOM_TABS
    )

    assertEquals(LaunchStrategy.CUSTOM_TABS, decision.strategy)
  }

  @Test
  fun `a provider without the twa category rejects when fallbacks are disabled`() {
    val decision = decideLaunchStrategy(
      capabilities(supportsTwa = false),
      FallbackPolicy.NONE
    )

    assertEquals(LaunchStrategy.ERROR, decision.strategy)
    assertEquals("ERR_TWA_NO_BROWSER", decision.errorCode)
  }

  @Test
  fun `an explicit twa browser is used as a twa`() {
    val decision = decideLaunchStrategy(
      capabilities(isExplicit = true),
      FallbackPolicy.CUSTOM_TABS
    )

    assertEquals(LaunchStrategy.TWA, decision.strategy)
  }

  /**
   * A browser that answers the VIEW intent but exposes no Custom Tabs service
   * cannot host either surface. This is the "nothing opens at all" case.
   */
  @Test
  fun `a browser without a custom tabs service cannot host anything`() {
    val decision = decideLaunchStrategy(
      capabilities(supportsCustomTabs = false, supportsTwa = false),
      FallbackPolicy.CUSTOM_TABS
    )

    assertEquals(LaunchStrategy.ERROR, decision.strategy)
    assertEquals("ERR_TWA_CUSTOM_TABS_UNAVAILABLE", decision.errorCode)
  }

  @Test
  fun `a missing explicit provider falls back to the webview when configured`() {
    val decision = decideLaunchStrategy(
      capabilities(installed = false, supportsCustomTabs = false, supportsTwa = false, isExplicit = true),
      FallbackPolicy.WEBVIEW
    )

    assertEquals(LaunchStrategy.WEBVIEW, decision.strategy)
    assertNull(decision.errorCode)
  }

  @Test
  fun `no installed browser falls back to the webview when configured`() {
    val decision = decideLaunchStrategy(
      capabilities(packageName = null, installed = false, supportsCustomTabs = false, supportsTwa = false),
      FallbackPolicy.WEBVIEW
    )

    assertEquals(LaunchStrategy.WEBVIEW, decision.strategy)
  }

  /**
   * Session and bind failures happen after the surface was chosen, so they use
   * the fallback resolver rather than the launch strategy.
   */
  @Test
  fun `session and bind failures reach the configured fallback`() {
    assertEquals(
      LaunchStrategy.WEBVIEW,
      resolveFallbackStrategy(FallbackPolicy.WEBVIEW, fallbackEligible = true)
    )
    assertEquals(
      LaunchStrategy.CUSTOM_TABS,
      resolveFallbackStrategy(FallbackPolicy.CUSTOM_TABS, fallbackEligible = true)
    )
  }

  /**
   * A dead Activity is a configuration failure. Treating it as fallback-eligible
   * would launch a second Activity from a dead one, which fails the same way.
   */
  @Test
  fun `a dead activity never falls back`() {
    assertNull(resolveFallbackStrategy(FallbackPolicy.CUSTOM_TABS, fallbackEligible = false))
    assertNull(resolveFallbackStrategy(FallbackPolicy.WEBVIEW, fallbackEligible = false))
  }
}
