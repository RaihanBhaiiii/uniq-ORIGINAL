# Uniq Browser

A fast, private Android browser with built-in ad and tracker blocking. The interface is a clean-room Chrome-style layout: one top toolbar with a home button, pill-shaped address bar, new-tab button, tab count, and a settings button, a toolbar that slides away while scrolling, pull-to-refresh, a tab switcher, and a settings sidebar. The app is branded Uniq, with a gradient launcher icon and an "Uniq" home screen.

## What is included

- Android 7.0 / API 24 minimum.
- Chrome-style top toolbar only: home, address/search bar, new tab, tab-count box, and a settings button that opens the sidebar directly, with a hairline divider under it. No bottom navigation bar, no overflow popup menu. Back uses the system back button and gesture.
- The toolbar hides while scrolling down and returns when scrolling up, near the top of a page, or when the address bar is focused. Following a link, tapping Back/Forward, or a page finishing loading keeps the bar exactly as you left it, so a hidden bar stays hidden until you scroll up or use the address bar. The page viewport and the bar move together, so pages no longer jitter or jump while the bar collapses.
- Pull down at the top of a page to reload, with a floating refresh spinner; release past the threshold and the page reloads.
- Every tab keeps a live Gecko session, so its history and cached pages survive in-page navigation: Back restores the previous page instead of downloading it again, and popup/`target="_blank"` links load in that same tab so one history stays per tab.
- Home screen shows the Uniq mark and name plus shortcuts; the tab switcher lists open and incognito tabs.
- Settings sidebar with an ad-blocking switch, a default search-engine picker (Google, DuckDuckGo, Bing, Brave Search, Startpage), a dark-mode choice (system, light, dark), incognito tabs that never reach history or the restored session, a history list with per-entry reopening and clearing, a downloads shortcut, and clear-browsing-data. Search engine and theme are remembered across launches. Blocked-request totals are not shown in the UI.
- Downloads are handed to the Android DownloadManager and saved to the public Downloads folder, with a notification when finished.
- Uniq launcher icon: gradient tile with a white U, adaptive on Android 8+ and legacy PNGs on older devices.
- Open tabs and the active tab are saved on pause and restored on the next launch, so a restart does not lose your pages.
- The Gecko engine (GeckoView 143) renders every page; the platform WebView is not used at all.
- Ad blocking runs inside the engine: the built-in Gecko extension's blocking `webRequest` listener asks the bundled Brave adblock-rust engine about every request, so one filter snapshot cancels ads and trackers of every resource type before they load, decides main frames and iframes, and supplies the page-side rules; the app's ad-blocking switch turns it off.
- A native filtering engine compiled as JNI libraries for `arm64-v8a` and `armeabi-v7a` supplies the page-side rules: domain-specific cosmetic CSS, scriptlets, userscripts and the popup guard are injected at document start through the same extension, so they follow in-site link navigation to new hosts.
- Bundled network filter lists and resource data for first-run use.
- Extra hardening on top of the filter lists: generic ad-slot and ad-frame hiding, a gesture-aware `window.open` guard that drops popups the page opens without a recent user tap, and scriptlets that run once per document.
- GitHub Actions builds and signs a minified release **split APK per CPU architecture** (`arm64-v8a`, `armeabi-v7a`, never a universal APK) with a fresh temporary key, then publishes them as private GitHub Release assets on main-branch pushes and manual runs. Pull-request runs do not publish APKs.
- The same run publishes a GitHub Pages download page ([`site/index.html`](site/index.html)) with one button per architecture (`uniq-browser-arm64-v8a.apk`, `uniq-browser-armeabi-v7a.apk`), a build number/commit/size line, and install instructions.

## Build and test

The GitHub Actions workflow runs the Rust blocker smoke test, builds the native Android libraries, assembles the per-architecture release APKs, and signs and verifies each one with a newly generated temporary key. Main-branch pushes and manual runs publish both APKs as private GitHub Release assets; pull-request runs build and test without publishing. The download links are written to the Actions run summary and require access to this private repository. Main-branch runs also deploy the download page to GitHub Pages; Pages must be enabled for the repository with **Source: GitHub Actions**, and on a private repository that needs a plan that supports private Pages. The smoke test loads the same bundled Brave filter snapshot used by the app and checks that a known `doubleclick.net` ad request on a matching publisher page is blocked.

For a local Android build, use JDK 17, Android SDK platform 35, NDK 27.2.12479018, Rust stable, and `cargo-ndk`. Gradle also needs Mozilla's Maven repository for GeckoView, which [`settings.gradle.kts`](settings.gradle.kts) already declares.

```sh
cargo test --manifest-path native-adblock/Cargo.toml --test blocking_smoke
cargo install cargo-ndk --locked
(cd native-adblock && cargo ndk -t arm64-v8a -t armeabi-v7a --platform 24 -o ../app/src/main/jniLibs build --release)
gradle :app:assembleDebug
```

The debug APK is produced at `app/build/outputs/apk/debug/app-debug.apk`. Release builds are split, so `gradle :app:assembleRelease` writes `app/build/outputs/apk/release/app-arm64-v8a-release-unsigned.apk` and `app/build/outputs/apk/release/app-armeabi-v7a-release-unsigned.apk`, with no universal APK.

## Important limits

Request blocking runs through the built-in extension's blocking `webRequest` listener, which asks the bundled Brave adblock-rust engine about each request over native messaging; the same engine also resolves page-side rules (cosmetic CSS, scriptlets) and main-frame/iframe loads, so a single filter snapshot drives everything. Repeated URLs reuse the decision cached for the page, and rules that need request headers the engine does not expose are skipped. Filter data is a pinned bundled snapshot and needs a future updater/release to refresh; this build does not silently claim live list updates. Bundling Gecko makes each APK considerably larger than a WebView shell: the engine is a single ~140 MB native library per architecture, stored compressed in the APK and unpacked once at install, so expect roughly 60-90 MB per download and a larger installed size. Releases are split per CPU architecture for that reason: install the `arm64-v8a` APK first and use `armeabi-v7a` only for older 32-bit devices. Each release APK uses a temporary key generated for that CI run, not a Play Store key. Because the key changes on each run and is discarded afterward, a later build cannot update an existing installation; uninstall the old APK before installing a new one. Upgrade-compatible distribution requires a persistent signing key stored securely in CI. Release builds also skip code shrinking and obfuscation: Gecko resolves its own Java classes from native code by name, so renaming or stripping them breaks the engine while it starts. The cost is roughly a megabyte of download size. Uncaught Java exceptions are saved to an in-app crash file and shown with a Copy button on the next launch, so a crash can be reported without a PC.

See [technical notes](docs/TECHNICAL_NOTES.md), [filter-list attribution](docs/FILTER-LISTS.md), and [third-party notices](THIRD_PARTY_NOTICES.md).
