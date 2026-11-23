# Technical notes

## GeckoView browser engine

The app embeds Mozilla GeckoView `143.0.20251003115653` from Mozilla's Maven repository. It keeps `minSdk = 24`, targets Android 7.0 and newer, and uses a shared `GeckoRuntime` with one `GeckoSession` per tab. The app bundles a built-in WebExtension under `app/src/main/assets/uniq/`; GeckoView loads it from `resource://android/assets/uniq/`. See Mozilla's [GeckoView quick start](https://firefox-source-docs.mozilla.org/mobile/android/geckoview/consumer/geckoview-quick-start.html) and [WebExtensions guide](https://firefox-source-docs.mozilla.org/mobile/android/geckoview/consumer/web-extensions.html).

## Content integration and protection

The WebExtension provides document-start content-script messaging, app/page integration, and network-request blocking. Its filter parser intentionally handles a bounded subset of the bundled Brave filter rules and caps parsed rules; it is not a complete implementation of Brave's filter syntax. The existing native Brave adblock engine remains responsible for cosmetic CSS and scriptlet generation. The extension reports when its bundled network filters are ready so the browser can avoid starting navigation before filter initialization finishes. GeckoView tracking protection is also controlled by the app's ad-blocking setting.

## Verification boundary

The app has not been built or tested as part of this change. The Android CI workflow is expected to compile the native ABIs and assemble the APK; inspect its result before claiming a successful build. A successful build alone does not verify site compatibility, WebExtension filtering coverage, playback behavior, or Android 7.0 device behavior. The implementation should be smoke-tested on an API 24 device or emulator after CI produces an APK.
