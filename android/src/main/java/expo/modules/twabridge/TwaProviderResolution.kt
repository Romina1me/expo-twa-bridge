package expo.modules.twabridge

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.google.androidbrowserhelper.trusted.ChromeLegacyUtils
import com.google.androidbrowserhelper.trusted.TwaProviderPicker

internal const val CUSTOM_TABS_SERVICE_ACTION =
  "android.support.customtabs.action.CustomTabsService"
internal const val TWA_SERVICE_CATEGORY =
  "androidx.browser.trusted.category.TrustedWebActivities"

internal enum class FallbackPolicy(val value: String) {
  CUSTOM_TABS("custom-tabs"),
  WEBVIEW("webview"),
  NONE("none");

  companion object {
    fun fromValue(value: String): FallbackPolicy? =
      entries.firstOrNull { it.value == value.lowercase() }
  }
}

internal enum class LaunchSurface(val mode: String) {
  TWA("twa"),
  CUSTOM_TABS("custom-tabs"),
  WEBVIEW("webview")
}

/**
 * What the device can do with the resolved browser package.
 */
internal data class ProviderCapabilities(
  val packageName: String?,
  val installed: Boolean,
  val supportsCustomTabs: Boolean,
  val supportsTwa: Boolean,
  val isExplicit: Boolean
)

internal enum class LaunchStrategy { TWA, CUSTOM_TABS, WEBVIEW, ERROR }

internal data class LaunchDecision(
  val strategy: LaunchStrategy,
  val errorCode: String? = null,
  val errorMessage: String? = null
)

/**
 * Chooses the launch surface from the browser capabilities and the configured
 * fallback policy.
 *
 * An explicitly requested browser is never silently replaced by another one:
 * when it is missing or unusable the configured fallback policy applies, and
 * `none` surfaces a descriptive error.
 */
internal fun decideLaunchStrategy(
  capabilities: ProviderCapabilities,
  fallback: FallbackPolicy
): LaunchDecision {
  if (capabilities.isExplicit) {
    if (!capabilities.installed) {
      return when (fallback) {
        FallbackPolicy.WEBVIEW -> LaunchDecision(LaunchStrategy.WEBVIEW)
        else -> LaunchDecision(
          LaunchStrategy.ERROR,
          "ERR_TWA_BROWSER_UNAVAILABLE",
          "The requested browser package \"${capabilities.packageName}\" is not installed. " +
            "No other browser is selected automatically when browserPackage is set."
        )
      }
    }
    if (!capabilities.supportsCustomTabs) {
      return when (fallback) {
        FallbackPolicy.WEBVIEW -> LaunchDecision(LaunchStrategy.WEBVIEW)
        else -> LaunchDecision(
          LaunchStrategy.ERROR,
          "ERR_TWA_BROWSER_UNAVAILABLE",
          "The requested browser package \"${capabilities.packageName}\" does not expose an " +
            "Android Custom Tabs service, so it cannot host a Trusted Web Activity."
        )
      }
    }
  }

  if (capabilities.supportsTwa && capabilities.packageName != null) {
    return LaunchDecision(LaunchStrategy.TWA)
  }

  if (capabilities.supportsCustomTabs && capabilities.packageName != null) {
    return when (fallback) {
      FallbackPolicy.CUSTOM_TABS -> LaunchDecision(LaunchStrategy.CUSTOM_TABS)
      FallbackPolicy.WEBVIEW -> LaunchDecision(LaunchStrategy.WEBVIEW)
      FallbackPolicy.NONE -> LaunchDecision(
        LaunchStrategy.ERROR,
        "ERR_TWA_NO_BROWSER",
        "The available browser \"${capabilities.packageName}\" does not support Trusted Web " +
          "Activities. Install a TWA-capable browser (for example Chrome) or use " +
          "fallback: \"custom-tabs\" or \"webview\"."
      )
    }
  }

  return when (fallback) {
    FallbackPolicy.CUSTOM_TABS -> LaunchDecision(
      LaunchStrategy.ERROR,
      "ERR_TWA_CUSTOM_TABS_UNAVAILABLE",
      "No browser supporting Android Custom Tabs is installed, so neither a Trusted Web " +
        "Activity nor the Custom Tabs fallback can be launched."
    )
    FallbackPolicy.WEBVIEW -> LaunchDecision(LaunchStrategy.WEBVIEW)
    FallbackPolicy.NONE -> LaunchDecision(
      LaunchStrategy.ERROR,
      "ERR_TWA_NO_BROWSER",
      "No browser supporting Trusted Web Activities is installed. " +
        "A Custom Tab or regular browser is not used as a fallback."
    )
  }
}

/**
 * Chooses the retry surface for a fallback-eligible TWA launch failure.
 *
 * Verification and configuration failures are never fallback-eligible, so this
 * returns null for them regardless of the configured policy. `none` never
 * falls back.
 */
internal fun resolveFallbackStrategy(
  fallback: FallbackPolicy,
  fallbackEligible: Boolean
): LaunchStrategy? = when {
  !fallbackEligible -> null
  fallback == FallbackPolicy.CUSTOM_TABS -> LaunchStrategy.CUSTOM_TABS
  fallback == FallbackPolicy.WEBVIEW -> LaunchStrategy.WEBVIEW
  else -> null
}

internal object TwaProviderResolver {

  fun resolve(packageManager: PackageManager, requestedPackage: String?): ProviderCapabilities {
    if (requestedPackage != null) {
      return inspect(packageManager, requestedPackage)
    }

    // A PackageManager failure must not escape as an untyped launch error; an
    // empty capability set lets the configured fallback policy decide.
    val action = runCatching { TwaProviderPicker.pickProvider(packageManager) }.getOrNull()
      ?: return ProviderCapabilities(null, false, false, false, false)
    val provider = action.provider
    return when (action.launchMode) {
      TwaProviderPicker.LaunchMode.TRUSTED_WEB_ACTIVITY ->
        ProviderCapabilities(provider, true, true, true, false)
      TwaProviderPicker.LaunchMode.CUSTOM_TAB ->
        ProviderCapabilities(provider, true, true, false, false)
      else ->
        ProviderCapabilities(provider, provider != null, false, false, false)
    }
  }

  fun inspect(packageManager: PackageManager, packageName: String): ProviderCapabilities {
    val installed = runCatching { packageManager.getPackageInfo(packageName, 0) }.isSuccess

    if (!installed) {
      return ProviderCapabilities(packageName, false, false, false, true)
    }

    val services = runCatching { queryCustomTabsServices(packageManager, packageName) }
      .getOrDefault(emptyList())
    if (services.isEmpty()) {
      return ProviderCapabilities(packageName, true, false, false, true)
    }

    val declaredCategory = services.any { info ->
      info.filter?.hasCategory(TWA_SERVICE_CATEGORY) == true
    }
    val legacySupport = runCatching {
      ChromeLegacyUtils.supportsTrustedWebActivities(packageManager, packageName)
    }.getOrDefault(false)

    return ProviderCapabilities(
      packageName,
      true,
      true,
      declaredCategory || legacySupport,
      true
    )
  }

  /**
   * Queries the Custom Tabs services declared by [packageName].
   *
   * `GET_RESOLVED_FILTER` is required: without it the returned [ResolveInfo]
   * has a null `filter`, so the TWA category check below could never match and
   * a TWA-capable explicit `browserPackage` would be reported as a browser that
   * cannot host a TWA.
   */
  private fun queryCustomTabsServices(
    packageManager: PackageManager,
    packageName: String
  ): List<android.content.pm.ResolveInfo> {
    val intent = Intent(CUSTOM_TABS_SERVICE_ACTION).setPackage(packageName)
    val flags = PackageManager.GET_RESOLVED_FILTER
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      packageManager.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(flags.toLong()))
    } else {
      @Suppress("DEPRECATION")
      packageManager.queryIntentServices(intent, flags)
    }
  }
}
