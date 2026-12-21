# Changelog

## 0.1.8 (2026-12-21)

- Reuse the live browser session when recovering the PostMessage channel after
  a disconnect or failure instead of creating a replacement session that is not
  attached to the existing TWA tab.
- Retry early PostMessage sends that the browser rejects with
  `RESULT_FAILURE_MESSAGING_ERROR` (`-3`) on the main looper with delays of 40,
  80, 160, 320 and 640 ms instead of tearing down a usable channel. Exhausted
  retries invalidate the channel and schedule bounded recovery.
- Recover a navigation that reports `NAVIGATION_STARTED` without
  `NAVIGATION_FINISHED` after a 2-second fallback, and reopen the channel if the
  real completion arrives later.
- Announce an accepted PostMessage channel request as ready after a 250 ms
  fallback when Chrome does not deliver `onMessageChannelReady`, accept page
  messages before that callback as readiness, and only reset the bounded
  recovery budget on a real browser callback or a successful send.
- Retry `use_as_origin` PostMessage validation up to three times on negative
  results and synchronously rejected requests instead of failing on the first
  attempt, matching `handle_all_urls`.
- Defer PostMessage recovery while the screen is off or the device is locked so
  sleeping sessions do not consume the automatic retry budget, and resume the
  deferred recovery when the device unlocks even when the wrapper Activity is
  behind the TWA and never receives a foreground callback.
- Reset the recovery budget when a later navigation revisits the configured app
  origin after a foreign-origin page, so returning to the app reconnects.
- Avoid stale PostMessage sessions across app process restarts. Chrome keeps an
  old `PostMessageServiceConnection` when a fixed session id is reused, and its
  callback binder died with the previous process; create an id-less session
  first and fall back to a unique positive random incrementing id instead of the
  fixed `96375`.
- Do not spend the bounded recovery budget when a navigation finishes while a
  Custom Tabs service/session recovery is already in progress.
- Wait for a live, non-finishing Activity (polling on the main looper for up to
  2 seconds) before dispatching the TWA intent, so launching during Activity
  recreation no longer fails with `ERR_TWA_NO_ACTIVITY` without adding delay to
  cold starts.

## 0.1.7 (2026-12-20)

- Fix the Android Kotlin compilation failure in 0.1.6. The new PostMessage and
  reconnect collaborator files referenced a missing `PostMessageHealthIssue`
  enum and were not wired into `TwaPostMessageChannel`,
  `TwaBrowserConnection`, `TwaServiceReconnectCoordinator` or
  `StrictTwaLauncher`; the module now compiles cleanly again.
- Complete the PostMessage state machine with bounded initialization deadlines
  (8 s for origin validation and channel initialization, 12 s recovery
  watchdog), stale `MessagePort` detection on send/receive, and at most three
  automatic recovery attempts before reporting
  `ERR_TWA_POSTMESSAGE_UNAVAILABLE`.
- Add bounded exponential Custom Tabs service reconnection after a post-launch
  disconnect (500 ms to 8 s, five attempts, 8 s connect timeout). Exhausting
  the reconnect budget reports one channel error and stops binding; reconnects
  and foreground health checks restore missing or invalidated sessions without
  duplicating requests, restart a recovery whose session disappeared, and keep
  binding deaths inside the same bounded reconnect cycle. Destroying the
  channel now cancels deadlines and suppresses late browser callbacks.
- Align the Android library `version` / `versionName` with the npm package
  version and correct two reconnect test assertions that compared the original
  session's request count against zero instead of its initial open request.

## 0.1.5 (2026-12-19)

- Rework the Android TWA and Custom Tabs lifecycle to be event-driven, removing
  arbitrary lifecycle timeouts while keeping bounded verification retries.
- Make PostMessage recovery resilient: failed validation can retry on later
  navigation, foreground resume or service reconnect; successful validation
  requests the channel once launch settles; failed or closed channels no longer
  leave the session permanently unusable.
- Keep the Custom Tabs binding across transient disconnects, retry a dead
  binding once, and recover disconnected bindings when the app returns to the
  foreground.
- Ignore stale service, session, navigation, verification and splash callbacks,
  and avoid duplicate sessions or channels from repeated lifecycle events.
- Destroy superseded launchers before fallback or a new launch.
- Remove `first-navigation-timeout`, `ERR_TWA_VERIFICATION_TIMEOUT` and
  `ERR_TWA_POSTMESSAGE_TIMEOUT` from the public types and docs.

## 0.1.4 (2026-12-10)

- Recover the PostMessage channel when Android reconnects the Custom Tabs
  service after a post-launch disconnect. The module creates a fresh session,
  re-validates `use_as_origin`, and emits `onChannelReady` again once the new
  port is delivered, instead of leaving the running TWA without a native
  channel. Callbacks from the dead session are ignored, and a terminal channel
  failure is still never retried.

## 0.1.3 (2026-12-07)

- Add `postMessage.autoReconnect`. When enabled, the PostMessage channel is
  re-established after the page commits a cross-document navigation instead of
  staying closed until the next `launch()`. The module emits `onChannelClosed`
  and then requests a new channel for the new document, so `onChannelReady`
  fires again with the new `MessagePort`. It defaults to `false`, keeping the
  previous single-channel-per-launch behavior, and never retries a channel that
  failed verification or a disconnected browser service.
- Bind the Custom Tabs service with `bindCustomTabsServicePreservePriority`
  instead of `bindCustomTabsService`. The latter sets `BIND_WAIVE_PRIORITY`,
  telling the OS the binding does not keep the browser process important, so on
  memory-aggressive devices the browser could be reclaimed between the bind and
  the intent dispatch and the TWA opened onto an empty window. This is the same
  binding android-browser-helper's own `TwaLauncher` uses.
- Bind and unbind through the Application context rather than the Activity, so
  the service connection survives Activity recreation and cannot leak.
- Reject a launch that is superseded instead of abandoning it. `destroy()` used
  to drop the in-flight Promise, so a second tap left the first `await` pending
  forever. Such launches now reject with `ERR_TWA_LAUNCH_CANCELLED`.
- Report the browser's navigation events. `onNavigationEvent` was only observed
  for `NAVIGATION_FINISHED`; `started`, `failed` and `aborted` are now reported
  through the new `addNavigationEventListener`, and a missing navigation is
  reported as `first-navigation-timeout` after 12 seconds. These describe
  loading state only — Android cannot report whether the page rendered.
- Add `addServiceDisconnectedListener` and require the Activity to still be
  usable before dispatching, so a launch from a finishing Activity rejects with
  `ERR_TWA_NO_ACTIVITY` instead of throwing.
- Query Custom Tabs services with `GET_RESOLVED_FILTER`. Without it the returned
  `ResolveInfo.filter` is null, so the TWA category check could never match and
  an explicitly pinned TWA browser was reported as unable to host a TWA.
- Log the resolved provider's version, the connection, session creation, intent
  dispatch and each navigation stage under the `ExpoTwaBridge` tag, with a
  per-launch timeline.
- Request `warmup()` before creating the session and validating relationships,
  which is the order the Custom Tabs PostMessage contract requires.

## 0.1.2 (2026-11-28)

- Fix intermittent launch failures where tapping the launch button did nothing.
  Browsers on newer Android releases (for example the Galaxy S24 FE on
  Android 16) can return `null` from `CustomTabsClient.newSession()`
  intermittently, especially right after a process restart. The module now uses
  the current `newSession(callback, sessionId)` overload, retries a transient
  `null` result, and no longer treats a rejected `warmup()` as fatal.
- Custom Tabs no longer require a browser session to open. If the browser
  refuses to create one (or never connects), the URL is still opened in Custom
  Tabs and PostMessage reports `ERR_TWA_POSTMESSAGE_UNAVAILABLE`.
- Add a Custom Tabs connect timeout so a browser that accepts the bind without
  connecting can no longer leave `launch()` unresolved forever.
- The optional splash screen can no longer block or fail an otherwise verified
  launch: a slow splash transfer is skipped after a deadline, and a verified
  launch is no longer reported as `ERR_TWA_VERIFICATION_TIMEOUT` when only the
  splash screen is still pending.
- The config plugin now declares the `http` scheme for the `VIEW`/`BROWSABLE`
  package-visibility query. Expo's template only declares `https`, and
  `TwaProviderPicker` resolves the browser with an `http:` intent, so browsers
  could be hidden on Android 11+.
- Browser resolution and package inspection failures now apply the configured
  fallback instead of rejecting immediately.
- Verified against Expo SDK 58.1.0 / expo-modules-core 58.2.0. Strict mode keeps
  its three Digital Asset Links attempts (including timeout attempts), now
  covered by an explicit regression test.
- Updated `com.google.androidbrowserhelper:androidbrowserhelper` to 2.8.0 and
  `androidx.core:core` to 1.17.0; `androidx.browser:browser` resolves to 1.10.0.
- The example app no longer enables PostMessage, so it works with an
  `assetlinks.json` that only declares `delegate_permission/common.handle_all_urls`
  and does not need the `use_as_origin` relation.
- `splashScreen.image` is now optional. Passing only `backgroundColor` shows a
  plain color splash; passing neither rejects with
  `ERR_TWA_INVALID_SPLASH_SCREEN`. An invalid `backgroundColor` now rejects with
  that same code instead of silently falling back to white.
- Fix the splash screen disappearing on Chrome 152+: the image URI is now
  granted to the app itself with `FLAG_GRANT_PERSISTABLE_URI_PERMISSION` before
  the transfer, which is what `receiveFile()` checks. Chrome previously rejected
  the transfer from the provider's own app and launched with no splash at all.

## 0.1.1 (2026-11-23)

- Add an optional fullscreen WebView fallback: `fallback: 'webview'`. It is
  used only for browser/session/launch availability failures, loads the
  requested HTTPS URL in a dedicated Activity, hides both Android system bars
  in immersive mode, and handles WebView history with the Android back button.
  Strict Digital Asset Links failures and timeouts still never fall back.
- The WebView fallback has no PostMessage channel. When `postMessage` is
  requested and the WebView fallback opens, `onChannelError` reports
  `ERR_TWA_POSTMESSAGE_UNAVAILABLE` and `postMessage()` rejects with
  `ERR_TWA_POSTMESSAGE_NOT_READY`.
- `launch()` now resolves `{ mode: 'webview', verified: false }` when the
  WebView fallback opens. `fallback: 'custom-tabs'` remains the default.

## 0.1.0 (2026-11-22)

- Initial release.
- Launch HTTPS URLs in a genuine Android Trusted Web Activity (TWA) without a
  WebView or Expo WebBrowser.
- `verification` mode: `permissive` (default) starts a real TWA intent and lets
  Chrome perform its own Digital Asset Links verification and decide fullscreen
  vs browser UI; `strict` requires `handle_all_urls` verification before launch.
- `launch()` resolves with `{ mode, verified }`; a failed verification is never
  reported as verified.
- Strict verification makes three attempts, each with its own deadline, before
  rejecting with `ERR_TWA_VERIFICATION_FAILED` / `ERR_TWA_VERIFICATION_TIMEOUT`.
- Additional trusted origins for TWA navigation.
- Fullscreen display modes: `immersive` (default) hides browser controls and
  Android system bars; `default` keeps the system bars visible.
- Optional custom-tabs fallback (`fallback: 'custom-tabs'`, the default) for
  browser/environment launch failures, with `fallback: 'none'` to reject.
- Optional `browserPackage` to pin the hosting browser.
- Optional bidirectional `postMessage` channel over the same `CustomTabsSession`
  (also on the Custom Tabs fallback), with `use_as_origin` verification.
- Optional TWA splash screen (`splashScreen: { image, backgroundColor }`) using
  AndroidX `setSplashScreenParams`.
- Expo config plugin that adds the Android 11+ package visibility queries, the
  `androidx.browser.customtabs.PostMessageService` service, and the FileProvider
  used to transfer the splash image to Chrome.
