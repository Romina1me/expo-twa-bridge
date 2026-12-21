package expo.modules.twabridge

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.browser.customtabs.CustomTabsService
import expo.modules.kotlin.Promise

/**
 * Owns the launch lifecycle for one Expo module instance: request parsing,
 * provider resolution, surface selection, fallback retries and the PostMessage
 * entry points.
 *
 * It keeps the active [StrictTwaLauncher] between `launch` and `postMessage`
 * calls and reports browser events through [EventSink], so
 * [ExpoTwaBridgeModule] stays a thin bridge over the Expo module API.
 */
internal class TwaLaunchController(
  private val events: EventSink
) {
  internal interface EventSink {
    fun send(name: String, body: Map<String, Any?>? = null)
  }

  private var launcher: StrictTwaLauncher? = null

  val isActive: Boolean
    get() = launcher != null

  /**
   * Parses [TwaLaunchRequest] and starts the launch on the UI thread. Every
   * path settles [promise], including a fallback that also fails.
   */
  fun launch(
    activity: Activity,
    url: String,
    displayMode: String,
    fallback: String,
    browserPackage: String?,
    additionalTrustedOrigins: List<String>,
    options: TwaLaunchOptionsRecord?,
    verification: String,
    promise: Promise
  ) {
    val parseResult = TwaLaunchRequestParser.parse(
      url = url,
      displayMode = displayMode,
      fallback = fallback,
      browserPackage = browserPackage,
      additionalTrustedOrigins = additionalTrustedOrigins,
      options = options,
      verification = verification
    )
    if (parseResult is TwaLaunchRequestParseResult.Failure) {
      promise.reject(parseResult.code, parseResult.message, null)
      return
    }

    val request = (parseResult as TwaLaunchRequestParseResult.Success).request

    // Custom Tabs service binding and Activity launching must happen on the UI thread.
    activity.runOnUiThread {
      try {
        start(activity, request, promise)
      } catch (error: Exception) {
        promise.reject(
          "ERR_TWA_LAUNCH_FAILED",
          error.message ?: "The Trusted Web Activity could not be launched.",
          error
        )
      }
    }
  }

  private val retryHandler = Handler(Looper.getMainLooper())

  /**
   * Sends a message to the web page through the existing session.
   *
   * The browser reports `RESULT_FAILURE_MESSAGING_ERROR` when the page's
   * MessagePort is not attached yet, which happens for a few milliseconds
   * right after `onMessageChannelReady` on a reload. Retrying on the native
   * main looper (instead of a JS timer, which can be paused while the wrapper
   * Activity is in the background) lets the announcement arrive reliably.
   */
  fun postMessage(message: String, promise: Promise) {
    val activeLauncher = launcher
    if (activeLauncher == null) {
      promise.reject(
        "ERR_TWA_POSTMESSAGE_NOT_READY",
        "The PostMessage channel is not ready. Launch a TWA with postMessage enabled first.",
        null
      )
      return
    }
    sendPostMessage(activeLauncher, message, 0, promise)
  }

  private fun sendPostMessage(
    target: StrictTwaLauncher,
    message: String,
    attempt: Int,
    promise: Promise
  ) {
    if (launcher !== target) {
      promise.reject(
        "ERR_TWA_POSTMESSAGE_NOT_READY",
        "The PostMessage channel is not ready.",
        null
      )
      return
    }
    when (val result = target.postMessage(message)) {
      null -> promise.reject(
        "ERR_TWA_POSTMESSAGE_NOT_READY",
        "The PostMessage channel is not ready.",
        null
      )
      CustomTabsService.RESULT_SUCCESS -> promise.resolve(null)
      CustomTabsService.RESULT_FAILURE_MESSAGING_ERROR -> {
        val delay = MESSAGE_RETRY_DELAYS_MS.getOrNull(attempt)
        if (delay == null) {
          target.onPostMessageDeliveryFailed(
            "The page's MessagePort did not accept the PostMessage after retries " +
              "(result code $result)."
          )
          promise.reject(
            "ERR_TWA_POSTMESSAGE_FAILED",
            "The browser rejected the PostMessage (result code $result).",
            null
          )
        } else {
          retryHandler.postDelayed(
            { sendPostMessage(target, message, attempt + 1, promise) },
            delay
          )
        }
      }
      else -> promise.reject(
        "ERR_TWA_POSTMESSAGE_FAILED",
        "The browser rejected the PostMessage (result code $result).",
        null
      )
    }
  }

  fun isPostMessageReady(): Boolean = launcher?.isPostMessageReady() == true

  /** Re-checks the active PostMessage connection after the Activity resumes. */
  fun onForeground() {
    launcher?.onForeground()
  }

  /** Releases the active launcher, rejecting any launch that has not settled. */
  fun destroy() {
    launcher?.destroy()
    launcher = null
  }

  private fun start(activity: Activity, request: TwaLaunchRequest, promise: Promise) {
    launcher?.destroy()

    val capabilities =
      TwaProviderResolver.resolve(activity.packageManager, request.requestedPackage)
    val decision = decideLaunchStrategy(capabilities, request.fallbackPolicy)
    val providerPackage = capabilities.packageName

    Log.i(
      TAG,
      "Launch request: url=${request.uri}, fallback=${request.fallbackPolicy.value}, " +
        "verification=${request.verificationMode.value}, " +
        "requestedPackage=${request.requestedPackage}, resolvedProvider=$providerPackage, " +
        "providerVersion=${providerVersionOf(activity, providerPackage)}, " +
        "twa=${capabilities.supportsTwa}, customTabs=${capabilities.supportsCustomTabs}, " +
        "decision=${decision.strategy}"
    )

    when (decision.strategy) {
      LaunchStrategy.ERROR -> promise.reject(
        decision.errorCode ?: "ERR_TWA_LAUNCH_FAILED",
        decision.errorMessage ?: "The Trusted Web Activity could not be launched.",
        null
      )

      LaunchStrategy.CUSTOM_TABS -> {
        if (providerPackage == null) {
          promise.reject(
            "ERR_TWA_CUSTOM_TABS_UNAVAILABLE",
            "No browser supporting Android Custom Tabs is installed.",
            null
          )
          return
        }

        val customTabsLauncher = StrictTwaLauncher(activity)
        launcher = customTabsLauncher
        customTabsLauncher.launchCustomTabs(
          providerPackage,
          request.uri,
          request.postMessageConfig?.sourceOrigin,
          request.postMessageConfig?.targetOrigin,
          request.postMessageConfig?.autoReconnect ?: false,
          createCallback(
            activity = activity,
            request = request,
            surface = LaunchSurface.CUSTOM_TABS,
            fallbackPackage = providerPackage,
            promise = promise,
            allowFallbackFromTwa = false
          )
        )
      }

      LaunchStrategy.WEBVIEW -> {
        Log.i(TAG, "Launching the WebView fallback: url=${request.uri}")
        launchWebView(activity, request, promise)
      }

      LaunchStrategy.TWA -> {
        if (providerPackage == null) {
          promise.reject(
            "ERR_TWA_NO_BROWSER",
            "No browser supporting Trusted Web Activities is installed.",
            null
          )
          return
        }

        Log.i(TAG, "Verifying TWA relationship: provider=$providerPackage, url=${request.uri}")

        val twaLauncher = StrictTwaLauncher(activity)
        launcher = twaLauncher
        twaLauncher.launch(
          providerPackage,
          request.uri,
          request.displayMode,
          request.trustedOrigins,
          request.verificationMode,
          request.splashScreenConfig,
          request.postMessageConfig?.sourceOrigin,
          request.postMessageConfig?.targetOrigin,
          request.postMessageConfig?.autoReconnect ?: false,
          createCallback(
            activity = activity,
            request = request,
            surface = LaunchSurface.TWA,
            fallbackPackage = providerPackage,
            promise = promise,
            allowFallbackFromTwa = true
          )
        )
      }
    }
  }

  /**
   * Builds the launcher callback for a surface. A fallback-eligible TWA
   * failure is retried once with the configured fallback surface; verification
   * failures are never retried.
   */
  private fun createCallback(
    activity: Activity,
    request: TwaLaunchRequest,
    surface: LaunchSurface,
    fallbackPackage: String?,
    promise: Promise,
    allowFallbackFromTwa: Boolean
  ): StrictTwaLauncher.Callback =
    object : StrictTwaLauncher.Callback {
      override fun onLaunched() {
        promise.resolve(surface.mode)
      }

      override fun onError(
        code: String,
        message: String,
        cause: Throwable?,
        fallbackEligible: Boolean
      ) {
        val strategy = if (allowFallbackFromTwa) {
          resolveFallbackStrategy(request.fallbackPolicy, fallbackEligible)
        } else {
          null
        }

        val canFallbackToCustomTabs =
          strategy == LaunchStrategy.CUSTOM_TABS && fallbackPackage != null
        val canFallbackToWebView = strategy == LaunchStrategy.WEBVIEW

        if (!canFallbackToCustomTabs && !canFallbackToWebView) {
          promise.reject(code, message, cause)
          return
        }

        if (canFallbackToWebView) {
          Log.i(TAG, "$code: $message — falling back to the WebView.")
          launcher?.destroy()
          launcher = null
          launchWebView(activity, request, promise, cause)
          return
        }

        Log.i(TAG, "$code: $message — falling back to Android Custom Tabs.")

        launcher?.destroy()
        val fallbackLauncher = StrictTwaLauncher(activity)
        launcher = fallbackLauncher
        fallbackLauncher.launchCustomTabs(
          fallbackPackage!!,
          request.uri,
          request.postMessageConfig?.sourceOrigin,
          request.postMessageConfig?.targetOrigin,
          request.postMessageConfig?.autoReconnect ?: false,
          createCallback(
            activity = activity,
            request = request,
            surface = LaunchSurface.CUSTOM_TABS,
            fallbackPackage = fallbackPackage,
            promise = promise,
            allowFallbackFromTwa = false
          )
        )
      }

      override fun onNavigationEvent(signal: NavigationSignal) {
        events.send("onNavigationEvent", mapOf("signal" to signal.value))
      }

      override fun onServiceDisconnected() {
        events.send("onServiceDisconnected")
      }

      override fun onChannelReady() {
        events.send("onChannelReady")
      }

      override fun onChannelError(code: String, message: String) {
        events.send(
          "onChannelError",
          mapOf("code" to code, "message" to message)
        )
      }

      override fun onChannelClosed() {
        events.send("onChannelClosed")
      }

      override fun onMessage(data: String) {
        events.send("onMessage", mapOf("data" to data))
      }
    }

  /**
   * Dispatches the WebView surface and settles [promise]. It never creates a
   * PostMessage channel, which is reported as a channel error when requested.
   */
  private fun launchWebView(
    activity: Activity,
    request: TwaLaunchRequest,
    promise: Promise,
    cause: Throwable? = null
  ) {
    launcher = null
    if (!TwaWebViewFallback(activity).launch(request.uri, request.immersive)) {
      promise.reject(
        "ERR_TWA_FALLBACK_FAILED",
        "The WebView fallback could not be launched.",
        cause
      )
      return
    }

    if (request.postMessageConfig != null) {
      emitWebViewPostMessageUnavailable()
    }
    promise.resolve(LaunchSurface.WEBVIEW.mode)
  }

  private fun emitWebViewPostMessageUnavailable() {
    events.send(
      "onChannelError",
      mapOf(
        "code" to "ERR_TWA_POSTMESSAGE_UNAVAILABLE",
        "message" to "PostMessage is not available in the WebView fallback. " +
          "Use fallback: \"custom-tabs\" or launch a Trusted Web Activity to use PostMessage."
      )
    )
  }

  /**
   * The provider's version name for diagnostics. Browser rendering
   * regressions are version specific, so the version belongs in the log line
   * that also names the provider.
   */
  private fun providerVersionOf(activity: Activity, packageName: String?): String {
    if (packageName == null) {
      return "none"
    }
    return runCatching {
      activity.packageManager.getPackageInfo(packageName, 0).versionName ?: "unknown"
    }.getOrDefault("unknown")
  }

  private companion object {
    const val TAG = "ExpoTwaBridge"

    // Bounded retry window for a MessagePort that is still being attached.
    val MESSAGE_RETRY_DELAYS_MS = longArrayOf(40L, 80L, 160L, 320L, 640L)
  }
}
