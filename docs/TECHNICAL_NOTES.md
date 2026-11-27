# Technical notes

## Webvium reference

Webvium's official browser page describes a lightweight dark interface with search, shortcuts, a tab sheet, and a built-in protection panel. The official site says the Android browser source has been private since 2020, so this project recreates visible design cues rather than copying its browser code. The older `johnoye742/Webvium` GitHub repository is not the current browser UI source. Sources: [Webvium Browser](https://www.webvium.com/browser), [Webvium home page](https://www.webvium.com/), [older public repository](https://github.com/johnoye742/Webvium).

## Brave engine and Android path

The app pins the `adblock` crate at version 0.13.6 from [Brave's adblock-rust project](https://github.com/brave/adblock-rust). Its documented engine API supports network blocking, cosmetic filtering, resource replacements, uBlock-syntax extensions, and native Rust use. The app builds a thread-safe engine configuration and calls `Engine::check_network_request` from `WebViewClient.shouldInterceptRequest`.

Android documents that `shouldInterceptRequest` is available from API 21, runs off the UI thread, and can return a `WebResourceResponse` instead of allowing WebView to load the request. That supports the app's API 24 minimum and direct request blocking. AndroidX WebKit's document-start script API is feature-checked at runtime; older system WebViews fall back to after-load cosmetic/scriptlet injection. Sources: [Android WebViewClient API](https://developer.android.com/reference/android/webkit/WebViewClient), [AndroidX WebViewCompat API](https://developer.android.com/reference/androidx/webkit/WebViewCompat).

## Verification boundary

The automated Rust smoke test uses the same bundled Brave filter text and resource JSON as the app and checks a known ad request. This verifies the engine/list match path, but it is not a full device or site-compatibility test. Android CI separately compiles the two native ABIs and assembles the actual APK. The CI artifact should be inspected before claiming a successful build.

## GitHub sync architecture

Sync is deliberately serverless. Sign-in uses GitHub's OAuth device flow: `POST https://github.com/login/device/code` with the public client id and the `gist` scope, then `POST https://github.com/login/oauth/access_token` polls every `interval` seconds, honouring `authorization_pending`, `slow_down` (+5 s), `expired_token`, and `access_denied`. No client secret exists in the APK, and no server is involved.

All requests run in the app process (`sync/GitHubClient.kt`) over `HttpURLConnection`, never from page JavaScript, so CORS never applies. The access token is sealed with the Android Keystore (`SecureStore`) inside the active profile's own `SharedPreferences` file; other profiles cannot read it.

Data lives in one private Gist, `browser-sync-v1.json`. `sync/BrowserSyncManager.kt` merges the remote file into local storage by record `id` and `updatedAt`, with `deleted: true` tombstones for bookmarks and passwords, then writes the merged file back. Outgoing PATCH requests are debounced by 3 seconds after a local edit; pulls run at startup, on window focus, and every 45 seconds while the browser is running. Disabled categories are passed through untouched, so one device cannot erase a category it is not syncing.

Passwords use the same construction Web Crypto's `PBKDF2` + `AES-GCM` produce: PBKDF2-HMAC-SHA256 at 210,000 iterations over a 16-byte random salt derives a 256-bit AES key, which encrypts the JSON vault with AES-GCM and a 12-byte IV. The Gist stores `Base64(salt || iv || ciphertext)`. Android 7 devices without `PBKDF2WithHmacSHA256` fall back to the SHA-1 variant. The passphrase is held only in memory for the session and is never written to disk or uploaded.
