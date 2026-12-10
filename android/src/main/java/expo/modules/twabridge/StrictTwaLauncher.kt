package expo.modules.twabridge

import android.app.Activity
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.browser.customtabs.CustomTabsService
import androidx.browser.customtabs.CustomTabsSession
import androidx.browser.trusted.TrustedWebActivityDisplayMode
import androidx.browser.trusted.TrustedWebActivityIntentBuilder

/**
 * Orchestrates a TWA or Custom Tabs launch: verifies the requested origins,
 * prepares the optional splash screen, dispatches the intent and reports launch
 * and navigation events. Browser binding and PostMessage state live in
 * [TwaBrowserConnection] and [TwaPostMessageChannel] respectively.
 *
 * TWA launches only happen after `handle_all_urls` Digital Asset Links
 * verification succeeds for every requested origin. The Custom Tabs fallback
 * skips that verification because the browser chrome is visible, so no trust
 * relationship is needed. When PostMessage is enabled, the same session
 * additionally validates `use_as_origin` and opens a MessagePort-backed
 * channel after the first navigation finishes, on both surfaces.
 */
internal class StrictTwaLauncher(private val activity: Activity) {

  internal interface Callback {
    /** The browser accepted the TWA intent (or the Custom Tab). Not a render signal. */
    fun onLaunched()

    /**
     * @param fallbackEligible true when the failure is a browser/environment
     * problem that the Custom Tabs fallback could work around. Verification
     * and configuration failures are never fallback-eligible.
     */
    fun onError(code: String, message: String, cause: Throwable?, fallbackEligible: Boolean)

    /** A navigation event reported by the browser, or a diagnostic timeout. */
    fun onNavigationEvent(signal: NavigationSignal)

    /** The browser's Custom Tabs service disconnected after the launch settled. */
    fun onServiceDisconnected()

    fun onChannelReady()
    fun onChannelError(code: String, message: String)
    fun onChannelClosed()
    fun onMessage(data: String)
  }

  private val handler = Handler(Looper.getMainLooper())

  private var providerPackage: String? = null
  private var uri: Uri? = null
  private var displayMode: TrustedWebActivityDisplayMode? = null
  private var additionalTrustedOrigins: List<String> = emptyList()
  private var verificationMode: VerificationMode = VerificationMode.PERMISSIVE
  private var splashScreen: SplashScreenConfig? = null
  private var verificationSatisfied = false
  private var splashResolved = false
  private var splashParams: Bundle? = null

  private var destroyed = false

  private var callback: Callback? = null
  private var launchSettled = false
  private var openWithoutSession = false
  private var timeline = LaunchTimeline()
  private var sawNavigationEvent = false

  private val postMessageChannel: TwaPostMessageChannel = TwaPostMessageChannel(
    handler = handler,
    sessionProvider = { browserConnection.session },
    callbackProvider = { callback },
    launchSettledProvider = { launchSettled },
    destroyedProvider = { destroyed }
  )

  private val launchVerification: TwaLaunchVerification = TwaLaunchVerification(
    handler = handler,
    sessionProvider = { session },
    host = object : TwaLaunchVerification.Host {
      override val isLaunchSettled: Boolean
        get() = launchSettled

      override fun onVerificationSatisfied() {
        this@StrictTwaLauncher.onVerificationSatisfied()
      }

      override fun onVerificationFailed(code: String, message: String) {
        failLaunch(code, message, null, fallbackEligible = false)
      }
    }
  )

  private val browserConnection: TwaBrowserConnection = TwaBrowserConnection(
    appContext = activity.applicationContext,
    handler = handler,
    timelineProvider = { timeline },
    host = object : TwaBrowserConnection.Host {
      override val isLaunchSettled: Boolean
        get() = launchSettled

      override val isDestroyed: Boolean
        get() = destroyed

      override fun isSessionRecoveryInProgress(): Boolean =
        postMessageChannel.isRecoveryInProgress()

      override fun onServiceConnectedAfterLaunch(client: CustomTabsClient) {
        handleServiceConnectedAfterLaunch(client)
      }

      override fun onServiceDisconnectedBeforeLaunch() {
        if (openWithoutSession) {
          openCustomTabWithoutSession()
        } else {
          failLaunch(
            "ERR_TWA_NO_BROWSER",
            "The browser disconnected before the launch completed.",
            null,
            fallbackEligible = true
          )
        }
      }

      override fun onServiceDisconnectedAfterLaunch() {
        postMessageChannel.onServiceDisconnected()
      }

      override fun onConnectFailure(message: String, cause: Throwable?) {
        failConnect(message, cause)
      }

      override fun onBindRejected() {
        if (openWithoutSession) {
          openCustomTabWithoutSession()
        } else {
          failLaunch(
            "ERR_TWA_NO_BROWSER",
            "Could not connect to the browser's Custom Tabs service.",
            null,
            fallbackEligible = true
          )
        }
      }

      override fun onSessionUnavailable(recovering: Boolean) {
        handleSessionUnavailable(recovering)
      }

      override fun onRelationshipValidation(
        relation: Int,
        origin: String,
        result: Boolean
      ) {
        when (relation) {
          CustomTabsService.RELATION_HANDLE_ALL_URLS ->
            launchVerification.onResult(origin, result, verificationMode)
          CustomTabsService.RELATION_USE_AS_ORIGIN ->
            postMessageChannel.onValidationResult(origin, result)
        }
      }

      override fun onNavigationEvent(signal: NavigationSignal) {
        handleNavigationEvent(signal)
      }

      override fun onMessageChannelReady() {
        postMessageChannel.onMessageChannelReady()
      }

      override fun onPostMessage(data: String) {
        postMessageChannel.onPostMessage(data)
      }
    }
  )

  private val session: CustomTabsSession?
    get() = browserConnection.session

  private val launchTimeoutRunnable = Runnable {
    if (launchSettled) {
      return@Runnable
    }

    // Verification already finished, so the optional splash screen is the only
    // thing that can still be pending. Launch without it instead of reporting a
    // verification failure for an otherwise verified launch.
    if (verificationSatisfied) {
      Log.w(
        TAG,
        "Splash screen preparation did not finish within " +
          "${LAUNCH_TIMEOUT_MS / 1000} seconds; launching without it."
      )
      splashParams = null
      splashResolved = true
      maybeLaunch()
      return@Runnable
    }

    when (VerificationPolicy.onTimeout(verificationMode)) {
      is VerificationDecision.Reject -> failLaunch(
        "ERR_TWA_VERIFICATION_TIMEOUT",
        "Digital Asset Links verification timed out. The browser did not respond within " +
          "${LAUNCH_TIMEOUT_MS / 1000} seconds.",
        null,
        fallbackEligible = false
      )
      // Permissive only reaches this when the service never connected: a
      // connected session launches immediately. Treat it as a launch problem,
      // not a verification failure, so the fallback policy can apply.
      VerificationDecision.ProceedUnverified -> {
        if (session != null) {
          verificationSatisfied = true
          maybeLaunch()
        } else {
          failLaunch(
            "ERR_TWA_LAUNCH_FAILED",
            "The browser did not connect within ${LAUNCH_TIMEOUT_MS / 1000} seconds.",
            null,
            fallbackEligible = true
          )
        }
      }
      else -> Unit
    }
  }

  private val splashTimeoutRunnable = Runnable {
    if (launchSettled || splashResolved) {
      return@Runnable
    }
    Log.w(
      TAG,
      "Splash screen preparation timed out after ${SPLASH_TIMEOUT_MS / 1000} seconds; " +
        "launching without it."
    )
    splashParams = null
    splashResolved = true
    maybeLaunch()
  }

  private val connectTimeoutRunnable = Runnable {
    if (launchSettled) {
      return@Runnable
    }
    Log.w(
      TAG,
      "The browser did not connect within ${CUSTOM_TABS_CONNECT_TIMEOUT_MS / 1000} seconds; " +
        "opening Custom Tabs without a browser session."
    )
    openCustomTabWithoutSession()
  }

  /**
   * Diagnostics only. A TWA whose page never starts loading produces no
   * navigation callback at all, which is otherwise indistinguishable from a
   * healthy launch. This reports that absence; it never fails or replaces the
   * launch, because Android cannot tell a slow page from a page that will never
   * paint.
   */
  private val firstNavigationTimeoutRunnable = Runnable {
    if (sawNavigationEvent || !launchSettled) {
      return@Runnable
    }
    Log.w(
      TAG,
      "No navigation event arrived within " +
        "${FIRST_NAVIGATION_TIMEOUT_MS / 1000} seconds of the launch. " +
        "The page may not have started loading. Timeline: ${timeline.summary()}"
    )
    callback?.onNavigationEvent(NavigationSignal.FIRST_NAVIGATION_TIMEOUT)
  }

  private fun handleNavigationEvent(signal: NavigationSignal) {
    if (!sawNavigationEvent) {
      sawNavigationEvent = true
      handler.removeCallbacks(firstNavigationTimeoutRunnable)
    }

    timeline.mark(signal.value)
    Log.i(TAG, "Navigation event: ${signal.value} (${timeline.summary()})")
    callback?.onNavigationEvent(signal)

    if (signal == NavigationSignal.FINISHED) {
      postMessageChannel.onNavigationFinished()
    }
  }

  /**
   * Verified TWA launch: binds to [providerPackage], validates
   * `handle_all_urls` for the main and additional origins, then launches.
   */
  fun launch(
    providerPackage: String,
    uri: Uri,
    displayMode: TrustedWebActivityDisplayMode,
    additionalTrustedOrigins: List<String>,
    verificationMode: VerificationMode,
    splashScreen: SplashScreenConfig?,
    postMessageSourceOrigin: String?,
    postMessageTargetOrigin: String?,
    postMessageAutoReconnect: Boolean,
    callback: Callback
  ) {
    prepareLaunch(
      providerPackage,
      uri,
      verificationMode,
      splashScreen,
      postMessageSourceOrigin,
      postMessageTargetOrigin,
      postMessageAutoReconnect,
      callback
    )
    this.displayMode = displayMode
    this.additionalTrustedOrigins = additionalTrustedOrigins

    val mainOrigin = originOf(uri)
    if (mainOrigin == null) {
      failLaunch(
        "ERR_TWA_INVALID_URL",
        "Only absolute HTTPS URLs can be opened in a Trusted Web Activity.",
        null,
        fallbackEligible = false
      )
      return
    }

    launchVerification.addOrigins(listOf(mainOrigin) + additionalTrustedOrigins)

    browserConnection.connect(providerPackage) { newSession ->
      prepareSplashScreen(newSession)

      if (VerificationPolicy.requiresPreLaunchVerification(verificationMode)) {
        launchVerification.submitAll(newSession, verificationMode)
        postMessageChannel.submitValidation(newSession)
      } else {
        // Permissive: launch the real TWA intent without our pre-check gate.
        // Chrome still verifies the origin itself when it handles the intent,
        // and this launch is never reported as verified.
        postMessageChannel.submitValidation(newSession)
        onVerificationSatisfied()
      }
    }

    handler.postDelayed(launchTimeoutRunnable, LAUNCH_TIMEOUT_MS)
  }

  /**
   * Custom Tabs fallback launch: binds to [providerPackage] and opens the URL
   * with visible browser chrome. PostMessage uses the same session machinery
   * as the TWA launch, so the channel keeps working on this surface.
   */
  fun launchCustomTabs(
    providerPackage: String,
    uri: Uri,
    postMessageSourceOrigin: String?,
    postMessageTargetOrigin: String?,
    postMessageAutoReconnect: Boolean,
    callback: Callback
  ) {
    prepareLaunch(
      providerPackage,
      uri,
      VerificationMode.PERMISSIVE,
      null,
      postMessageSourceOrigin,
      postMessageTargetOrigin,
      postMessageAutoReconnect,
      callback
    )

    // Custom Tabs can open without a browser session; only PostMessage needs
    // one. A browser that refuses to create a session must therefore not stop
    // the URL from opening.
    openWithoutSession = true
    handler.postDelayed(connectTimeoutRunnable, CUSTOM_TABS_CONNECT_TIMEOUT_MS)

    browserConnection.connect(providerPackage) { newSession ->
      handler.removeCallbacks(connectTimeoutRunnable)
      postMessageChannel.submitValidation(newSession)
      openCustomTab(newSession, uri)
    }
  }

  /**
   * Sends a message to the web page through the existing session.
   *
   * Returns the browser result code, or null when the channel is not ready.
   */
  fun postMessage(message: String): Int? = postMessageChannel.postMessage(message)

  fun isPostMessageReady(): Boolean = postMessageChannel.isReady()

  /**
   * Releases the browser connection.
   *
   * A launch that has not settled yet is rejected instead of being abandoned.
   * Every `launch()` call owns a Promise, and silently dropping it leaves the
   * caller's `await` pending forever. This is what a second tap used to do to
   * the first one.
   */
  fun destroy() {
    val wasChannelActive = postMessageChannel.destroy()
    val wasPending = !launchSettled

    destroyed = true
    browserConnection.invalidateSessionGeneration()
    launchSettled = true
    handler.removeCallbacks(launchTimeoutRunnable)
    handler.removeCallbacks(splashTimeoutRunnable)
    handler.removeCallbacks(connectTimeoutRunnable)
    handler.removeCallbacks(firstNavigationTimeoutRunnable)
    launchVerification.cancelAllTimeouts()
    browserConnection.unbind()
    browserConnection.clearSession()

    if (wasPending) {
      Log.i(TAG, "The launch was cancelled before it settled; rejecting it.")
      callback?.onError(
        "ERR_TWA_LAUNCH_CANCELLED",
        "The launch was cancelled before it completed, usually because another launch " +
          "started or the module was destroyed.",
        null,
        fallbackEligible = false
      )
    }

    if (wasChannelActive) {
      postMessageChannel.emitChannelClosed()
    }

    callback = null
  }

  private fun prepareLaunch(
    providerPackage: String,
    uri: Uri,
    verificationMode: VerificationMode,
    splashScreen: SplashScreenConfig?,
    postMessageSourceOrigin: String?,
    postMessageTargetOrigin: String?,
    postMessageAutoReconnect: Boolean,
    callback: Callback
  ) {
    handler.removeCallbacks(launchTimeoutRunnable)
    handler.removeCallbacks(splashTimeoutRunnable)
    handler.removeCallbacks(connectTimeoutRunnable)
    handler.removeCallbacks(firstNavigationTimeoutRunnable)
    launchVerification.reset()

    this.providerPackage = providerPackage
    this.uri = uri
    this.verificationMode = verificationMode
    this.splashScreen = splashScreen
    this.verificationSatisfied = false
    this.splashResolved = splashScreen == null
    this.splashParams = null
    this.displayMode = null
    this.additionalTrustedOrigins = emptyList()
    postMessageChannel.reset(
      postMessageSourceOrigin,
      postMessageTargetOrigin,
      postMessageAutoReconnect
    )
    this.callback = callback
    this.launchSettled = false
    this.openWithoutSession = false
    this.destroyed = false
    this.timeline = LaunchTimeline()
    this.sawNavigationEvent = false
  }

  /**
   * Handles an `onServiceConnected` that arrives after the launch settled. The
   * only useful case is a reconnect that follows a disconnect which closed an
   * open PostMessage channel; rebuilding the session is what makes the TWA
   * usable again without a relaunch.
   */
  private fun handleServiceConnectedAfterLaunch(client: CustomTabsClient) {
    when {
      postMessageChannel.isRecoveryInProgress() -> Log.i(
        TAG,
        "The Custom Tabs service connected again while a channel recovery is in " +
          "progress; ignoring the duplicate callback."
      )
      postMessageChannel.shouldRecoverSessionAfterDisconnect() -> {
        recoverPostMessageSession(client)
      }
      // A reconnect while a live session already exists is a duplicate
      // callback; unbinding here would tear down the working channel.
      session != null -> Log.i(
        TAG,
        "The Custom Tabs service connected again after the launch settled; " +
          "keeping the active session."
      )
      else -> {
        Log.i(TAG, "The service connected after the launch settled; unbinding.")
        browserConnection.unbind()
      }
    }
  }

  /**
   * Rebuilds the session and requests a fresh PostMessage channel for the page
   * that is already showing. The new session has to re-validate
   * `use_as_origin`; its result drives the channel request, so
   * `onChannelReady` is only emitted once the browser delivers the new port.
   */
  private fun recoverPostMessageSession(client: CustomTabsClient) {
    Log.i(TAG, "Custom Tabs service reconnected; restoring the PostMessage channel.")

    browserConnection.clearSession()
    postMessageChannel.beginRecovery()

    try {
      // warmup() is required before validating a relationship on a fresh
      // session; the result is only a hint and does not gate the recovery.
      val warmed = runCatching { client.warmup(0) }.getOrDefault(false)
      Log.i(TAG, "Custom Tabs warmup requested after reconnect: accepted=$warmed")
      browserConnection.createSession(client, attempt = 1, recovering = true) { newSession ->
        // Recovery stays in progress until the new channel is actually ready,
        // so a disconnect in between is retried on the next reconnect.
        postMessageChannel.submitValidation(newSession)
      }
    } catch (error: Exception) {
      postMessageChannel.recoveryFailed(
        error.message
          ?: "The browser reconnected but the PostMessage channel could not be restored.",
        error
      )
    }
  }

  /**
   * Called when the browser will not provide a session. Custom Tabs can still
   * open the URL without one; a TWA cannot, so it becomes a fallback-eligible
   * launch failure.
   */
  private fun handleSessionUnavailable(recovering: Boolean = false) {
    if (recovering) {
      postMessageChannel.recoveryFailed(
        "The browser reconnected but could not create a session to restore the " +
          "PostMessage channel.",
        null
      )
      return
    }

    if (launchSettled) {
      return
    }

    if (openWithoutSession) {
      Log.i(TAG, "The browser does not provide a session; opening Custom Tabs without one.")
      openCustomTabWithoutSession()
      return
    }

    failLaunch(
      "ERR_TWA_LAUNCH_FAILED",
      "The browser could not create a Custom Tabs session.",
      null,
      fallbackEligible = true
    )
  }

  private fun failConnect(message: String, cause: Throwable?) {
    if (openWithoutSession) {
      Log.w(TAG, "$message Opening Custom Tabs without a browser session.", cause)
      openCustomTabWithoutSession()
      return
    }

    failLaunch("ERR_TWA_LAUNCH_FAILED", message, cause, fallbackEligible = true)
  }

  private fun openCustomTab(currentSession: CustomTabsSession, uri: Uri) {
    val providerPackage = providerPackage ?: run {
      failLaunch(
        "ERR_TWA_FALLBACK_FAILED",
        "The Custom Tabs fallback has no target browser package.",
        null,
        fallbackEligible = false
      )
      return
    }

    if (!canLaunchFromActivity()) {
      failLaunch(
        "ERR_TWA_NO_ACTIVITY",
        "The Activity that requested the launch is no longer available.",
        null,
        fallbackEligible = false
      )
      return
    }

    try {
      val customTabsIntent = CustomTabsIntent.Builder(currentSession).build()
      customTabsIntent.intent.setPackage(providerPackage)
      customTabsIntent.launchUrl(activity, uri)

      timeline.mark("dispatched")
      launchSettled = true
      handler.removeCallbacks(connectTimeoutRunnable)
      Log.i(
        TAG,
        "Custom Tab dispatched to $providerPackage: url=$uri, timeline=${timeline.summary()}"
      )
      callback?.onLaunched()

      if (postMessageChannel.isEnabled()) {
        postMessageChannel.armTimeout()
      }
      handler.postDelayed(firstNavigationTimeoutRunnable, FIRST_NAVIGATION_TIMEOUT_MS)
    } catch (error: Exception) {
      failLaunch(
        "ERR_TWA_FALLBACK_FAILED",
        error.message ?: "The Custom Tabs fallback could not be launched.",
        error,
        fallbackEligible = false
      )
    }
  }

  /**
   * Last-resort Custom Tabs launch that does not need a browser session. It is
   * used when the browser refuses to create a session (or never connects), so
   * that a session problem cannot turn into "the app does nothing". PostMessage
   * is unavailable on this path, which is reported as a channel error.
   */
  private fun openCustomTabWithoutSession() {
    if (launchSettled) {
      return
    }

    val providerPackage = providerPackage
    val targetUri = uri
    if (providerPackage == null || targetUri == null) {
      failLaunch(
        "ERR_TWA_FALLBACK_FAILED",
        "The Custom Tabs fallback has no target browser package.",
        null,
        fallbackEligible = false
      )
      return
    }

    if (!canLaunchFromActivity()) {
      failLaunch(
        "ERR_TWA_NO_ACTIVITY",
        "The Activity that requested the launch is no longer available.",
        null,
        fallbackEligible = false
      )
      return
    }

    try {
      val customTabsIntent = CustomTabsIntent.Builder().build()
      customTabsIntent.intent.setPackage(providerPackage)
      customTabsIntent.launchUrl(activity, targetUri)

      timeline.mark("dispatched")
      launchSettled = true
      handler.removeCallbacks(launchTimeoutRunnable)
      handler.removeCallbacks(connectTimeoutRunnable)
      handler.removeCallbacks(splashTimeoutRunnable)
      browserConnection.unbind()
      browserConnection.clearSession()

      Log.i(
        TAG,
        "Custom Tab (no session) dispatched to $providerPackage: url=$targetUri, " +
          "timeline=${timeline.summary()}"
      )

      if (postMessageChannel.isEnabled()) {
        postMessageChannel.emitChannelError(
          "ERR_TWA_POSTMESSAGE_UNAVAILABLE",
          "The browser could not create a Custom Tabs session, so the PostMessage channel " +
            "is unavailable. The URL was still opened in Custom Tabs.",
          null
        )
      }

      callback?.onLaunched()
      handler.postDelayed(firstNavigationTimeoutRunnable, FIRST_NAVIGATION_TIMEOUT_MS)
    } catch (error: Exception) {
      failLaunch(
        "ERR_TWA_FALLBACK_FAILED",
        error.message ?: "The Custom Tabs fallback could not be launched.",
        error,
        fallbackEligible = false
      )
    }
  }

  private fun prepareSplashScreen(currentSession: CustomTabsSession) {
    val config = splashScreen
    if (config == null) {
      splashResolved = true
      return
    }

    val provider = providerPackage
    if (provider == null || !TwaSplashScreen.areSplashScreensSupported(activity, provider)) {
      Log.i(TAG, "Splash screens are not supported by $provider; launching without one.")
      splashResolved = true
      return
    }

    handler.postDelayed(splashTimeoutRunnable, SPLASH_TIMEOUT_MS)

    TwaSplashScreen.prepare(activity, provider, currentSession, config) { params ->
      handler.removeCallbacks(splashTimeoutRunnable)
      if (launchSettled) {
        return@prepare
      }
      splashParams = params
      splashResolved = true
      maybeLaunch()
    }
  }

  private fun onVerificationSatisfied() {
    if (launchSettled) {
      return
    }
    verificationSatisfied = true
    maybeLaunch()
  }

  /** Launches only after verification passed and splash preparation settled. */
  private fun maybeLaunch() {
    if (launchSettled || !verificationSatisfied || !splashResolved) {
      return
    }
    launchValidated()
  }

  private fun launchValidated() {
    val uri = uri
    val displayMode = displayMode
    val currentSession = session
    val providerPackage = providerPackage

    if (uri == null || displayMode == null || currentSession == null || providerPackage == null) {
      failLaunch(
        "ERR_TWA_LAUNCH_FAILED",
        "The Trusted Web Activity could not be prepared.",
        null,
        fallbackEligible = true
      )
      return
    }

    if (!canLaunchFromActivity()) {
      failLaunch(
        "ERR_TWA_NO_ACTIVITY",
        "The Activity that requested the launch is no longer available.",
        null,
        fallbackEligible = false
      )
      return
    }

    try {
      val builder = TrustedWebActivityIntentBuilder(uri).setDisplayMode(displayMode)
      if (additionalTrustedOrigins.isNotEmpty()) {
        builder.setAdditionalTrustedOrigins(additionalTrustedOrigins)
      }
      splashParams?.let { builder.setSplashScreenParams(it) }

      val intent = builder.build(currentSession)
      // Route the launch to the verified provider instead of the system default.
      intent.intent.setPackage(providerPackage)

      timeline.mark("dispatch")
      Log.i(
        TAG,
        "Dispatching the TWA intent: provider=$providerPackage, url=$uri, " +
          "splash=${splashParams != null}, timeline=${timeline.summary()}"
      )
      intent.launchTrustedWebActivity(activity)

      launchSettled = true
      handler.removeCallbacks(launchTimeoutRunnable)
      handler.removeCallbacks(splashTimeoutRunnable)
      handler.removeCallbacks(connectTimeoutRunnable)

      // The system accepted the intent. That is not proof the page loaded, and
      // it is certainly not proof the page rendered: those arrive (or do not)
      // as separate navigation callbacks.
      Log.i(
        TAG,
        "TWA intent accepted by the system after ${timeline.elapsedMs()}ms. " +
          "Waiting for browser navigation callbacks."
      )
      callback?.onLaunched()

      if (postMessageChannel.isEnabled()) {
        postMessageChannel.armTimeout()
      }
      handler.postDelayed(firstNavigationTimeoutRunnable, FIRST_NAVIGATION_TIMEOUT_MS)
    } catch (error: Exception) {
      Log.e(TAG, "The TWA intent could not be launched.", error)
      failLaunch(
        "ERR_TWA_LAUNCH_FAILED",
        error.message ?: "The Trusted Web Activity could not be launched.",
        error,
        fallbackEligible = true
      )
    }
  }

  /**
   * A finishing or destroyed Activity cannot host a new one. Falling back would
   * fail the same way, so a dead Activity is a configuration failure, not a
   * browser problem.
   */
  private fun canLaunchFromActivity(): Boolean =
    !activity.isFinishing && !activity.isDestroyed

  private fun failLaunch(
    code: String,
    message: String,
    cause: Throwable?,
    fallbackEligible: Boolean
  ) {
    if (launchSettled) {
      return
    }
    launchSettled = true
    handler.removeCallbacks(launchTimeoutRunnable)
    handler.removeCallbacks(splashTimeoutRunnable)
    handler.removeCallbacks(connectTimeoutRunnable)
    postMessageChannel.cancelTimeout()
    handler.removeCallbacks(firstNavigationTimeoutRunnable)
    launchVerification.cancelAllTimeouts()
    browserConnection.unbind()
    browserConnection.clearSession()

    Log.w(TAG, "Launch failed: $code: $message (timeline=${timeline.summary()})", cause)

    // Keep the callback alive: PostMessage validation results may still be
    // delivered after the launch itself has failed, and they must reach JS.
    callback?.onError(code, message, cause, fallbackEligible)
  }

  private companion object {
    // Safety net above the per-origin validation attempts and deadlines.
    const val LAUNCH_TIMEOUT_MS = 45_000L

    // Custom Tabs can open without a session, so do not wait for the full
    // launch timeout before falling back to a session-less launch.
    const val CUSTOM_TABS_CONNECT_TIMEOUT_MS = 15_000L

    // The splash screen is optional; never let it block an otherwise verified
    // launch.
    const val SPLASH_TIMEOUT_MS = 10_000L

    // Diagnostic only: report that the browser never reported a navigation.
    const val FIRST_NAVIGATION_TIMEOUT_MS = 12_000L
  }
}
