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
| `postMessage` | `object` | none | `{ sourceOrigin?, targetOrigin? }`. |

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
  launches when all of them return `validated = true`. Failures and timeouts
  reject and never fall back.

Neither mode bypasses the browser. `permissive` only stops this module from
refusing to launch. It does not make Chrome trust the origin.

A browser can return a negative result on the first cold request, for example on
the first launch right after installing, even when the file is correct. In
`strict` mode the module makes up to three attempts, each with its own
10-second deadline, before rejecting.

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
to create one or never connects (15-second timeout), the URL is still opened in
Custom Tabs without a session, and PostMessage reports
`ERR_TWA_POSTMESSAGE_UNAVAILABLE`.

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

The splash never blocks a verified launch. If preparation takes longer than
10 seconds, it is skipped. If the browser does not support TWA splash screens,
the launch continues without one and no error is thrown.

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

A 25-second timeout produces `ERR_TWA_POSTMESSAGE_TIMEOUT`. Channel problems are
reported as events and do not close the TWA.

Messages are raw strings, so wrap structured data yourself:

```ts
await ExpoTwaBridge.postMessage(JSON.stringify({ type: 'PING' }));
```

`postMessage()` rejects with `ERR_TWA_POSTMESSAGE_NOT_READY` until the channel is
ready, and whenever the WebView fallback opened the URL.

`additionalTrustedOrigins` does **not** create channels for those origins. Only
the configured `sourceOrigin` / `targetOrigin` pair is supported, and both
default to the URL origin.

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
| `ERR_TWA_VERIFICATION_TIMEOUT` | `strict`: verification did not finish in time. |
| `ERR_TWA_LAUNCH_FAILED` | Session setup or the launch itself failed. |
| `ERR_TWA_POSTMESSAGE_INVALID_ORIGIN` | A PostMessage origin is invalid. |
| `ERR_TWA_POSTMESSAGE_VERIFICATION_FAILED` | The `use_as_origin` check failed. |
| `ERR_TWA_POSTMESSAGE_UNAVAILABLE` | Browser rejected the channel, or the surface has none. |
| `ERR_TWA_POSTMESSAGE_NOT_READY` | Sent before the channel was ready, or no channel. |
| `ERR_TWA_POSTMESSAGE_FAILED` | The browser rejected the message. |
| `ERR_TWA_POSTMESSAGE_TIMEOUT` | The channel did not become ready in time. |
| `ERR_TWA_UNSUPPORTED` | Called on a platform other than Android. |

## Troubleshooting verification

If a TWA opens with browser UI instead of fullscreen, verification is failing.
Switching to `verification: 'strict'` turns that into an error, which is the
quickest way to see it while debugging.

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
  There is no automatic reconnection, so relaunch after a service disconnect.
- Messages sent before `onChannelReady` are rejected, not queued.
- The WebView fallback has no PostMessage channel and is never reported as
  verified. It is only used for browser, session, and launch problems.
- Typed envelopes and native command handlers are not included. Send JSON
  yourself, the way the examples above do.
- `permissive` does not make Chrome trust the origin. Use `strict` when a
  verified fullscreen TWA is required.

## License

MIT
