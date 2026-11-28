# Changelog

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
