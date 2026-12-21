# Technical notes

## Webvium reference

Webvium's official browser page describes a lightweight dark interface with search, shortcuts, a tab sheet, and a built-in protection panel. The official site says the Android browser source has been private since 2020, so this project recreates visible design cues rather than copying its browser code. The older `johnoye742/Webvium` GitHub repository is not the current browser UI source. Sources: [Webvium Browser](https://www.webvium.com/browser), [Webvium home page](https://www.webvium.com/), [older public repository](https://github.com/johnoye742/Webvium).

## Brave engine and Android path

The app pins the `adblock` crate at version 0.13.6 from [Brave's adblock-rust project](https://github.com/brave/adblock-rust). Its documented engine API supports network blocking, cosmetic filtering, resource replacements, uBlock-syntax extensions, and native Rust use. The app builds a thread-safe engine configuration and calls `Engine::check_network_request` from `WebViewClient.shouldInterceptRequest`.

Android documents that `shouldInterceptRequest` is available from API 21, runs off the UI thread, and can return a `WebResourceResponse` instead of allowing WebView to load the request. That supports the app's API 24 minimum and direct request blocking. AndroidX WebKit's document-start script API is feature-checked at runtime; older system WebViews fall back to after-load cosmetic/scriptlet injection. Sources: [Android WebViewClient API](https://developer.android.com/reference/android/webkit/WebViewClient), [AndroidX WebViewCompat API](https://developer.android.com/reference/androidx/webkit/WebViewCompat).

## Verification boundary

The automated Rust smoke test uses the same bundled Brave filter text and resource JSON as the app and checks a known ad request. This verifies the engine/list match path, but it is not a full device or site-compatibility test. Android CI separately compiles the two native ABIs and assembles the actual APK. The CI artifact should be inspected before claiming a successful build.

## GitHub sync architecture

Sign-in uses GitHub's OAuth authorization-code flow with PKCE (`S256`). The app creates a random `state` and verifier, opens GitHub's authorization page in the external browser, and handles the `com.uniqbrowser://oauth/callback` deep link when GitHub redirects back. It compares the returned state before proceeding and sends the short-lived authorization code and verifier to the Cloudflare Worker endpoint `/exchange`. The Worker holds the OAuth client secret as the `GITHUB_CLIENT_SECRET` secret binding and sends the code, verifier, client ID, and registered redirect URI to GitHub's token endpoint. The client secret is never shipped in the APK or committed to this repository. References: [GitHub OAuth authorization](https://docs.github.com/en/apps/oauth-apps/building-oauth-apps/authorizing-oauth-apps), [GitHub OAuth best practices](https://docs.github.com/en/apps/oauth-apps/building-oauth-apps/best-practices-for-creating-an-oauth-app), and [Cloudflare Worker secrets](https://developers.cloudflare.com/workers/configuration/secrets/).

The Worker is used only for that authorization-code exchange. It does not receive or proxy sync payloads. After sign-in, all GitHub API requests (user lookup and private-Gist reads/writes) run directly from the app process (`sync/GitHubClient.kt`) over `HttpURLConnection`, never from page JavaScript. The access token is sealed with the Android Keystore (`SecureStore`) inside the active profile's own `SharedPreferences` file; other profiles cannot read it. The PKCE verifier and state are temporary, profile-local values and are cleared when a callback is consumed.

Data lives in one private Gist, `browser-sync-v1.json`. `sync/BrowserSyncManager.kt` merges the remote file into local storage by record `id` and `updatedAt`, with `deleted: true` tombstones for bookmarks and passwords, then writes the merged file back. Outgoing PATCH requests are debounced by 3 seconds after a local edit; pulls run at startup, on window focus, and every 45 seconds while the browser is running. Disabled categories are passed through untouched, so one device cannot erase a category it is not syncing.

Passwords use the same construction Web Crypto's `PBKDF2` + `AES-GCM` produce: PBKDF2-HMAC-SHA256 at 210,000 iterations over a 16-byte random salt derives a 256-bit AES key, which encrypts the JSON vault with AES-GCM and a 12-byte IV. The Gist stores `Base64(salt || iv || ciphertext)`. Android 7 devices without `PBKDF2WithHmacSHA256` fall back to the SHA-1 variant. Since 1.6.0 there is no user passphrase: the key is generated on the first sync, sealed with the Android Keystore next to the GitHub token, and copied into the account's `uniq-sync-manifest.json` so every device signed into the same account can open the same files.
