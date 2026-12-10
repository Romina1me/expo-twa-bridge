package expo.modules.twabridge

import android.app.Activity
import android.net.Uri
import android.os.Bundle
import androidx.browser.customtabs.CustomTabsIntent
import androidx.browser.customtabs.CustomTabsSession
import androidx.browser.trusted.TrustedWebActivityDisplayMode
import androidx.browser.trusted.TrustedWebActivityIntentBuilder

/**
 * Builds and dispatches the browser intents used by the launcher.
 *
 * State transitions, callbacks, logging and timeout scheduling stay in
 * [StrictTwaLauncher]; this class only constructs and launches intents.
 */
internal class TwaIntentDispatcher(private val activity: Activity) {
  fun launchTrustedWebActivity(
    uri: Uri,
    displayMode: TrustedWebActivityDisplayMode,
    additionalTrustedOrigins: List<String>,
    splashParams: Bundle?,
    session: CustomTabsSession,
    providerPackage: String,
    onBeforeLaunch: () -> Unit
  ) {
    val builder = TrustedWebActivityIntentBuilder(uri).setDisplayMode(displayMode)
    if (additionalTrustedOrigins.isNotEmpty()) {
      builder.setAdditionalTrustedOrigins(additionalTrustedOrigins)
    }
    splashParams?.let { builder.setSplashScreenParams(it) }

    val intent = builder.build(session)
    // Route the launch to the verified provider instead of the system default.
    intent.intent.setPackage(providerPackage)

    onBeforeLaunch()
    intent.launchTrustedWebActivity(activity)
  }

  fun launchCustomTabs(session: CustomTabsSession, uri: Uri, providerPackage: String) {
    val customTabsIntent = CustomTabsIntent.Builder(session).build()
    customTabsIntent.intent.setPackage(providerPackage)
    customTabsIntent.launchUrl(activity, uri)
  }

  fun launchCustomTabsWithoutSession(uri: Uri, providerPackage: String) {
    val customTabsIntent = CustomTabsIntent.Builder().build()
    customTabsIntent.intent.setPackage(providerPackage)
    customTabsIntent.launchUrl(activity, uri)
  }
}
