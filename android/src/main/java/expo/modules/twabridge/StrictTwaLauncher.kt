package expo.modules.twabridge

import android.app.Activity
import android.content.ComponentName
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.browser.customtabs.CustomTabsCallback
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.browser.customtabs.CustomTabsService
import androidx.browser.customtabs.CustomTabsServiceConnection
import androidx.browser.customtabs.CustomTabsSession
import androidx.browser.trusted.TrustedWebActivityDisplayMode
import androidx.browser.trusted.TrustedWebActivityIntentBuilder

/**
 * Single owner of the CustomTabsClient/CustomTabsSession used for both the TWA
 * launch, the Custom Tabs fallback launch and the optional PostMessage
 * channel.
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

  /**
   * The Custom Tabs service is bound through the Application context, not the
   * Activity: the connection has to outlive Activity recreation, and unbinding
   * through a destroyed Activity leaks the service connection.
   */
  private val appContext = activity.applicationContext

  private var connection: CustomTabsServiceConnection? = null
  private var session: CustomTabsSession? = null

  private var providerPackage: String? = null
  private var uri: Uri? = null
  private var displayMode: TrustedWebActivityDisplayMode? = null
  private var additionalTrustedOrigins: List<String> = emptyList()
  private var verificationMode: VerificationMode = VerificationMode.PERMISSIVE
  private var splashScreen: SplashScreenConfig? = null
  private var verificationSatisfied = false
  private var splashResolved = false
  private var splashParams: Bundle? = null

  private var postMessageSourceOrigin: String? = null
  private var postMessageTargetOrigin: String? = null
  private var postMessageAutoReconnect = false
  private var postMessageValidationComplete = false
  private var postMessageValidated = false
  private var navigationFinished = false
  private var channelRequested = false
  private var channelReady = false
  private var channelErrorEmitted = false
  private var channelClosedEmitted = false

  /**
   * Set when a service disconnect interrupts a channel that was already open,
   * so the next `onServiceConnected` can rebuild the session instead of being
   * discarded.
   */
  private var pendingServiceRecovery = false
  private var sessionRecoveryInProgress = false
  private var destroyed = false

  /**
   * Monotonic id for the session callback. A disconnect bumps it so callbacks
   * queued by the dead session cannot resurrect channel state for the next one.
   */
  private var sessionGeneration = 0

  private var pendingLaunchOrigins: MutableSet<String> = mutableSetOf()
  private var launchValidationAttempts: MutableMap<String, Int> = mutableMapOf()
  private var launchValidationTimeouts: MutableMap<String, Runnable> = mutableMapOf()
  private var callback: Callback? = null
  private var launchSettled = false
  private var openWithoutSession = false
  private var timeline = LaunchTimeline()
  private var sawNavigationEvent = false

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

  private val channelTimeoutRunnable = Runnable {
    emitChannelError(
      "ERR_TWA_POSTMESSAGE_TIMEOUT",
      "The PostMessage channel was not ready within ${CHANNEL_TIMEOUT_MS / 1000} seconds. " +
        "Check that the origin has the use_as_origin Digital Asset Links relation, the " +
        "PostMessageService is declared, and Chrome 115+ is used.",
      null
    )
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

  /**
   * Builds the callback for one browser session. The generation lets a stale
   * session's queued callbacks be ignored after a disconnect or a replaced
   * session, so they cannot flip the channel state of the live one.
   */
  private fun createSessionCallback(generation: Int): CustomTabsCallback =
    object : CustomTabsCallback() {
      private fun isCurrent(): Boolean = generation == sessionGeneration

      override fun onRelationshipValidationResult(
        relation: Int,
        requestedOrigin: Uri,
        result: Boolean,
        extras: Bundle?
      ) {
        if (!isCurrent()) return
        val origin = originOf(requestedOrigin) ?: return

        when (relation) {
          CustomTabsService.RELATION_HANDLE_ALL_URLS -> handleLaunchValidation(origin, result)
          CustomTabsService.RELATION_USE_AS_ORIGIN -> handlePostMessageValidation(origin, result)
        }
      }

      override fun onNavigationEvent(navigationEvent: Int, extras: Bundle?) {
        if (!isCurrent()) return
        val signal = NavigationSignal.fromNavigationEvent(navigationEvent) ?: return

        if (!sawNavigationEvent) {
          sawNavigationEvent = true
          handler.removeCallbacks(firstNavigationTimeoutRunnable)
        }

        timeline.mark(signal.value)
        Log.i(TAG, "Navigation event: ${signal.value} (${timeline.summary()})")
        callback?.onNavigationEvent(signal)

        if (signal == NavigationSignal.FINISHED) {
          navigationFinished = true
          if (shouldReconnectChannel()) {
            reconnectPostMessageChannel()
          } else {
            maybeRequestPostMessageChannel()
          }
        }
      }

      override fun onMessageChannelReady(extras: Bundle?) {
        if (!isCurrent()) return
        if (
          !isPostMessageEnabled() ||
          !channelRequested ||
          channelReady ||
          channelClosedEmitted ||
          channelErrorEmitted
        ) {
          return
        }

        handler.removeCallbacks(channelTimeoutRunnable)
        channelReady = true
        sessionRecoveryInProgress = false
        Log.i(TAG, "PostMessage channel ready.")
        callback?.onChannelReady()
      }

      override fun onPostMessage(message: String, extras: Bundle?) {
        if (!isCurrent()) return
        if (!isPostMessageEnabled() || !channelReady || channelClosedEmitted) {
          return
        }

        Log.i(TAG, "PostMessage received (${message.length} chars).")
        callback?.onMessage(message)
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

    pendingLaunchOrigins.add(mainOrigin)
    pendingLaunchOrigins.addAll(additionalTrustedOrigins)

    connect(providerPackage) { newSession ->
      prepareSplashScreen(newSession)

      if (VerificationPolicy.requiresPreLaunchVerification(verificationMode)) {
        for (origin in pendingLaunchOrigins.toList()) {
          launchValidationAttempts[origin] = 1
          submitLaunchValidation(origin, newSession)
        }
        submitPostMessageValidation(newSession)
      } else {
        // Permissive: launch the real TWA intent without our pre-check gate.
        // Chrome still verifies the origin itself when it handles the intent,
        // and this launch is never reported as verified.
        submitPostMessageValidation(newSession)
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

    connect(providerPackage) { newSession ->
      handler.removeCallbacks(connectTimeoutRunnable)
      submitPostMessageValidation(newSession)
      openCustomTab(newSession, uri)
    }
  }

  /**
   * Sends a message to the web page through the existing session.
   *
   * Returns the browser result code, or null when the channel is not ready.
   */
  fun postMessage(message: String): Int? {
    if (!channelReady || channelClosedEmitted) {
      return null
    }
    val currentSession = session ?: return null
    return currentSession.postMessage(message, null)
  }

  fun isPostMessageReady(): Boolean = channelReady && !channelClosedEmitted

  /**
   * Releases the browser connection.
   *
   * A launch that has not settled yet is rejected instead of being abandoned.
   * Every `launch()` call owns a Promise, and silently dropping it leaves the
   * caller's `await` pending forever. This is what a second tap used to do to
   * the first one.
   */
  fun destroy() {
    val wasChannelActive = isPostMessageEnabled() && (channelReady || channelRequested)
    val wasPending = !launchSettled

    destroyed = true
    pendingServiceRecovery = false
    sessionRecoveryInProgress = false
    sessionGeneration += 1
    launchSettled = true
    handler.removeCallbacks(launchTimeoutRunnable)
    handler.removeCallbacks(splashTimeoutRunnable)
    handler.removeCallbacks(connectTimeoutRunnable)
    handler.removeCallbacks(channelTimeoutRunnable)
    handler.removeCallbacks(firstNavigationTimeoutRunnable)
    cancelAllLaunchValidationTimeouts()
    unbind()
    session = null
    channelReady = false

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
      emitChannelClosed()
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
    handler.removeCallbacks(channelTimeoutRunnable)
    handler.removeCallbacks(firstNavigationTimeoutRunnable)
    cancelAllLaunchValidationTimeouts()

    this.providerPackage = providerPackage
    this.uri = uri
    this.verificationMode = verificationMode
    this.splashScreen = splashScreen
    this.verificationSatisfied = false
    this.splashResolved = splashScreen == null
    this.splashParams = null
    this.displayMode = null
    this.additionalTrustedOrigins = emptyList()
    this.postMessageSourceOrigin = postMessageSourceOrigin
    this.postMessageTargetOrigin = postMessageTargetOrigin
    this.postMessageAutoReconnect = postMessageAutoReconnect
    this.callback = callback
    this.pendingLaunchOrigins = mutableSetOf()
    this.launchValidationAttempts = mutableMapOf()
    this.launchValidationTimeouts = mutableMapOf()
    this.launchSettled = false
    this.openWithoutSession = false
    this.navigationFinished = false
    this.channelRequested = false
    this.channelReady = false
    this.channelErrorEmitted = false
    this.channelClosedEmitted = false
    this.postMessageValidationComplete = false
    this.postMessageValidated = false
    this.pendingServiceRecovery = false
    this.sessionRecoveryInProgress = false
    this.destroyed = false
    this.timeline = LaunchTimeline()
    this.sawNavigationEvent = false
  }

  /**
   * Binds the browser's Custom Tabs service and hands a ready session to
   * [onSession]. Bind, warmup and session creation failures reject the launch
   * as fallback-eligible browser problems.
   *
   * The binding deliberately preserves process priority. The browser is about
   * to be launched, and `bindCustomTabsService` sets `BIND_WAIVE_PRIORITY`,
   * which tells the OS this binding does not keep the browser process
   * important. On memory-aggressive devices the browser can then be reclaimed
   * between the bind and the intent dispatch, which shows up as a TWA window
   * that opens and never paints. `bindCustomTabsServicePreservePriority` is the
   * same call without that flag, and is what android-browser-helper's own
   * `TwaLauncher` uses for exactly this reason.
   */
  private fun connect(providerPackage: String, onSession: (CustomTabsSession) -> Unit) {
    val serviceConnection = object : CustomTabsServiceConnection() {
      override fun onCustomTabsServiceConnected(name: ComponentName, client: CustomTabsClient) {
        timeline.mark("connected")
        Log.i(
          TAG,
          "Custom Tabs service connected: component=${name.flattenToShortString()}, " +
            "elapsed=${timeline.elapsedMs()}ms"
        )

        if (launchSettled) {
          handleServiceConnectedAfterLaunch(client)
          return
        }

        try {
          // warmup() is only a performance hint and browsers are allowed to
          // reject it, so a false result must not abort the launch. It is
          // requested before the session and any validateRelationship call:
          // Chrome requires warmup to have been called before validating a
          // relationship, and validating too early is a plausible source of a
          // spurious first cold-start negative.
          val warmed = runCatching { client.warmup(0) }.getOrDefault(false)
          timeline.mark("warmup")
          Log.i(TAG, "Custom Tabs warmup requested: accepted=$warmed")
          createSession(client, attempt = 1, onSession = onSession)
        } catch (error: Exception) {
          failConnect(
            error.message ?: "The Trusted Web Activity could not be prepared.",
            error
          )
        }
      }

      override fun onServiceDisconnected(name: ComponentName) {
        Log.w(TAG, "Custom Tabs service disconnected: component=${name.flattenToShortString()}")
        timeline.mark("disconnected")

        // The dead session's queued callbacks must not touch the state of the
        // session created after a reconnect.
        sessionGeneration += 1

        if (!launchSettled) {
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
          return
        }

        val channelWasReady = channelReady
        val recoveryWasInProgress = sessionRecoveryInProgress
        session = null
        channelReady = false
        // A disconnect during recovery cancels that attempt. Its pending retry
        // must not create a session on the dead client, but the intent is kept
        // so the next reconnect can try again.
        sessionRecoveryInProgress = false
        callback?.onServiceDisconnected()
        emitChannelClosed()

        // Only an already-open channel (or a recovery that was interrupted
        // before it became ready) is worth rebuilding: the initial request
        // belongs to the launch path, and a terminal error must not be retried.
        pendingServiceRecovery =
          (channelWasReady || recoveryWasInProgress) && !channelErrorEmitted
        if (pendingServiceRecovery) {
          Log.i(
            TAG,
            "The PostMessage channel was interrupted by the disconnect; it will be " +
              "restored if the Custom Tabs service reconnects."
          )
        }
      }
    }

    connection = serviceConnection

    val bound = try {
      CustomTabsClient.bindCustomTabsServicePreservePriority(
        appContext,
        providerPackage,
        serviceConnection
      )
    } catch (error: Exception) {
      failConnect(
        error.message ?: "Could not bind to the browser's Custom Tabs service.",
        error
      )
      return
    }

    Log.i(
      TAG,
      "Bound to the $providerPackage Custom Tabs service: accepted=$bound (priority preserved)"
    )

    if (!bound) {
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
  }

  /**
   * Handles an `onServiceConnected` that arrives after the launch settled. The
   * only useful case is a reconnect that follows a disconnect which closed an
   * open PostMessage channel; rebuilding the session is what makes the TWA
   * usable again without a relaunch.
   */
  private fun handleServiceConnectedAfterLaunch(client: CustomTabsClient) {
    when {
      sessionRecoveryInProgress -> Log.i(
        TAG,
        "The Custom Tabs service connected again while a channel recovery is in " +
          "progress; ignoring the duplicate callback."
      )
      shouldRecoverSessionAfterDisconnect() -> {
        pendingServiceRecovery = false
        sessionRecoveryInProgress = true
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
        unbind()
      }
    }
  }

  private fun shouldRecoverSessionAfterDisconnect(): Boolean =
    PostMessageServiceRecoveryPolicy.shouldRecover(
      PostMessageServiceRecoveryState(
        channelInterrupted = pendingServiceRecovery,
        launchSettled = launchSettled,
        postMessageEnabled = isPostMessageEnabled(),
        channelErrored = channelErrorEmitted,
        callbackAvailable = callback != null,
        destroyed = destroyed
      )
    )

  /**
   * Rebuilds the session and requests a fresh PostMessage channel for the page
   * that is already showing. The new session has to re-validate
   * `use_as_origin`; its result drives the channel request through
   * [maybeRequestPostMessageChannel], so `onChannelReady` is only emitted once
   * the browser delivers the new port.
   */
  private fun recoverPostMessageSession(client: CustomTabsClient) {
    Log.i(TAG, "Custom Tabs service reconnected; restoring the PostMessage channel.")

    resetChannelForRecovery()
    handler.postDelayed(channelTimeoutRunnable, CHANNEL_TIMEOUT_MS)

    try {
      // warmup() is required before validating a relationship on a fresh
      // session; the result is only a hint and does not gate the recovery.
      val warmed = runCatching { client.warmup(0) }.getOrDefault(false)
      Log.i(TAG, "Custom Tabs warmup requested after reconnect: accepted=$warmed")
      createSession(client, attempt = 1, recovering = true) { newSession ->
        // Recovery stays in progress until the new channel is actually ready,
        // so a disconnect in between is retried on the next reconnect.
        submitPostMessageValidation(newSession)
      }
    } catch (error: Exception) {
      sessionRecoveryInProgress = false
      emitChannelError(
        "ERR_TWA_POSTMESSAGE_UNAVAILABLE",
        error.message
          ?: "The browser reconnected but the PostMessage channel could not be restored.",
        error
      )
    }
  }

  /**
   * Clears the channel state that belonged to the disconnected session while
   * keeping the page-level facts (`navigationFinished`, the verified origins).
   * `channelClosedEmitted` is reset silently: the app already saw
   * `onChannelClosed` when the service disconnected.
   */
  private fun resetChannelForRecovery() {
    handler.removeCallbacks(channelTimeoutRunnable)
    session = null
    channelReady = false
    channelRequested = false
    channelClosedEmitted = false
    postMessageValidationComplete = false
    postMessageValidated = false
  }

  /**
   * Creates the browser session, retrying a transient `null` result. Some
   * browsers (observed on SDK 35/36 devices) return `null` from `newSession`
   * intermittently, especially right after a process restart, even though a
   * retry succeeds.
   */
  private fun createSession(
    client: CustomTabsClient,
    attempt: Int,
    recovering: Boolean = false,
    onSession: (CustomTabsSession) -> Unit
  ) {
    if (destroyed) {
      unbind()
      return
    }
    if (recovering) {
      if (!sessionRecoveryInProgress) {
        // A disconnect replaced this attempt. Keep the binding so the next
        // onServiceConnected can start a fresh one.
        Log.i(TAG, "Discarding a stale session recovery attempt.")
        return
      }
    } else if (launchSettled) {
      unbind()
      return
    }

    val newSession = requestSession(client)
    if (newSession != null) {
      session = newSession
      timeline.mark("session")
      Log.i(
        TAG,
        "Custom Tabs session created after $attempt attempt(s), " +
          "elapsed=${timeline.elapsedMs()}ms"
      )
      onSession(newSession)
      return
    }

    if (attempt >= SESSION_MAX_ATTEMPTS) {
      Log.w(
        TAG,
        "The browser returned a null Custom Tabs session after $attempt attempts."
      )
      handleSessionUnavailable(recovering)
      return
    }

    Log.i(
      TAG,
      "The browser returned a null Custom Tabs session; retrying " +
        "(${attempt + 1}/$SESSION_MAX_ATTEMPTS)."
    )
    handler.postDelayed(
      {
        if (!destroyed) {
          if (recovering) {
            if (sessionRecoveryInProgress) {
              createSession(client, attempt + 1, recovering, onSession)
            }
          } else if (!launchSettled) {
            createSession(client, attempt + 1, recovering, onSession)
          }
        }
      },
      SESSION_RETRY_DELAY_MS
    )
  }

  /**
   * Requests a session through the current API first and falls back to the
   * legacy overload when the browser (or an older androidx.browser) does not
   * support it.
   */
  private fun requestSession(client: CustomTabsClient): CustomTabsSession? {
    val generation = ++sessionGeneration
    val callback = createSessionCallback(generation)

    val modern = runCatching { client.newSession(callback, SESSION_ID) }
    modern.getOrNull()?.let { return it }

    return runCatching { client.newSession(callback) }.getOrNull()
  }

  /**
   * Called when the browser will not provide a session. Custom Tabs can still
   * open the URL without one; a TWA cannot, so it becomes a fallback-eligible
   * launch failure.
   */
  private fun handleSessionUnavailable(recovering: Boolean = false) {
    if (recovering) {
      sessionRecoveryInProgress = false
      emitChannelError(
        "ERR_TWA_POSTMESSAGE_UNAVAILABLE",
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

      if (isPostMessageEnabled()) {
        handler.postDelayed(channelTimeoutRunnable, CHANNEL_TIMEOUT_MS)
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
      unbind()
      session = null

      Log.i(
        TAG,
        "Custom Tab (no session) dispatched to $providerPackage: url=$targetUri, " +
          "timeline=${timeline.summary()}"
      )

      if (isPostMessageEnabled()) {
        emitChannelError(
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

  private fun submitPostMessageValidation(currentSession: CustomTabsSession) {
    if (!isPostMessageEnabled()) {
      return
    }
    val sourceOrigin = postMessageSourceOrigin ?: return
    val submitted = currentSession.validateRelationship(
      CustomTabsService.RELATION_USE_AS_ORIGIN,
      Uri.parse(sourceOrigin),
      null
    )
    if (!submitted) {
      emitChannelError(
        "ERR_TWA_POSTMESSAGE_UNAVAILABLE",
        "The browser rejected PostMessage origin validation for $sourceOrigin.",
        null
      )
    }
  }

  private fun handleLaunchValidation(origin: String, validated: Boolean) {
    if (launchSettled || !pendingLaunchOrigins.contains(origin)) {
      return
    }

    cancelLaunchValidationTimeout(origin)
    Log.i(TAG, "Digital Asset Links result for $origin: validated=$validated")

    val decision = VerificationPolicy.onResult(
      mode = verificationMode,
      validated = validated,
      attempt = launchValidationAttempts[origin] ?: 1,
      maxAttempts = VALIDATION_MAX_ATTEMPTS,
      failureCode = "ERR_TWA_VERIFICATION_FAILED",
      failureMessage = "Digital Asset Links verification failed for $origin. Serve " +
        "$origin/.well-known/assetlinks.json with this app's package name and " +
        "signing certificate SHA-256 for the " +
        "delegate_permission/common.handle_all_urls relation."
    )

    applyLaunchValidationDecision(origin, decision)
  }

  private fun submitLaunchValidation(origin: String, currentSession: CustomTabsSession) {
    if (launchSettled || !pendingLaunchOrigins.contains(origin)) {
      return
    }

    val submitted = currentSession.validateRelationship(
      CustomTabsService.RELATION_HANDLE_ALL_URLS,
      Uri.parse(origin),
      null
    )
    if (!submitted) {
      onLaunchValidationFailure(
        origin,
        "ERR_TWA_VERIFICATION_UNAVAILABLE",
        "The browser rejected the Digital Asset Links verification request for $origin."
      )
      return
    }

    armLaunchValidationTimeout(origin)
  }

  /**
   * Each attempt gets its own deadline so a browser that never answers still
   * consumes an attempt and is retried, instead of failing the launch without
   * exhausting [VALIDATION_MAX_ATTEMPTS].
   */
  private fun armLaunchValidationTimeout(origin: String) {
    cancelLaunchValidationTimeout(origin)

    val timeout = Runnable {
      launchValidationTimeouts.remove(origin)
      if (launchSettled || !pendingLaunchOrigins.contains(origin)) {
        return@Runnable
      }
      Log.i(TAG, "Digital Asset Links verification timed out for $origin.")
      onLaunchValidationFailure(
        origin,
        "ERR_TWA_VERIFICATION_TIMEOUT",
        "Digital Asset Links verification timed out for $origin. The browser did not " +
          "respond within ${VALIDATION_ATTEMPT_TIMEOUT_MS / 1000} seconds."
      )
    }

    launchValidationTimeouts[origin] = timeout
    handler.postDelayed(timeout, VALIDATION_ATTEMPT_TIMEOUT_MS)
  }

  private fun cancelLaunchValidationTimeout(origin: String) {
    launchValidationTimeouts.remove(origin)?.let { handler.removeCallbacks(it) }
  }

  private fun cancelAllLaunchValidationTimeouts() {
    launchValidationTimeouts.values.forEach { handler.removeCallbacks(it) }
    launchValidationTimeouts.clear()
  }

  /**
   * A Digital Asset Links result can be `false` on the first cold request even
   * when the origin serves a valid `assetlinks.json` (for example the first
   * launch right after install); a later request usually succeeds. Retry the
   * validation a few times before reporting the failure. Permissive mode never
   * blocks on this.
   */
  private fun onLaunchValidationFailure(origin: String, code: String, message: String) {
    if (launchSettled || !pendingLaunchOrigins.contains(origin)) {
      return
    }

    val decision = VerificationPolicy.onResult(
      mode = verificationMode,
      validated = false,
      attempt = launchValidationAttempts[origin] ?: 1,
      maxAttempts = VALIDATION_MAX_ATTEMPTS,
      failureCode = code,
      failureMessage = message
    )

    applyLaunchValidationDecision(origin, decision)
  }

  private fun applyLaunchValidationDecision(
    origin: String,
    decision: VerificationDecision
  ) {
    when (decision) {
      VerificationDecision.Retry -> {
        cancelLaunchValidationTimeout(origin)
        val attempts = launchValidationAttempts[origin] ?: 1
        launchValidationAttempts[origin] = attempts + 1
        Log.i(
          TAG,
          "Retrying Digital Asset Links verification for $origin " +
            "(${attempts + 1}/$VALIDATION_MAX_ATTEMPTS)."
        )
        handler.postDelayed(
          {
            val currentSession = session
            if (currentSession == null) {
              failLaunch(
                "ERR_TWA_VERIFICATION_UNAVAILABLE",
                "The browser disconnected before Digital Asset Links verification for $origin " +
                  "completed.",
                null,
                fallbackEligible = false
              )
            } else {
              submitLaunchValidation(origin, currentSession)
            }
          },
          VALIDATION_RETRY_DELAY_MS
        )
      }
      VerificationDecision.Verified -> {
        cancelLaunchValidationTimeout(origin)
        pendingLaunchOrigins.remove(origin)
        launchValidationAttempts.remove(origin)
        if (pendingLaunchOrigins.isEmpty()) {
          onVerificationSatisfied()
        }
      }
      VerificationDecision.ProceedUnverified -> {
        cancelLaunchValidationTimeout(origin)
        pendingLaunchOrigins.remove(origin)
        launchValidationAttempts.remove(origin)
        onVerificationSatisfied()
      }
      is VerificationDecision.Reject -> {
        cancelLaunchValidationTimeout(origin)
        pendingLaunchOrigins.remove(origin)
        launchValidationAttempts.remove(origin)
        failLaunch(decision.code, decision.message, null, fallbackEligible = false)
      }
    }
  }

  private fun handlePostMessageValidation(origin: String, validated: Boolean) {
    val sourceOrigin = postMessageSourceOrigin ?: return
    if (!origin.equals(sourceOrigin, ignoreCase = true) || postMessageValidationComplete) {
      return
    }

    postMessageValidationComplete = true
    postMessageValidated = validated
    Log.i(TAG, "PostMessage use_as_origin result for $origin: validated=$validated")

    if (!validated) {
      emitChannelError(
        "ERR_TWA_POSTMESSAGE_VERIFICATION_FAILED",
        "Digital Asset Links verification failed for $origin with the " +
          "delegate_permission/common.use_as_origin relation required by PostMessage.",
        null
      )
      return
    }

    maybeRequestPostMessageChannel()
  }

  /**
   * Returns whether the finished navigation should re-open a channel that the
   * browser closed on a previous document.
   *
   * Chrome closes the channel whenever the page commits a cross-document
   * navigation and expects the client to request a new one for the new
   * document. Only re-request when the channel was previously open and no
   * terminal failure was reported, so a rejected channel is never retried and
   * a healthy channel is never torn down by an unrelated navigation event.
   */
  private fun shouldReconnectChannel(): Boolean =
    PostMessageReconnectPolicy.shouldReconnect(
      PostMessageChannelState(
        autoReconnect = postMessageAutoReconnect,
        launchSettled = launchSettled,
        postMessageEnabled = isPostMessageEnabled(),
        validated = postMessageValidated,
        channelReady = channelReady,
        channelErrored = channelErrorEmitted
      )
    )

  /**
   * Re-requests the PostMessage channel for the document loaded by the
   * navigation that just finished.
   *
   * The browser discards the old port on the new document, so the page gets a
   * fresh `MessagePort` and a new `onChannelReady`. `onChannelClosed` is
   * emitted first so apps can observe the gap instead of writing into a dead
   * channel.
   */
  private fun reconnectPostMessageChannel() {
    if (!shouldReconnectChannel()) {
      maybeRequestPostMessageChannel()
      return
    }

    val currentSession = session ?: return
    val sourceOrigin = postMessageSourceOrigin ?: return
    val targetOrigin = postMessageTargetOrigin ?: return

    Log.i(TAG, "PostMessage channel closed by navigation; reconnecting.")

    // Report the old channel as closed, then re-arm the latches so the new
    // channel can become ready. This is not a terminal state: the flags below
    // are cleared again so `onMessageChannelReady` is accepted for the new
    // document.
    emitChannelClosed()
    channelReady = false
    channelRequested = false
    channelClosedEmitted = false

    handler.removeCallbacks(channelTimeoutRunnable)
    handler.postDelayed(channelTimeoutRunnable, CHANNEL_TIMEOUT_MS)

    channelRequested = true

    val accepted = try {
      currentSession.requestPostMessageChannel(
        Uri.parse(sourceOrigin),
        Uri.parse(targetOrigin),
        Bundle()
      )
    } catch (error: Exception) {
      emitChannelError(
        "ERR_TWA_POSTMESSAGE_UNAVAILABLE",
        error.message ?: "The browser rejected the PostMessage channel request.",
        error
      )
      return
    }

    if (!accepted) {
      emitChannelError(
        "ERR_TWA_POSTMESSAGE_UNAVAILABLE",
        "The browser rejected the PostMessage channel request while reconnecting. " +
          "Ensure androidx.browser.customtabs.PostMessageService is declared and the browser " +
          "supports TWA PostMessage (Chrome 115+).",
        null
      )
      return
    }

    Log.i(TAG, "Re-requested PostMessage channel: source=$sourceOrigin target=$targetOrigin")
  }

  private fun maybeRequestPostMessageChannel() {
    if (
      !launchSettled ||
      channelRequested ||
      channelReady ||
      channelErrorEmitted ||
      channelClosedEmitted
    ) {
      return
    }
    if (!isPostMessageEnabled() || !postMessageValidated || !navigationFinished) {
      return
    }

    val currentSession = session ?: return
    val sourceOrigin = postMessageSourceOrigin ?: return
    val targetOrigin = postMessageTargetOrigin ?: return

    channelRequested = true

    val accepted = try {
      currentSession.requestPostMessageChannel(
        Uri.parse(sourceOrigin),
        Uri.parse(targetOrigin),
        Bundle()
      )
    } catch (error: Exception) {
      emitChannelError(
        "ERR_TWA_POSTMESSAGE_UNAVAILABLE",
        error.message ?: "The browser rejected the PostMessage channel request.",
        error
      )
      return
    }

    if (!accepted) {
      emitChannelError(
        "ERR_TWA_POSTMESSAGE_UNAVAILABLE",
        "The browser rejected the PostMessage channel request. Ensure " +
          "androidx.browser.customtabs.PostMessageService is declared and the browser " +
          "supports TWA PostMessage (Chrome 115+).",
        null
      )
      return
    }

    Log.i(TAG, "Requested PostMessage channel: source=$sourceOrigin target=$targetOrigin")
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

      if (isPostMessageEnabled()) {
        handler.postDelayed(channelTimeoutRunnable, CHANNEL_TIMEOUT_MS)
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

  private fun isPostMessageEnabled(): Boolean =
    postMessageSourceOrigin != null && postMessageTargetOrigin != null

  private fun emitChannelError(code: String, message: String, cause: Throwable?) {
    if (channelErrorEmitted || channelClosedEmitted) {
      return
    }
    channelErrorEmitted = true
    sessionRecoveryInProgress = false
    handler.removeCallbacks(channelTimeoutRunnable)
    Log.w(TAG, "$code: $message", cause)
    callback?.onChannelError(code, message)
  }

  private fun emitChannelClosed() {
    // Any close path invalidates the pending readiness deadline, even when no
    // channel event has to be reported.
    handler.removeCallbacks(channelTimeoutRunnable)
    if (channelClosedEmitted || channelErrorEmitted) {
      return
    }
    if (!channelReady && !channelRequested) {
      return
    }
    channelClosedEmitted = true
    Log.i(TAG, "PostMessage channel closed.")
    callback?.onChannelClosed()
  }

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
    handler.removeCallbacks(channelTimeoutRunnable)
    handler.removeCallbacks(firstNavigationTimeoutRunnable)
    cancelAllLaunchValidationTimeouts()
    unbind()
    session = null

    Log.w(TAG, "Launch failed: $code: $message (timeline=${timeline.summary()})", cause)

    // Keep the callback alive: PostMessage validation results may still be
    // delivered after the launch itself has failed, and they must reach JS.
    callback?.onError(code, message, cause, fallbackEligible)
  }

  private fun unbind() {
    val currentConnection = connection ?: return
    connection = null
    try {
      appContext.unbindService(currentConnection)
    } catch (_: IllegalArgumentException) {
      // The service was already unbound.
    }
  }

  private companion object {
    // Safety net above VALIDATION_MAX_ATTEMPTS * VALIDATION_ATTEMPT_TIMEOUT_MS
    // plus the retry delays.
    const val LAUNCH_TIMEOUT_MS = 45_000L
    const val VALIDATION_MAX_ATTEMPTS = 3
    const val VALIDATION_RETRY_DELAY_MS = 1_500L
    const val VALIDATION_ATTEMPT_TIMEOUT_MS = 10_000L
    const val CHANNEL_TIMEOUT_MS = 25_000L

    // The same stable id used by android-browser-helper's TwaLauncher, so the
    // browser can restore session state across launches/process restarts.
    const val SESSION_ID = 96375
    const val SESSION_MAX_ATTEMPTS = 3
    const val SESSION_RETRY_DELAY_MS = 300L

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
