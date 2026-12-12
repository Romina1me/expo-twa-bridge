package expo.modules.twabridge

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.util.Log

/**
 * Opens the explicit `fallback: 'webview'` surface.
 *
 * It only dispatches the dedicated [TwaWebViewActivity]; that Activity owns the
 * WebView configuration, navigation policy and error UI. The caller is
 * responsible for reporting that no PostMessage channel exists on this surface.
 */
internal class TwaWebViewFallback(private val activity: Activity) {

  fun launch(uri: Uri, immersive: Boolean): Boolean =
    try {
      val intent = Intent(activity, TwaWebViewActivity::class.java).apply {
        putExtra(TwaWebViewActivity.EXTRA_URL, uri.toString())
        putExtra(TwaWebViewActivity.EXTRA_IMMERSIVE, immersive)
      }
      activity.startActivity(intent)
      true
    } catch (error: Exception) {
      Log.e(TAG, "The WebView fallback could not be launched.", error)
      false
    }
}
