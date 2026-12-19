package expo.modules.twabridge

import android.app.Activity
import android.os.Bundle
import android.util.Log
import androidx.browser.customtabs.CustomTabsSession

/**
 * Prepares the optional TWA splash screen and tracks whether the launch may
 * proceed. Resolution is driven only by the preparation callback, which is
 * always delivered on the main thread by [TwaSplashScreen].
 */
internal class TwaSplashScreenController(
  private val activity: Activity,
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

  private var generation = 0

  fun reset(config: SplashScreenConfig?) {
    generation += 1
    params = null
    resolved = config == null
  }

  fun prepare(
    config: SplashScreenConfig?,
    providerPackage: String?,
    session: CustomTabsSession
  ) {
    generation += 1
    val prepareGeneration = generation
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

    TwaSplashScreen.prepare(activity, providerPackage, session, config) { params ->
      if (host.isLaunchSettled || prepareGeneration != generation) {
        return@prepare
      }
      this.params = params
      resolved = true
      host.onSplashResolved()
    }
  }

  private companion object {
    const val TAG = "ExpoTwaBridge"
  }
}
