# Gen Home — foundation

Gen Home is an Android-first, multi-form-factor home-screen and local-device setup foundation. This checkout contains a responsive product/UI preview and a small native Android shell that exposes only the Android capabilities needed by the UI.

## Run the design preview

```sh
npm install
npm run dev
```

Vite binds to `0.0.0.0`. The preview is deliberately explicit: it does **not** invent installed apps, media, rooms, devices, or smart-home readings. Use the device switcher to inspect TV, tablet, phone, and watch layouts. The browser preview cannot access Android package lists, SAF, or the LAN pairing bridge.

## Android project

Open this repository root in Android Studio (JDK 17 and Android SDK Platform 35 required), sync Gradle, then run **app → assembleDebug**. Before building after web changes, run `npm run android:sync` to compile the UI and copy it into the Android assets. The APK, when built, will be at `app/build/outputs/apk/debug/app-debug.apk`.

A GitHub Actions workflow (`.github/workflows/android-apk.yml`) builds the debug APK on pushes to this working branch and stores it as a downloadable Actions artifact. Dispatching that workflow with `publish_release=true` creates a GitHub prerelease containing `app-debug.apk`. It is a debug-signed evaluation build, not a Play Store/release-signed production APK. A real device install and smoke test are still required.

### Implemented native foundation

- One adaptive WebView surface packaged in a native Kotlin Android Activity, with separate large-screen and compact layouts. Bundled Vite modules are served through AndroidX `WebViewAssetLoader` at a secure virtual HTTPS origin (not `file://`), so ES-module scripts and styles load correctly in WebView.
- Android `MAIN`, `LAUNCHER`, `LEANBACK_LAUNCHER`, and `HOME` intent categories so users can select Gen Home as the Android TV Home app through Android's own chooser/settings. It does **not** silently replace the system launcher.
- Installed-app discovery limited to launchable app intents and launching through Android intents (no broad `QUERY_ALL_PACKAGES` permission).
- User-initiated folder selection using `ACTION_OPEN_DOCUMENT_TREE`; persisted SAF read permission rather than broad storage access.
- A short-lived, random-token, one-use HTTP setup endpoint on an ephemeral LAN port when the user explicitly starts TV pairing. The QR link opens `genhome://pair`; the phone shows a consent step before posting the one-use token to the TV. The endpoint expires after three minutes and closes after a successful pair. This has source coverage only so far; it has not been verified on physical TVs/routers.
- An optional Home Assistant REST connector: checks a user-entered server, reads real states, and calls supported light/switch/fan/cover/scene/automation/lock/button services. The user-provided long-lived token is encrypted with AES-GCM and an Android Keystore key and never returned to JavaScript. States refresh while the page is open.
- A custom dark adaptive UI, TV D-pad-friendly focus states, empty states, onboarding and pairing screens. The tablet landing cards can be reordered/hidden and are persisted in local WebView storage. The UI intentionally contains no fabricated media/app/device data.

### Implemented in source, not yet verified on Android devices

- SAF-backed catalog for the explicitly granted folder; local-only HTTP service with byte-range responses, bearer-token pairing, short-lived six-digit PIN, a five-failure lock, bounded paired devices, NSD advertisement/discovery, and a visible foreground sharing notification. Android TV UI can discover/pair, read the real catalog, and launch the native Media3 player. Playback position/recent history is stored locally on the TV.
- This is an initial, unverified implementation—not yet a production streaming release. It has not been compiled or exercised against an Android TV/tablet, router, SAF provider, or real media files. Resumable positions are per TV, not synchronized between devices. Subtitle/track-selection UX and phone/watch playback controls are not implemented.
- The player is a foreground Activity, not a persistent `MediaSessionService`; background playback, notification controls and remote session control are not implemented. The separate sharing service uses Android's `connectedDevice` foreground-service type.

### Still not implemented

- Gen Home / Gen Movie API credentials, endpoints, account sync, or cloud backend; none were supplied. Home Assistant uses the user’s own REST endpoint and credentials; OAuth onboarding and its WebSocket event stream are not implemented (the current page refreshes states periodically).
- Freeform/resizable Android home-screen widget editing (the current editor only reorders/hides three Gen Home landing cards), non-Home-Assistant smart-home providers, Gen Home automation/rule authoring, and real watch-to-TV remote commands.
- Wear OS packaging/release testing, real phone/tablet/TV/watch hardware testing, and a built APK.

## Security and platform boundaries

- An ordinary third-party app cannot run ADB commands against its own host device, arbitrarily kill system apps, replace OEM firmware, or guarantee a RAM/performance boost. Gen Home does not claim to perform those privileged actions. Users may set it as Home using Android's supported UI.
- Pairing is LAN-only and token-authorized; it does not create an internet-exposed/cloud relay. The current media transport is plain HTTP, not TLS: use only on a trusted private Wi-Fi network. Bearer tokens are not safe against an attacker able to observe that LAN; certificate-pinned TLS and a production threat review are required before calling this production-secure.
- SAF access is limited to the directory explicitly granted by the user. Do not add `MANAGE_EXTERNAL_STORAGE` for this product.

## Product/design research (reviewed 2026-12-06)

- Android TV guidance: declare `CATEGORY_LEANBACK_LAUNCHER`, mark touch input optional, provide TV-specific remote/D-pad layouts and launcher banner; do not stretch a phone UI across TV. [Android TV app setup](https://developer.android.com/training/tv/get-started/create) · [TV quality checklist](https://developer.android.com/docs/quality-guidelines/tv-app-quality)
- Android adaptive guidance: base layouts on current window size classes, not a hard-coded “tablet” test; provide compact and expanded navigation/content arrangements. [Android adaptive window size classes](https://developer.android.com/develop/adaptive-apps/guides/use-window-size-classes)
- Media folder access: use the system Storage Access Framework and retain only the URI permission the user granted. [Android shared documents and files](https://developer.android.com/training/data-storage/shared/documents-files)
- Package visibility: request only launcher intent visibility instead of broad access to every installed package. [Android package visibility](https://developer.android.com/training/package-visibility/declaring)
- Media streaming research: Media3 ExoPlayer is used for visible playback; a future background playback/session implementation should use `MediaSessionService` and the `mediaPlayback` foreground-service type on Android 14+. The local folder-sharing service is a separate user-started `connectedDevice` service. [Media3 background playback](https://developer.android.com/media/media3/session/background-playback) · [Foreground service types](https://developer.android.com/develop/background-work/services/fgs/service-types)
- Local discovery: advertise/find a dynamic port through Android NSD/mDNS rather than hard-coding ports or relying on router broadcasts. [Android NSD](https://developer.android.com/develop/connectivity/wifi/use-nsd)
- Smart home: Home Assistant provides a REST API and authenticated WebSocket API; a user-configured LLAT is supported but OAuth is the safer product onboarding target. [Home Assistant auth](https://developers.home-assistant.io/docs/auth_api/) · [WebSocket API](https://developers.home-assistant.io/docs/api/websocket/)
- Watch pairing: Wear OS Data Layer is the supported phone↔watch communication channel; it can route through Google services when Bluetooth isn't available, so a strict LAN-only promise would need to be designed carefully. [Wear OS Data Layer overview](https://developer.android.com/training/wearables/data/overview)
- Launcher UX reference: [nielsvanvelzen/tv-launcher](https://github.com/nielsvanvelzen/tv-launcher) — separate TV-focused favorite/app surfaces and configurable elements. I also inspected a photographed launcher screen from [XDA’s Projectivy Launcher review](https://xda-developers.com/replacing-google-tv-home-screen-with-projectivy-launcher): scenic backdrop, oversized app tiles and status controls inform the TV hierarchy here; no screenshot or artwork is included/copied.
- Smart-home dashboard reference: [RAR/hearth](https://github.com/RAR/hearth) — a local-first dashboard with device panels and explicit integrations; [TheDevRo/LightHA](https://github.com/TheDevRo/LightHA) — adaptive tablet layouts and user-managed settings. No source code copied.
- Media UX reference: [Jellyfin Android TV](https://github.com/jellyfin/jellyfin-androidtv) and [Wholphin](https://github.com/damontecres/Wholphin) — dedicated TV navigation, continue-watching/history, and playback controls. No source code copied.

The TV home screen now has a wide clock/scene hero, an app shelf populated only from Android TV's real launchable packages (including their installed app icons), and a glass-like D-pad dock. Phone/tablet smart-home pages provide an adaptive Home Assistant connection, live-state summary, entity filters, and explicit controls driven only by the user's configured server. These are independent Gen Home implementations informed by the upstream projects; upstream source, screenshots, names/logos, and other assets are not bundled. See [third-party acknowledgements](THIRD_PARTY_NOTICES.md).

The visual direction uses a dark graphite canvas, restrained mint accent, high-contrast TV typography, and a denser Home Assistant-style entity dashboard on phone/tablet. UI illustrations are authored in CSS/vector shapes; no fake film posters or device data are added.

## Next implementation sequence

1. Obtain JDK 17 and Android SDK Platform 35, compile the complete project, then install on representative Android TV, phone and tablet hardware. Verify Home selection, SAF providers, NSD, PIN/rate-limit behavior, range seeks and media codec compatibility across routers/devices.
2. Harden the initial local-media implementation: migrate background TV playback to Media3 `MediaSessionService`, add notification/session controls, subtitle/track selection, session expiry/revoke UX and synchronized resume only if an authenticated cross-device protocol is designed.
3. Implement and test real phone/watch-to-TV controls against an authenticated player session; do not use ADB or pretend to inject system remote keys.
4. Add a separately tested Wear OS target using the Wearable Data Layer for watch↔phone messages, with its cloud relay behavior clearly disclosed; LAN-only semantics cannot be assumed for that API.
5. Add OAuth onboarding for Home Assistant and any actual Gen Home API once its endpoint/auth contract is provided. Keep secrets in Android Keystore, scope permissions to requested entities and validate operations against live integrations.
