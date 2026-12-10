package expo.modules.twabridge

import android.graphics.Color
import android.net.Uri
import android.view.WindowManager
import androidx.browser.trusted.TrustedWebActivityDisplayMode

private const val DISPLAY_MODE_DEFAULT = "default"
private const val DISPLAY_MODE_IMMERSIVE = "immersive"
private val DEFAULT_SPLASH_BACKGROUND_COLOR = Color.WHITE

internal data class PostMessageConfig(
  val sourceOrigin: String,
  val targetOrigin: String,
  val autoReconnect: Boolean
)

internal data class TwaLaunchRequest(
  val uri: Uri,
  val displayMode: TrustedWebActivityDisplayMode,
  val immersive: Boolean,
  val fallbackPolicy: FallbackPolicy,
  val verificationMode: VerificationMode,
  val trustedOrigins: List<String>,
  val postMessageConfig: PostMessageConfig?,
  val splashScreenConfig: SplashScreenConfig?,
  val requestedPackage: String?
)

internal sealed interface TwaLaunchRequestParseResult {
  data class Success(val request: TwaLaunchRequest) : TwaLaunchRequestParseResult
  data class Failure(val code: String, val message: String) : TwaLaunchRequestParseResult
}

internal object TwaLaunchRequestParser {
  fun parse(
    url: String,
    displayMode: String,
    fallback: String,
    browserPackage: String?,
    additionalTrustedOrigins: List<String>,
    options: TwaLaunchOptionsRecord?,
    verification: String
  ): TwaLaunchRequestParseResult {
    val uri = parseHttpsUrl(url) ?: return TwaLaunchRequestParseResult.Failure(
      "ERR_TWA_INVALID_URL",
      "Only absolute HTTPS URLs can be opened in a Trusted Web Activity."
    )

    val mode = parseDisplayMode(displayMode) ?: return TwaLaunchRequestParseResult.Failure(
      "ERR_TWA_INVALID_DISPLAY_MODE",
      "displayMode must be either \"immersive\" or \"default\"."
    )
    val immersive = mode is TrustedWebActivityDisplayMode.ImmersiveMode

    val fallbackPolicy = FallbackPolicy.fromValue(fallback) ?: return TwaLaunchRequestParseResult.Failure(
      "ERR_TWA_INVALID_FALLBACK_MODE",
      "fallback must be either \"custom-tabs\", \"webview\" or \"none\"."
    )

    val verificationMode = VerificationMode.fromValue(verification) ?: return TwaLaunchRequestParseResult.Failure(
      "ERR_TWA_INVALID_VERIFICATION_MODE",
      "verification must be either \"strict\" or \"permissive\"."
    )

    val trustedOrigins = parseTrustedOrigins(additionalTrustedOrigins) ?: return TwaLaunchRequestParseResult.Failure(
      "ERR_TWA_INVALID_ORIGIN",
      "additionalTrustedOrigins must contain absolute HTTPS origins without a path."
    )

    val postMessageOptions = options?.postMessage
    val postMessageConfig = parsePostMessageConfig(uri, postMessageOptions)
    if (postMessageOptions != null && postMessageConfig == null) {
      return TwaLaunchRequestParseResult.Failure(
        "ERR_TWA_POSTMESSAGE_INVALID_ORIGIN",
        "PostMessage origins must be absolute HTTPS origins without a path."
      )
    }

    val splashScreenOptions = options?.splashScreen
    val splashScreenConfig = parseSplashScreenConfig(splashScreenOptions)
    if (splashScreenOptions != null && splashScreenConfig == null) {
      return TwaLaunchRequestParseResult.Failure(
        "ERR_TWA_INVALID_SPLASH_SCREEN",
        "splashScreen must include an image or a hex backgroundColor such as " +
          "\"#RRGGBB\" or \"#AARRGGBB\"."
      )
    }

    val requestedPackage = browserPackage?.takeIf { it.isNotBlank() }

    return TwaLaunchRequestParseResult.Success(
      TwaLaunchRequest(
        uri = uri,
        displayMode = mode,
        immersive = immersive,
        fallbackPolicy = fallbackPolicy,
        verificationMode = verificationMode,
        trustedOrigins = trustedOrigins,
        postMessageConfig = postMessageConfig,
        splashScreenConfig = splashScreenConfig,
        requestedPackage = requestedPackage
      )
    )
  }

  private fun parseDisplayMode(value: String): TrustedWebActivityDisplayMode? =
    when (value.lowercase()) {
      DISPLAY_MODE_IMMERSIVE -> TrustedWebActivityDisplayMode.ImmersiveMode(
        true,
        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
      )
      DISPLAY_MODE_DEFAULT -> TrustedWebActivityDisplayMode.DefaultMode()
      else -> null
    }

  private fun parseTrustedOrigins(origins: List<String>): List<String>? {
    val result = mutableListOf<String>()
    for (origin in origins) {
      val normalized = parseOrigin(origin) ?: return null
      if (!result.contains(normalized)) {
        result.add(normalized)
      }
    }
    return result
  }

  private fun parsePostMessageConfig(
    uri: Uri,
    options: TwaPostMessageOptionsRecord?
  ): PostMessageConfig? {
    if (options == null) {
      return null
    }

    val source = when {
      options.sourceOrigin == null -> originOf(uri) ?: return null
      else -> parseOrigin(options.sourceOrigin!!) ?: return null
    }
    val target = when {
      options.targetOrigin == null -> source
      else -> parseOrigin(options.targetOrigin!!) ?: return null
    }
    return PostMessageConfig(source, target, options.autoReconnect)
  }

  private fun parseSplashScreenConfig(
    options: TwaSplashScreenOptionsRecord?
  ): SplashScreenConfig? {
    if (options == null) {
      return null
    }

    val image = options.image?.trim()?.takeIf { it.isNotEmpty() }

    val backgroundColor = options.backgroundColor?.let { value ->
      runCatching { Color.parseColor(value) }.getOrNull() ?: return null
    }

    if (image == null && backgroundColor == null) {
      return null
    }

    return SplashScreenConfig(
      image = image,
      backgroundColor = backgroundColor ?: DEFAULT_SPLASH_BACKGROUND_COLOR
    )
  }
}
