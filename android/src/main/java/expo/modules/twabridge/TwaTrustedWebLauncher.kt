package expo.modules.twabridge

import android.app.Activity
import android.net.Uri
import android.os.Handler
import androidx.browser.customtabs.CustomTabsSession

/**
 * Owns the TWA preparation path: Digital Asset Links verification, optional
 * splash preparation and the gate that only dispatches once both are resolved.
 */
internal class TwaTrustedWebLauncher(
  activity: Activity,
  handler: Handler,
  private val host: Host
) {
  interface Host {
    val isLaunchSettled: Boolean
    val browserConnection: TwaBrowserConnection
    fun launchTwa(session: CustomTabsSession, splashParams: android.os.Bundle?)
    fun failLaunch(
      code: String,
      message: String,
      cause: Throwable?,
      fallbackEligible: Boolean
    )
  }

  private val launchVerification = TwaLaunchVerification(
    handler = handler,
    sessionProvider = { host.browserConnection.session },
    host = object : TwaLaunchVerification.Host {
      override val isLaunchSettled: Boolean
        get() = host.isLaunchSettled

      override fun onVerificationSatisfied() {
        this@TwaTrustedWebLauncher.onVerificationSatisfied()
      }

      override fun onVerificationFailed(code: String, message: String) {
        host.failLaunch(code, message, null, fallbackEligible = false)
      }
    }
  )

  private val splashScreenController = TwaSplashScreenController(
    activity = activity,
    host = object : TwaSplashScreenController.Host {
      override val isLaunchSettled: Boolean
        get() = host.isLaunchSettled

      override fun onSplashResolved() {
        maybeLaunch()
      }
    }
  )

  private var verificationMode = VerificationMode.PERMISSIVE
  private var verificationSatisfied = false
  private var session: CustomTabsSession? = null

  fun reset() {
    verificationSatisfied = false
    session = null
    launchVerification.reset()
    splashScreenController.reset(null)
  }

  fun start(
    providerPackage: String,
    uri: Uri,
    verificationMode: VerificationMode,
    splashScreen: SplashScreenConfig?,
    session: CustomTabsSession
  ) {
    this.verificationMode = verificationMode
    this.session = session
    verificationSatisfied = false
    launchVerification.reset()
    splashScreenController.reset(splashScreen)
    splashScreenController.prepare(splashScreen, providerPackage, session)

    val mainOrigin = originOf(uri)
    if (mainOrigin == null) {
      host.failLaunch(
        "ERR_TWA_INVALID_URL",
        "Only absolute HTTPS URLs can be opened in a Trusted Web Activity.",
        null,
        fallbackEligible = false
      )
      return
    }

    launchVerification.addOrigins(listOf(mainOrigin))
    if (VerificationPolicy.requiresPreLaunchVerification(verificationMode)) {
      launchVerification.submitAll(session, verificationMode)
    } else {
      onVerificationSatisfied()
    }
  }

  fun onRelationshipValidation(origin: String, result: Boolean) {
    launchVerification.onResult(origin, result, verificationMode)
  }

  private fun onVerificationSatisfied() {
    if (host.isLaunchSettled) return
    verificationSatisfied = true
    maybeLaunch()
  }

  private fun maybeLaunch() {
    if (host.isLaunchSettled || !verificationSatisfied || !splashScreenController.resolved) {
      return
    }
    val currentSession = session ?: return
    host.launchTwa(currentSession, splashScreenController.params)
  }
}
