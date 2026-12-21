# Uniq Browser

A fast, private Android browser with built-in ad and tracker blocking. The interface is a clean-room Chrome-style layout: one top toolbar with a home button, pill-shaped address bar, new-tab button, tab count, and a settings button, a toolbar that slides away while scrolling, pull-to-refresh, a tab switcher, and a settings sidebar. The app is branded Uniq, with a gradient launcher icon and an "Uniq" home screen.

## What's new in 1.4.0

- Motion: springy toolbar, staggered panel entrances, tab-card swipe-to-close, Lottie splash, elastic pull-to-refresh, reader crossfade, and a reduce-motion setting.
- Look: wallpaper dynamic color, AMOLED pure-black theme, reader fonts and line spacing, haptics, home widget, Quick Settings tile, and app shortcuts.
- Browser: ad-blocking stats dashboard, picture-in-picture, background-audio controls, QR share, full-page screenshots, built-in PDF viewer, and voice search.
- Privacy: HTTPS-only mode (local hosts exempt), per-site cookie/fingerprinting/clear-on-exit controls, Have I Been Pwned breach checks, and biometric lock for individual tabs.
- Sync & downloads: background sync every 15 minutes (WorkManager), Wi-Fi-only downloads, download speed display, and automatic filename dedup.
- Under the hood: SQLite history/bookmark/tab-session stores with migration from SharedPreferences (tab sessions migrate in 1.4.0; history/bookmark migration activates in 1.5 once sync reads the new stores), pure-Kotlin helpers with unit tests, and a documented Room/Compose path for later.

## What's new in 1.6.5

- The tab switcher now shows two cards on each line, like Chrome, and every card has a large page picture with a title strip below it. The cards keep their shape on any screen size, and the grid no longer squeezes a card into a thin strip.
- Cards animate: they scale and fade in with a short delay, a close shrinks the card out, and an odd last card stays at half width.

## What's new in 1.6.4

- Blob downloads now save on Android 9 and older: the app asks for the storage permission instead of dropping the file, and the old MediaStore.Downloads call that crashed there is replaced by a direct write to Downloads.
- Blob downloads use the page title instead of the fixed name "download", and http(s) links with a download attribute that point to another site are left to the app's download listener, so a blocked cross-origin fetch no longer makes the tap do nothing.
- Download names get their real extension in every path, including saved-folder downloads and pages that offer the file only through a MIME type.
- The tab grid takes a fresh preview of the active tab each time it opens and keeps the page's shape instead of stretching every card to 400x240.

## What's new in 1.6.3

- The auto-hiding top bar no longer shakes when it is caught halfway between shown and hidden: scroll events no longer cancel a running settle animation, and tab cards now show a page thumbnail in a two-column grid.
- Blob and data: URLs can now be downloaded, along with links that carry a download attribute; their bytes are saved through the same path as other downloads.

## What's new in 1.6.2

- The auto-hiding top bar no longer shakes while scrolling: the page is moved by translation instead of re-laying out the WebView on every frame, and the padding is reconciled only when the bar reaches a resting state.

## What's new in 1.6.1

- The auto-hiding top bar now uses Chromium's own top-controls algorithm (`cc/input/top_controls_manager.cc`): the bar follows the scroll one pixel per pixel, settles by threshold and scroll direction over Chromium's 200 ms ease, comes back at the page top, and no longer freezes or jumps while an earlier slide is running.
- The page's top inset follows the bar, so the page top stays against the bar's bottom, the bottom of the page stays on screen, and inner scrollers report their scroll in device pixels.

## What is included

- Android 7.0 / API 24 minimum.
- Chrome-style top toolbar only: home, address/search bar, new tab, tab-count box, and a settings button that opens the sidebar directly, with a hairline divider under it. No bottom navigation bar, no overflow popup menu. Back uses the system back button and gesture.
- The toolbar hides while scrolling down and returns when scrolling up, near the top of a page, or when the address bar is focused. The page viewport and the bar move together, so pages no longer jitter or jump while the bar collapses.
- Pull down at the top of a page to reload, with a floating refresh spinner; release past the threshold and the page reloads.
- Home screen shows the Uniq mark and name plus shortcuts; the tab switcher lists open and incognito tabs.
- Settings sidebar with an ad-blocking switch, a default search-engine picker (Google, DuckDuckGo, Bing, Brave Search, Startpage), a dark-mode choice (system, light, dark), incognito tabs that never reach history or the restored session, a history list with per-entry reopening and clearing, a downloads shortcut, and clear-browsing-data. Search engine and theme are remembered across launches. Blocked-request totals are not shown in the UI.
- Downloads are written straight into the public Downloads folder through MediaStore (a plain public file on Android 9 and older) instead of DownloadManager, whose files Android deletes together with the requesting app. A finished download therefore stays on the device after Uniq is uninstalled. Files can still be saved to a user-selected device or SD-card folder from the Downloads section, and those appear in Uniq's download list too.
- Download control: a serial queue (new downloads wait their turn), pause and resume with HTTP Range requests, retry for failed transfers, share, delete, and sorting by newest, name, size or status. The queue and its progress are remembered across restarts.
- Reader mode pulls the article out of the page, drops navigation and clutter, and draws it in a reading surface with adjustable text size and light, sepia and dark themes. Any article can be saved for offline reading and reopened from Offline reading without a connection.
- App lock: Uniq can require the device's fingerprint, face, PIN, pattern or password on launch, before the saved-password list opens, and for individual profiles. The system unlock screen is used, so no credential is ever stored by the app.
- Page translation: Uniq offers to translate a page when its language differs from the device's, and Settings has a Translate page action. Choosing a language shows a notice that the visible page text is sent to Google Translate before anything is sent; the translation is written back into the page.
- Address-bar suggestions search bookmarks, history and open tabs together with the search engine's completions, label which source each suggestion came from, and can be cleared from the suggestion list or turned off per source. Trending searches are configurable too.
- New tab page controls: pick the search engine, and turn shortcuts, the news feed, trending searches and the downloads card on or off independently.
- Tab cleanup: close duplicate tabs in one tap, reopen recently closed tabs (individually, all at once, or clear the list), and save a tab group from the tab switcher to open again later from Saved tab groups.
- Bookmarks and a reading list kept on the device: save the open page from Settings, reopen or remove saved pages, with no account needed.
- Chrome-style tab organization: a search field in the tab switcher, named tab groups (long-press a tab to assign one), inactive tabs marked after a day with one-tap cleanup, and a split view that shows the active tab above your most recently used other tab.
- Long-press a link or image for a menu: open it in a new or incognito tab, copy the link address, copy the link text, download the image, or copy the image address. Long-press the address bar to copy the address, find in page, open site permissions, or request the desktop site.
- Find in page from the menu or the address bar: a strip under the toolbar searches the text on the page as you type, with the match count and next/previous. A page that fails to load shows the reason and a retry instead of staying blank.
- Background tabs are discarded like Chrome's: only the tabs around the active one keep a live WebView, and the rest reload at their saved scroll position when picked. Open tabs restore with their scroll position after a restart.
- Popups and `target="_blank"` links open in their own tab instead of replacing the page being read, and Play Store pages are handed to the Play Store app when it is installed.
- Per-site camera, microphone, and location permissions with a remembered Allow/Block choice per site, a Site permissions screen to review or reset them, and a Safety check that reviews Safe Browsing, blocking, stale permissions, saved logins, and the WebView version.
- A local password store: Uniq offers to save a login when a form is submitted, autofills it on the next visit, and keeps it encrypted with a key held by the Android Keystore.
- Chrome-style profiles: a top-right avatar opens the Cloud Sync screen, with Telegram connection, encryption, backup and restore controls, plus other profiles and Add Profile. Each profile has fully separate local data and its own Telegram Cloud Sync connection.
- Telegram Cloud Sync: history syncs through a private Telegram channel named `AppSyncVault` (Saved Messages is the fallback) using real MTProto (TDLib). Sign in with your phone number, login code and two-step password; the encrypted TDLib session restores automatically on the next launch.
- Zero-knowledge encryption: history is compressed with GZIP, then encrypted locally with AES-256-GCM. A random 256-bit vault key is wrapped with PBKDF2-HMAC-SHA256 (210,000 iterations, unique salt) from your master password. Only ciphertext, the wrapped key envelope and an encrypted manifest are uploaded. The vault key and TDLib database key are sealed with the Android Keystore.
- History backup and restore: URL, title, original visit time and visit count sync in encrypted batches with a pinned encrypted manifest, a persistent upload queue, exponential backoff and `FLOOD_WAIT` handling. Restore downloads, decrypts and merges history without overwriting existing rows, skips duplicates, and reports corrupt or missing batches instead of deleting local data. If the pinned manifest is unusable, the app scans the vault or rebuilds the index from batches.
- Automatic and manual sync: the Cloud Sync screen has Sync Now with progress, last backup and restore times, batch and item counts, pending uploads, and an automatic backup switch. WorkManager schedules background backup about every 15 minutes when automatic backup is on.
- Uniq launcher icon: gradient tile with a white U, adaptive on Android 8+ and legacy PNGs on older devices.
- Required app updates: each launch checks the Cloudflare Worker manifest using Semantic Versioning; an available newer version blocks the browser until its APK is downloaded and opened in Android's installer. Offline checks are ignored.
- Open tabs and the active tab are saved on pause and restored on the next launch, so a restart does not lose your pages.
- A native filtering engine compiled as JNI libraries for `arm64-v8a` and `armeabi-v7a`.
- Bundled network filter lists and resource data for first-run use, plus a silent weekly background refresh: the app checks the latest data commit in Brave's `adblock-rust` repository and downloads its filter lists and resource JSON directly from GitHub over unmetered Wi-Fi or Ethernet. It pins all files in one commit, checks their size and basic contents, and keeps the current rules if an update fails.
- Request interception with domain-specific cosmetic CSS and scriptlet injection, plus an after-load pass on every main-frame navigation, so rules follow in-site link navigation to new hosts.
- Extra hardening on top of the filter lists: generic ad-slot and ad-frame hiding, a gesture-aware `window.open` guard that drops popups the page opens without a recent user tap, and scriptlets that run once per document.
- GitHub Actions builds and signs a minified release APK, then publishes it as a private GitHub Release asset on main-branch pushes and manual runs. Pull-request runs do not publish APKs.
- Release signing uses a persistent key stored in repository secrets, so a new APK installs over an older Uniq build; when the secrets are absent the workflow falls back to a throwaway per-run key and says so in the run summary and release notes.

## Force updates

The app reads `https://uniq-browser.tipuraihanff.workers.dev/` at startup. The Worker should return JSON with `latestVersion`, `releaseNotes`, and `downloadUrl`. For a release, increase both `versionName` and `versionCode` in `app/build.gradle.kts`, publish the APK, and update the Worker values. The APK URL must be publicly downloadable over HTTPS, point to this app, and use the same signing key as the installed app. Android will still ask the user to confirm APK installation and may ask them to allow Uniq to install apps.

The app version in this source is `1.6.5` (`versionCode` 16). The live Worker still advertises `1.2.1`, and its `downloadUrl` remains a placeholder; the Worker has not been changed. To test a forced upgrade after installing `1.6.0`, publish a Worker version higher than `1.6.1` and set a working APK URL.

## Build and test

The GitHub Actions workflow runs the Rust blocker smoke test and the Kotlin unit tests, verifies 16 KB page alignment of the native libraries, builds the native Android libraries, assembles the release APK, and signs and verifies it. Main-branch pushes and manual runs publish the APK as a uniquely tagged private GitHub Release asset; pull-request runs build and test without publishing.

### Persistent release signing key

The workflow signs with a persistent keystore when these repository secrets exist, so each build can update an existing installation:

- `ANDROID_KEYSTORE_BASE64`: the keystore file, base64-encoded (`base64 -w0 uniq-release.jks`).
- `ANDROID_KEYSTORE_PASSWORD`: the keystore password.
- `ANDROID_KEY_ALIAS`: the key alias (optional; defaults to `uniq-browser`).
- `ANDROID_KEY_PASSWORD`: the key password (optional; defaults to the keystore password).

Create the key once and keep it somewhere safe; losing it means future builds cannot update installs signed with it:

```sh
keytool -genkeypair -keystore uniq-release.jks -storetype PKCS12 \
  -alias uniq-browser -keyalg RSA -keysize 4096 -validity 10000 \
  -dname "CN=Uniq Browser,O=Uniq Browser,C=US"
base64 -w0 uniq-release.jks   # paste into ANDROID_KEYSTORE_BASE64
```

Without those secrets the build still succeeds but is signed with a temporary key generated for that run, and the run summary and release notes say so. The APK download link is written to the Actions run summary and requires access to this private repository. The workflow does not deploy GitHub Pages. The smoke test loads the same bundled Brave filter snapshot used by the app and checks that a known `doubleclick.net` ad request on a matching publisher page is blocked.

For a local Android build, use JDK 17, Android SDK platform 36, NDK 27.2.12479018, Rust stable, and `cargo-ndk`:

```sh
cargo test --manifest-path native-adblock/Cargo.toml --test blocking_smoke
cargo install cargo-ndk --locked
(cd native-adblock && cargo ndk -t arm64-v8a -t armeabi-v7a --platform 24 -o ../app/src/main/jniLibs build --release)
gradle :app:assembleDebug
```

The APK is produced at `app/build/outputs/apk/debug/app-debug.apk`.

## Telegram Cloud Sync setup

Cloud Sync uses TDLib (Telegram Database Library) through the prebuilt JitPack artifact `com.github.capullo-tech:lib-tdlib-android` (`b6fd0e9ba0f0ec1f16253a1df3fab4dd5b7bc9c5`, TDLib 1.8.x, minSdk 23, 4 ABIs). The app's Telegram API ID and API hash are in `app/src/main/java/com/uniqbrowser/telegram/TelegramConfig.kt`; they are not user credentials and cannot open an account without that account's phone confirmation, login code and two-step password.

How to use it:

1. Open Settings, then Cloud Sync (or tap the profile avatar).
2. Tap Connect Telegram and enter your phone number. Enter the login code Telegram sends, then your two-step password if you have one.
3. Choose a master password of at least 8 characters. This password never leaves the device. If you lose it, existing backups cannot be decrypted.
4. Tap Sync Now, or leave Automatic backup on. The app creates the private channel `AppSyncVault` on first use, or reuses the existing one. If channel creation is not allowed, it uses Saved Messages.
5. On a new device, connect the same Telegram account, open Cloud Sync and tap Restore from Telegram. Enter the master password. The app adds missing history and never overwrites local rows.

What is stored in Telegram:

- `UNIQ_KEY_V1:{json}` text message: public wrapped key envelope (salt, nonce, PBKDF2 iterations, AES-GCM-wrapped vault key). Not the password or the raw key.
- `uniq-history-<batchId>.uqenc` documents (`UNIQ_BATCH_V1:<batchId>` caption): GZIP-compressed, AES-256-GCM encrypted history batches. Each batch has a unique nonce and a SHA-256 checksum in the manifest.
- `uniq-manifest-<revision>.uqenc` documents (`UNIQ_MANIFEST_V1:<revision>` caption, pinned when allowed): encrypted backup index with batch ids, Telegram message ids, timestamps, record counts, sizes, hashes and format version.

The old GitHub Gist sync, its OAuth client, its Cloudflare Worker, its device and send-tab panels, and its settings are removed. GitHub is still used for app update checks and filter list updates.

## What is still missing

Chrome's compromised-password checking needs Google's breach service, so Uniq does not claim it. Cloud Sync restores history only; bookmarks, passwords, tabs and settings stay on the device.

## Important limits

The platform web view does not expose the full network-request metadata available to a browser extension. Unavailable resource types are inferred from `Sec-Fetch-Dest` and `Accept` headers, so some type-specific filter rules may be less precise. Platform callbacks also do not cover every browser-internal or non-HTTP mechanism. Filter lists start from a bundled snapshot and refresh silently from a commit-pinned Brave `adblock-rust` snapshot when an unmetered Wi-Fi or Ethernet connection is available; the last working rules stay active if the update fails. Release signing is upgrade-compatible only while the persistent keystore secrets above are configured. A run without them falls back to a throwaway key, and an APK signed that way cannot update an existing install: uninstall the old APK first in that case. Nothing is published to a Play Store key; this project ships APKs directly.

See [technical notes](docs/TECHNICAL_NOTES.md), [filter-list attribution](docs/FILTER-LISTS.md), and [third-party notices](THIRD_PARTY_NOTICES.md).
