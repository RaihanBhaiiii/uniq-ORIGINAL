# Uniq Browser

A fast, private Android browser with built-in ad and tracker blocking. The interface is a clean-room Chrome-style layout: one top toolbar with a home button, pill-shaped address bar, new-tab button, tab count, and a settings button, a toolbar that slides away while scrolling, pull-to-refresh, a tab switcher, and a settings sidebar. The app is branded Uniq, with the supplied monochrome Uniq mark as its launcher, shortcut, and splash icon and an "Uniq" home screen.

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
- Chrome-style profiles: a top-right avatar opens a profile popover with the GitHub account, live sync status, Passwords & Autofill, Tabs from other devices, Sign out, other profiles, and Add Profile. Each profile has fully separate local data and its own GitHub account.
- GitHub browser sign-in with OAuth authorization code + PKCE: approve Uniq on GitHub and return to the app automatically, with no device code to copy or paste. A Cloudflare Worker exchanges only the temporary authorization code; ordinary sync stays direct to GitHub.
- Sign in with a code: a second option on the same screen that uses GitHub's device flow, which needs no client secret and no exchange service at all. Uniq shows a short code, GitHub approves it in any browser, and the app polls for the token (no Worker involved).
- Sync categories with tombstones: Bookmarks, History (latest 1,000), Open Tabs, Passwords & Autofill, and Settings, merged by id and `updatedAt` so deletions propagate. Pushes are debounced by 3 seconds; pulls happen at startup, on window focus, and every 45 seconds.
- No sync passphrase: the first sync creates a random AES-256-GCM key, keeps a copy sealed with the Android Keystore, and writes it into the account's private Gist manifest. Signing in with GitHub on any device is the only step; there is nothing to choose, remember or type.
- Tabs from other devices lists open tabs per synced device, and Send to your devices (long-press the address bar) delivers a tab that opens on the target device.
- The Devices screen lists this device and every other synced one with its platform, last-seen time and open tabs. Each entry can be removed: that writes a tombstone, pushes it, drops tabs queued for that device, and makes the removed device sign itself out on its next pull. Devices that stop syncing for 30 days drop off the list on their own.
- Sync health shows only recorded facts: status, last synced, last upload, uploaded and downloaded size, device count, passwords state, and the Gist link.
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

The app version in this source is `1.6.7` (`versionCode` 18). The live Worker still advertises `1.2.1`, and its `downloadUrl` remains a placeholder; the Worker has not been changed. To test a forced upgrade after installing `1.6.0`, publish a Worker version higher than `1.6.1` and set a working APK URL.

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

## GitHub sync setup

The device-flow option requires **Enable Device Flow** to be ticked on the same GitHub OAuth app; without it GitHub answers the code request with 404. Sync uses the public OAuth client id (`Ov23li6Z4OndP3Z85mEW`), the `gist` scope, and a private Gist named `browser-sync-v1.json`. Sign-in opens GitHub in the browser using authorization code + PKCE and returns through `com.uniqbrowser://oauth/callback`; users do not enter a device code.

Before using OAuth sign-in, deploy the Worker under [`cloudflare/uniq-github-oauth`](cloudflare/uniq-github-oauth/README.md), add the OAuth app's client secret in Cloudflare as the Worker secret `GITHUB_CLIENT_SECRET`, and set the GitHub OAuth app's **Authorization callback URL** to exactly `com.uniqbrowser://oauth/callback`. Never add the secret to this repository or the APK.

The Worker at `https://uniq-github-oauth.tipuraihanff.workers.dev/exchange` is used only to exchange the short-lived authorization code for an access token. Sync data and all Gist operations (bookmarks, history, settings, tabs, and encrypted password-vault data) continue to go directly from the app to GitHub's API. Requests run in the app process, not from page JavaScript. The Gist is private to the user's GitHub account.

Data written to the Gist:

- `meta` with `schemaVersion` and `lastSyncedAt`
- `bookmarks` with `id`, `parentId`, `title`, `url`, `isFolder`, `updatedAt`, `deleted`
- `history` with `id`, `url`, `title`, `visitedAt`, `visitCount` (capped at 1,000)
- `devices` keyed by device id with `deviceName`, `platform`, `lastActiveAt`, `openTabs`
- `sharedTabs` for Send to your devices
- `settings` with theme, homepage, search engine, ad blocking, custom flags
- `encryptedVault` (legacy), Base64 of salt + IV + AES-GCM ciphertext of `{ passwords, autofill }`

Version 2 sync writes one file per collection (`bookmarks.enc`, `history.enc`, `tabs.enc`, `settings.enc`, `passwords.enc`) plus `uniq-sync-manifest.json`, which holds the device registry, the per-collection timestamps and the account's sync key. Every collection file is AES-256-GCM ciphertext. The key is generated on the first sync and stored in that manifest as well as sealed with the Android Keystore on each device, so GitHub sign-in is the only credential. Anyone who can read the private Gist (which needs the account's token) can read the key, so the Gist must stay secret and account-scoped.

## What is still missing

Chrome's compromised-password checking needs Google's breach service, so Uniq does not claim it. There is no background sync service: pulls happen while the browser is open (startup, focus, and every 45 seconds).

## Important limits

The platform web view does not expose the full network-request metadata available to a browser extension. Unavailable resource types are inferred from `Sec-Fetch-Dest` and `Accept` headers, so some type-specific filter rules may be less precise. Platform callbacks also do not cover every browser-internal or non-HTTP mechanism. Filter lists start from a bundled snapshot and refresh silently from a commit-pinned Brave `adblock-rust` snapshot when an unmetered Wi-Fi or Ethernet connection is available; the last working rules stay active if the update fails. Release signing is upgrade-compatible only while the persistent keystore secrets above are configured. A run without them falls back to a throwaway key, and an APK signed that way cannot update an existing install: uninstall the old APK first in that case. Nothing is published to a Play Store key; this project ships APKs directly.

See [technical notes](docs/TECHNICAL_NOTES.md), [filter-list attribution](docs/FILTER-LISTS.md), and [third-party notices](THIRD_PARTY_NOTICES.md).
