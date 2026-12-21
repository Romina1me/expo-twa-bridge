# expo-twa-bridge

An Expo module for opening HTTPS pages in an Android Trusted Web Activity (TWA)
through Chrome.

If you have a website and want to open it fullscreen from your app without
shipping a WebView, this is what you use. The page runs in the user's browser
through the real TWA APIs, so it stays updated like any other browser tab.

It also handles the cases where a TWA cannot open: the URL can fall back to
Android Custom Tabs or to a WebView, depending on what you configure.

**Android only.** There is no iOS or web implementation.

## Install

```sh
npx expo install expo-twa-bridge
```

Add the config plugin. The module needs a few manifest entries, so this step is
required:

```json
{
  "expo": {
    "plugins": ["expo-twa-bridge"]
  }
}
```

Then regenerate the native project:

```sh
npx expo prebuild
```

The plugin adds the Android 11+ package visibility queries (the Custom Tabs
service and `http`/`https` view intents), the
`androidx.browser.customtabs.PostMessageService` service, and a `FileProvider`
at `<applicationId>.twa_splash` used to hand splash images to Chrome.

## Usage

```ts
import { ExpoTwaBridge } from 'expo-twa-bridge';

const { mode, verified } = await ExpoTwaBridge.launch({
  url: 'https://example.com',
});
```

That is enough to get started. `mode` tells you what actually opened the URL and
`verified` tells you whether this module confirmed the Digital Asset Links
relationship first.

### Full example

```ts
import { ExpoTwaBridge, TwaLaunchError } from 'expo-twa-bridge';

try {
  const { mode, verified } = await ExpoTwaBridge.launch({
    url: 'https://example.com',

    // 'permissive' (default) opens the TWA intent even when verification cannot
    // be confirmed, and lets Chrome decide how to present the page.
    // 'strict' requires verification to pass before anything opens.
    verification: 'permissive',

    // 'immersive' (default) hides browser controls and the Android system bars.
    displayMode: 'immersive',

    // What to do when a browser or session problem stops the TWA from opening.
    // 'custom-tabs' (default), 'webview', or 'none'.
    fallback: 'custom-tabs',

    // Extra origins the TWA may navigate to without browser controls.
    additionalTrustedOrigins: ['https://app.example.com'],

    // Optional: pin the browser that hosts the TWA.
    // browserPackage: 'com.android.chrome',

    // Optional: shown by Chrome while the page loads.
    splashScreen: {
      backgroundColor: '#0B7285',
    },

    // Optional: open a postMessage channel on the same session.
    postMessage: {},
  });
} catch (error) {
  if (error instanceof TwaLaunchError) {
    console.warn(error.code, error.message);
  }
}
```

## Options

| Option | Type | Default | Notes |
| --- | --- | --- | --- |
| `url` | `string` | required | Must be an absolute HTTPS URL. |
| `verification` | `'permissive' \| 'strict'` | `'permissive'` | See [Verification](#verification). |
| `displayMode` | `'immersive' \| 'default'` | `'immersive'` | `immersive` hides the system bars. |
| `fallback` | `'custom-tabs' \| 'webview' \| 'none'` | `'custom-tabs'` | See [Fallbacks](#fallbacks). |
| `browserPackage` | `string` | system default | Never swapped for another browser. |
| `additionalTrustedOrigins` | `string[]` | `[]` | Origins, not URLs. No path, query, or fragment. |
| `splashScreen` | `object` | none | `{ image?, backgroundColor? }`. |
| `postMessage` | `object` | none | `{ sourceOrigin?, targetOrigin?, autoReconnect? }`. |

`displayMode` maps to the AndroidX TWA display modes: `immersive` uses
`ImmersiveMode`, `default` uses `DefaultMode`. The WebView fallback applies the
same setting with the matching system-bar flags.

## Launch result

`launch()` resolves with the surface that opened the URL and whether
verification was confirmed:

```ts
if (mode === 'twa' && verified) {
  // Verified fullscreen TWA.
} else if (mode === 'twa') {
  // TWA intent opened in permissive mode. Chrome decided how to present it.
} else if (mode === 'custom-tabs') {
  // Custom Tabs fallback, browser UI visible.
} else {
  // WebView fallback, fullscreen but not verified.
}
```

`verified` is only `true` when `verification: 'strict'` and a TWA opened. It is
always `false` in `permissive` mode and for both fallbacks, so an unverified
navigation is never reported as verified.

## Verification

`verification` controls whether this module checks Digital Asset Links before
opening anything.

- **`permissive` (default)** launches the real TWA intent without a pre-check.
  Chrome still verifies the origin itself and shows the page fullscreen only
  when `assetlinks.json` matches. Otherwise Chrome keeps the browser UI. The
  result is `verified: false`, because this module did not confirm anything.
- **`strict`** calls `validateRelationship()` with `RELATION_HANDLE_ALL_URLS`
  for the URL origin and every `additionalTrustedOrigins` entry, and only
  launches when all of them return `validated = true`. Failures reject and never
  fall back.

Neither mode bypasses the browser. `permissive` only stops this module from
refusing to launch. It does not make Chrome trust the origin.

A browser can return a negative result on the first cold request, for example on
the first launch right after installing, even when the file is correct. In
`strict` mode the module retries a negative result up to three times before
rejecting.

## Fallbacks

`fallback` only applies to browser, session, and launch problems. Verification
failures never fall back.

- **`custom-tabs` (default)** opens the URL in Android Custom Tabs with the
  browser UI visible. PostMessage keeps working through the same session.
- **`webview`** opens the URL in a dedicated fullscreen WebView Activity. No
  PostMessage channel.
- **`none`** rejects instead of opening anything else.

If `browserPackage` is set and that browser is missing or cannot host a TWA, it
is not replaced by another browser. With `fallback: 'webview'` the WebView
opens; otherwise the launch rejects with `ERR_TWA_BROWSER_UNAVAILABLE`.

The Custom Tabs path does not require a browser session. If the browser refuses
to create one or never connects, the URL is still opened in Custom Tabs without
a session, and PostMessage reports `ERR_TWA_POSTMESSAGE_UNAVAILABLE`.

The WebView fallback:

- loads the requested HTTPS URL and keeps HTTPS navigation inside the WebView;
- honors `displayMode`;
- blocks cleartext `http://` navigation and hands other schemes to the system;
- cancels TLS errors instead of ignoring them;
- shows an in-Activity message when the main frame fails to load;
- uses the Android back button for WebView history before closing;
- disables file and content access, disables universal access from file URLs,
  never allows mixed content, and never adds a JavaScript interface.

## Splash screen

```ts
await ExpoTwaBridge.launch({
  url: 'https://example.com',
  splashScreen: {
    image: require('./assets/splash.png'),
    backgroundColor: '#0B7285',
  },
});
```

- `image` accepts a bundled asset (`require('./assets/splash.png')`, resolved
  through React Native's asset resolver) or an image URI (`https`, `file`,
  `content`, `data:`, or an Android resource name).
- `backgroundColor` is hex, `#RRGGBB` or `#AARRGGBB`, and defaults to white.
- `image` is optional. Pass only `backgroundColor` for a plain color splash.
  Passing neither rejects with `ERR_TWA_INVALID_SPLASH_SCREEN`, as does a color
  that cannot be parsed.
- The image is drawn at its natural size, centered, on top of the background
  color. It is not stretched.
- The image is written to `files/twa_splash/` and handed to Chrome through the
  plugin's `FileProvider`, so it works in debug and release builds.

The splash never blocks a verified launch. If preparation fails, the image is
skipped. If the browser does not support TWA splash screens, the launch
continues without one and no error is thrown.

Chrome only creates the splash view once it has received an image, so a
`backgroundColor`-only splash is sent as a 1x1 bitmap of that color. That keeps
it on Chrome's normal splash path instead of launching with no splash at all.

## PostMessage

PostMessage runs over the TWA session and requires the
`delegate_permission/common.use_as_origin` relation. Verifying the TWA for
`handle_all_urls` does not imply this — it is a separate relation.

The channel is requested only after all three of these happen:

1. the TWA intent was launched,
2. `onNavigationEvent(NAVIGATION_FINISHED)` fired, and
3. `validateRelationship(RELATION_USE_AS_ORIGIN, sourceOrigin)` returned `true`.

Channel problems are reported as events and do not close the TWA.

Messages are raw strings, so wrap structured data yourself:

```ts
await ExpoTwaBridge.postMessage(JSON.stringify({ type: 'PING' }));
```

`postMessage()` rejects with `ERR_TWA_POSTMESSAGE_NOT_READY` until the channel is
ready, and whenever the WebView fallback opened the URL.

`additionalTrustedOrigins` does **not** create channels for those origins. Only
the configured `sourceOrigin` / `targetOrigin` pair is supported, and both
default to the URL origin.

### Reconnecting after navigation

The browser owns the `MessagePort` and tears it down whenever the page commits a
cross-document navigation. The page then needs a new port, so the channel has to
be requested again.

Set `autoReconnect` to keep the channel alive across those navigations without
relaunching:

```ts
await ExpoTwaBridge.launch({
  url: 'https://example.com',
  postMessage: { autoReconnect: true },
});
```

With `autoReconnect` enabled the module reports `onChannelClosed` and then
requests a new channel for the document that finished loading. When the new port
is delivered, `onChannelReady` fires again, so the page must handle the
handshake more than once:

```js
window.addEventListener('message', (event) => {
  const port = event.ports[0];
  if (!port) return;

  port.onmessage = handleAppMessage;
  port.postMessage(JSON.stringify({ type: 'READY' }));
});
```

Same-document navigations — `history.pushState`, in-page routes, hash changes —
keep the existing channel and do not trigger a reconnect. If the browser starts
a navigation but never reports completion (for example a back-forward cache
restore), a 2-second fallback treats the current document as settled so the
channel can still open; a late completion reopens it for the committed document.

Without `autoReconnect` (the default) the channel is created once per launch and
stays closed after a navigation; relaunch to get a new one. Failed origin
validation can be retried by a later navigation, foreground resume or service
reconnect.

If the Custom Tabs service disconnects and Android later reconnects it, the
module reuses the active session when there is one (or creates a new session if
not) and reopens the channel for the page that is still showing, then emits
`onChannelReady` again. This is independent of `autoReconnect` and does not
relaunch the TWA. If the browser process took the page down with it, relaunch
instead.

### Recovery and timeouts

The channel stays event-driven, with bounded safety nets for a browser that
stops responding:

- Origin validation retries up to three times on negative results or
  synchronously rejected requests, matching `handle_all_urls`. Origin validation
  has an 8-second deadline and a recovery attempt has a
  12-second watchdog. An accepted `requestPostMessageChannel` request announces
  `onChannelReady` after a 250 ms fallback if Chrome has not delivered its
  `onMessageChannelReady` callback; a page message received before that callback
  also completes readiness. The bounded recovery budget is only reset by a real
  browser callback or a message delivered with `RESULT_SUCCESS`.
- A rejected send, a changed session or a message from a stale port invalidates
  the old channel and triggers automatic recovery. The browser can briefly
  reject a send with `RESULT_FAILURE_MESSAGING_ERROR` (`-3`) while a new
  document's MessagePort is still attaching; the native call retries that
  result with delays of 40, 80, 160, 320 and 640 ms before invalidating the
  channel. At most three automatic recovery attempts are made; if they are
  exhausted the channel reports `ERR_TWA_POSTMESSAGE_UNAVAILABLE` and stops
  retrying automatically until a later navigation, foreground resume or a new
  launch.
- A navigation that reports `NAVIGATION_STARTED` without `NAVIGATION_FINISHED`
  (for example a back-forward cache restore) falls back to reconnecting after
  2 seconds. If the real completion arrives later, the channel is reopened for
  the committed document. Recovery reuses the live browser session because a
  replacement session is not attached to the existing TWA tab. A navigation
  that finishes while a service/session recovery is already in progress does
  not consume the recovery budget.
- If the Custom Tabs service disconnects after launch, reconnect attempts use
  bounded exponential backoff (500 ms, 1 s, 2 s, 4 s, 8 s) with an 8-second
  connect timeout per attempt. After five failed attempts the module emits one
  `ERR_TWA_POSTMESSAGE_UNAVAILABLE` channel error and stops binding until the
  app returns to the foreground. Returning to the foreground audits the channel
  health and restores a missing session or pending channel without duplicating
  an in-flight request; if a session disappears mid-recovery, recovery restarts
  against the new session instead of waiting for the watchdog.
- Recovery is deferred while the screen is off or the device is locked so a
  sleeping session does not spend the automatic retry budget. The deferred
  recovery resumes when the device unlocks, even if the app Activity is behind
  the TWA and never receives a foreground callback. Navigating back to the
  configured app origin after a foreign-origin page resets the failed
  validation/recovery budget and reconnects.
- Each new session is requested without a fixed id first. If the browser
  refuses that, a unique positive random incrementing id is used instead of a
  fixed value, because Chrome keeps an old `PostMessageServiceConnection` whose
  callback binder died with a previous app process when the same id is reused.
- Before dispatching the TWA intent, `launch()` waits for a live, non-finishing
  Activity for up to 2 seconds (polling on the main looper). This avoids
  `ERR_TWA_NO_ACTIVITY` when launching during Activity recreation and adds no
  delay to cold starts, where the Activity is already live.

The navigation diagnostics still do not emit a synthetic timeout event and
never change the `launch()` result based on navigation timing.

### Listeners

Each listener returns an `EventSubscription` with a `remove()` method.

```ts
const subscriptions = [
  ExpoTwaBridge.addChannelReadyListener(() => {
    // Safe to call postMessage().
  }),
  ExpoTwaBridge.addChannelClosedListener(() => {
    // Next launch, service disconnect, or module destruction.
  }),
  ExpoTwaBridge.addChannelErrorListener(({ code, message }) => {
    console.warn(code, message);
  }),
  ExpoTwaBridge.addMessageListener(({ data }) => {
    // Raw string from the page.
  }),
];

// Later:
subscriptions.forEach((subscription) => subscription.remove());
```

You can also poll with `isPostMessageReady()`, which resolves to `true` when the
channel is open.

### Post-launch diagnostics

`launch()` resolves as soon as the system accepts the TWA intent. That is not
proof the page loaded, and there is no API that reports whether it rendered, so
the module exposes the browser's navigation signals separately:

```ts
const subscriptions = [
  ExpoTwaBridge.addNavigationEventListener(({ signal }) => {
    // 'started' | 'finished' | 'failed' | 'aborted'
    // 'tab-shown' | 'tab-hidden'
    console.log('navigation:', signal);
  }),
  ExpoTwaBridge.addServiceDisconnectedListener(() => {
    // The browser service dropped; PostMessage is restored if it reconnects.
  }),
];
```

`finished` means the browser finished the navigation. It is **not** a rendering
signal: Android cannot tell whether the web content actually painted, so this
module never claims that a page is visible.

A TWA that opens onto an empty screen usually reports no navigation at all.
Absence of navigation events is the useful signal for that failure mode; the
module does not emit a synthetic timeout event and never changes the `launch()`
result based on navigation timing.

### Page side

The page receives a `MessagePort` from the verified app and must keep it:

```js
window.addEventListener('message', (event) => {
  const port = event.ports[0];
  if (!port) return;

  port.onmessage = (messageEvent) => {
    let frame;
    try {
      frame = JSON.parse(messageEvent.data);
    } catch {
      return; // Not one of our messages.
    }
    if (frame.type !== 'PING') return;
    port.postMessage(JSON.stringify({ type: 'PONG' }));
  };

  port.postMessage(JSON.stringify({ type: 'PING' }));
});
```

Two things to watch out for.

The same `window` can receive unrelated `postMessage` events. Neither
`event.ports[0]` nor a matching message type proves who sent a message. Treat
everything you receive as untrusted application data.

Don't try to authenticate the sender with `event.origin` on this handshake.
Chromium may report an opaque or empty origin here, so the check would be
misleading rather than secure. Use an application-level envelope instead.

What actually establishes identity is Digital Asset Links. Before the channel
opens, the browser verifies `use_as_origin` for the source origin against your
`assetlinks.json`. That binds your app (package name and signing certificate
SHA-256) to the origin. It does not authenticate individual messages.

The channel lives in the page's origin, so any script running there can read and
send bridge messages. Avoid loading untrusted third-party scripts into a page
that uses this bridge.

## Requirements

- Android only.
- A browser that supports Trusted Web Activities, such as Chrome.
- PostMessage additionally needs a browser that supports the TWA PostMessage API
  (Chrome 115+). A browser can host a TWA without supporting PostMessage.
- `fallback: 'webview'` needs an Android System WebView provider, which is
  normally present. It does not need a TWA-capable browser.
- The page must be served over HTTPS.

For a verified fullscreen TWA, host `/.well-known/assetlinks.json` on the site
with your package name and signing certificate SHA-256:

```json
[{
  "relation": [
    "delegate_permission/common.handle_all_urls",
    "delegate_permission/common.use_as_origin"
  ],
  "target": {
    "namespace": "android_app",
    "package_name": "com.example.app",
    "sha256_cert_fingerprints": ["AA:BB:CC:..."]
  }
}]
```

Include `handle_all_urls` for the TWA, and add `use_as_origin` if you use
PostMessage.

## Error codes

Failures throw `TwaLaunchError` with a `code`.

| Code | Meaning |
| --- | --- |
| `ERR_TWA_NO_ACTIVITY` | No foreground Activity to launch from. |
| `ERR_TWA_INVALID_URL` | Not an absolute HTTPS URL. |
| `ERR_TWA_INVALID_DISPLAY_MODE` | `displayMode` is not `immersive` or `default`. |
| `ERR_TWA_INVALID_FALLBACK_MODE` | `fallback` is not `custom-tabs`, `webview`, or `none`. |
| `ERR_TWA_INVALID_VERIFICATION_MODE` | `verification` is not `strict` or `permissive`. |
| `ERR_TWA_INVALID_SPLASH_SCREEN` | Splash options are incomplete, or the color or image cannot be used. |
| `ERR_TWA_INVALID_ORIGIN` | An additional origin is not a bare HTTPS origin. |
| `ERR_TWA_NO_BROWSER` | No browser that supports Trusted Web Activities. |
| `ERR_TWA_BROWSER_UNAVAILABLE` | The requested `browserPackage` is missing or has no Custom Tabs service. |
| `ERR_TWA_CUSTOM_TABS_UNAVAILABLE` | No browser that supports Custom Tabs. |
| `ERR_TWA_FALLBACK_FAILED` | The Custom Tabs or WebView fallback could not be launched. |
| `ERR_TWA_VERIFICATION_FAILED` | `strict`: verification failed for an origin. |
| `ERR_TWA_VERIFICATION_UNAVAILABLE` | `strict`: the browser rejected the verification request. |
| `ERR_TWA_LAUNCH_FAILED` | Session setup or the launch itself failed. |
| `ERR_TWA_LAUNCH_CANCELLED` | A launch was still in flight when another launch started or the module was destroyed. The earlier `launch()` rejects with this instead of never settling. |
| `ERR_TWA_POSTMESSAGE_INVALID_ORIGIN` | A PostMessage origin is invalid. |
| `ERR_TWA_POSTMESSAGE_VERIFICATION_FAILED` | The `use_as_origin` check failed. |
| `ERR_TWA_POSTMESSAGE_UNAVAILABLE` | Browser rejected the channel, or the surface has none. |
| `ERR_TWA_POSTMESSAGE_NOT_READY` | Sent before the channel was ready, or no channel. |
| `ERR_TWA_POSTMESSAGE_FAILED` | The browser rejected the message. |
| `ERR_TWA_UNSUPPORTED` | Called on a platform other than Android. |

## Troubleshooting verification

If a TWA opens with browser UI instead of fullscreen, verification is failing.
Switching to `verification: 'strict'` turns that into an error, which is the
quickest way to see it while debugging.

### Physical-device checklist

The TWA is rendered by the browser, so these have to be run on hardware. Run the
list on each Android version you support (for example 13 through 17), and on at least one
device from a memory-aggressive OEM (for example Samsung) as well as a Pixel.

Install the app, then for each row launch from a cold start (force-stop the app
**and** the browser first) and from a warm start:

| Scenario | Expected |
| --- | --- |
| Chrome installed and set as the default browser | `mode: 'twa'`; `started` then `finished` in the navigation listener |
| Several browsers installed, no default set | A TWA-capable provider is chosen; `resolvedProvider` names it |
| Default browser does not support TWAs | `custom-tabs` (default) or `webview`, never a silent no-op |
| Chrome disabled or uninstalled | Rejects with `ERR_TWA_NO_BROWSER` / `ERR_TWA_CUSTOM_TABS_UNAVAILABLE` |
| Airplane mode, then launch | The browser shows its own offline page; no crash and no pending `launch()` |
| Launch, background the app, resume | The page is intact; no `ERR_TWA_LAUNCH_CANCELLED` unless you launched again |
| Tap launch twice quickly | The first call rejects with `ERR_TWA_LAUNCH_CANCELLED`; the second opens |
| Rotate the device, or change dark mode, during launch | The launch completes; no crash |
| Relaunch 10 times in a row | No escalation: every call settles, none hangs |
| PostMessage enabled, `autoReconnect` off | `onChannelReady`, then `onChannelClosed` after a cross-document navigation |
| PostMessage enabled, `autoReconnect` on | `onChannelClosed` then a second `onChannelReady` after navigation |
| Force-stop Chrome while the TWA is foregrounded | `onServiceDisconnected` fires; the page state is whatever Chrome left. If the service returns, bounded reconnect attempts restore the PostMessage channel |
| PostMessage enabled, browser never calls `onMessageChannelReady` | The accepted request is announced as ready after the 250 ms fallback; if sends keep failing with `RESULT_FAILURE_MESSAGING_ERROR`, recovery runs up to three times, then emits `onChannelError` with `ERR_TWA_POSTMESSAGE_UNAVAILABLE` |
| Custom Tabs service disconnects and cannot be rebound | Retries follow the 500 ms to 8 s backoff, then one `ERR_TWA_POSTMESSAGE_UNAVAILABLE` error is reported after five attempts |
| Lock the device while a PostMessage recovery is pending, then unlock | Recovery stays deferred while locked and resumes after unlock without spending the retry budget |
| Launch while the app Activity is being recreated | `launch()` waits for the live Activity instead of failing with `ERR_TWA_NO_ACTIVITY` |

Watch the module's own log for what the app side observed:

```sh
adb logcat -s ExpoTwaBridge
```

The first line of every launch names the provider, its version, the surface, and
the decision. Each launch then logs a timeline, for example
`connected=120ms, warmup=8ms, session=15ms, dispatch=41ms, started=780ms,
finished=1640ms`.

Interpret a blank TWA like this:

1. `Dispatching the TWA intent` present, no `started` — the browser never began
   loading. Check `providerVersion` and the browser's own logs
   (`adb logcat | grep -iE "trustedwebactivity|customtabs"`).
2. `started` present, `finished` missing — the page is still loading or the load
   stalled. The network/CDN side is the usual cause.
3. `finished` present but the screen is empty — the browser completed the
   navigation and painted nothing. This is a browser or web-app rendering issue;
   Android exposes nothing that can detect it, and this module does not claim to.

### Checking Digital Asset Links

1. Fetch the file the way the device would:
   `curl https://example.com/.well-known/assetlinks.json`
2. Check the package name, the SHA-256 fingerprints, and the relations. Debug
   and release builds usually use different signing keys.
3. Fingerprint the installed APK: `apksigner verify --print-certs app-debug.apk`
4. Watch the module logs: `adb logcat -s ExpoTwaBridge` reports the provider,
   display mode, origins, verification mode, and channel state.
5. Watch Chrome's side:
   `adb logcat | grep -iE "digitalassetlinks|digital_asset_links|trustedwebactivity"`

Common causes:

- `assetlinks.json` is missing, unreachable, or returns 404/403.
- The package name does not match `target.package_name`.
- The SHA-256 is from the wrong build.
- The required relation is missing, or `use_as_origin` is absent while using
  PostMessage.

## Limitations

- PostMessage is one `sourceOrigin` / `targetOrigin` pair.
  `additionalTrustedOrigins` does not add channels.
- The channel is created once per launch, after the first navigation finishes.
  By default there is no automatic reconnection after a cross-document
  navigation, so relaunch to get a new port. `postMessage: { autoReconnect: true }`
  re-establishes the channel after those navigations. Independently of that
  option, when Android reconnects the Custom Tabs service after a disconnect,
  the module reuses the live session (or creates one if none exists) and reopens
  the channel for the existing page. Channel recovery and service reconnects are
  bounded (three channel recovery attempts and five service reconnect attempts);
  a browser process that took the page down with it still needs a relaunch.
- Messages sent before `onChannelReady` are rejected, not queued.
- The WebView fallback has no PostMessage channel and is never reported as
  verified. It is only used for browser, session, and launch problems.
- Typed envelopes and native command handlers are not included. Send JSON
  yourself, the way the examples above do.
- `permissive` does not make Chrome trust the origin. Use `strict` when a
  verified fullscreen TWA is required.
- `launch()` resolving means the system accepted the TWA intent. It does not
  mean the page loaded, and nothing on Android reliably reports that the page
  rendered. Use `addNavigationEventListener` to observe loading.
- Android cannot detect a page that loads but paints nothing, and neither can
  this module. If the browser reports no navigation at all, a slow page and a
  blank page look identical.
- Browsers render the page, so browser regressions affect the TWA independently
  of this module. Check `providerVersion` in the `ExpoTwaBridge` logs before
  attributing an empty TWA to the app.
- A single launch is active at a time. Starting a second launch rejects the
  in-flight one with `ERR_TWA_LAUNCH_CANCELLED`; it is never left pending.

## License

MIT
