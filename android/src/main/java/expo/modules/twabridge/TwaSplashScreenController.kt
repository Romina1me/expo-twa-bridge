package expo.modules.twabridge

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.util.Log
import androidx.browser.customtabs.CustomTabsSession

/**
 * Prepares the optional TWA splash screen and tracks whether the launch may
 * proceed: either the splash params became available, the provider does not
 * support splash screens, or preparation timed out. [Host.onSplashResolved] is
 * always called on the main thread.
 */
internal class TwaSplashScreenController(
  private val activity: Activity,
  private val handler: Handler,
  private val host: Host
) {
  internal interface Host {
    val isLaunchSettled: Boolean
    fun onSplashResolved()
  }

  var params: Bundle? = null
    private set

  var resolved: Boolean = true
    private set

  private val timeoutRunnable = Runnable {
    if (host.isLaunchSettled || resolved) {
      return@Runnable
    }
    Log.w(
      TAG,
      "Splash screen preparation timed out after ${SPLASH_TIMEOUT_MS / 1000} seconds; " +
        "launching without it."
    )
    params = null
    resolved = true
    host.onSplashResolved()
  }

  fun reset(config: SplashScreenConfig?) {
    handler.removeCallbacks(timeoutRunnable)
    params = null
    resolved = config == null
  }

  fun prepare(
    config: SplashScreenConfig?,
    providerPackage: String?,
    session: CustomTabsSession
  ) {
    if (config == null) {
      resolved = true
      return
    }

    if (providerPackage == null ||
      !TwaSplashScreen.areSplashScreensSupported(activity, providerPackage)
    ) {
      Log.i(TAG, "Splash screens are not supported by $providerPackage; launching without one.")
      resolved = true
      return
    }

    handler.postDelayed(timeoutRunnable, SPLASH_TIMEOUT_MS)

    TwaSplashScreen.prepare(activity, providerPackage, session, config) { params ->
      handler.removeCallbacks(timeoutRunnable)
      if (host.isLaunchSettled) {
        return@prepare
      }
      this.params = params
      resolved = true
      host.onSplashResolved()
    }
  }

  /** The launch timeout fired first; proceed without a splash screen. */
  fun resolveWithoutSplash() {
    params = null
    resolved = true
  }

  fun cancelTimeout() {
    handler.removeCallbacks(timeoutRunnable)
  }

  private companion object {
    const val SPLASH_TIMEOUT_MS = 10_000L
  }
}
