# Uniq Browser

A lightweight native Kotlin Android browser using the Android System WebView and Brave's Rust adblock engine. The interface is a clean-room Chrome-style layout built from Android platform views: one top toolbar with a home button, pill-shaped address bar, new-tab button, tab count, and overflow menu, a toolbar that slides away while scrolling, a tab switcher, and a settings sidebar.

## What is included

- Android 7.0 / API 24 minimum.
- Chrome-style top toolbar only: home, address/search bar, new tab, tab-count box, and overflow menu, with a hairline divider under it. No bottom navigation bar. Back and forward live in the overflow menu and the system back button.
- The toolbar hides while scrolling down and returns when scrolling up, at the top of a page, or when the address bar is focused.
- Home screen shortcuts, tab switcher, find-in-page, share, clear-data actions, and a settings sidebar with an ad-blocking switch and a default search-engine picker (Google, DuckDuckGo, Bing, Brave Search, Startpage). The choice is remembered across launches. Blocked-request totals are not shown in the UI.
- Open tabs and the active tab are saved on pause and restored on the next launch, so a restart does not lose your pages.
- Brave `adblock-rust` 0.13.6, compiled as JNI libraries for `arm64-v8a` and `armeabi-v7a`.
- Brave-maintained network filters and Brave resource data bundled for first-run use. No uBlock Origin engine or filter-list snapshots are included.
- WebView request interception backed by the Rust engine, domain-specific cosmetic CSS, and scriptlet injection. Document-start injection is used when the installed Android System WebView supports it, plus an after-load pass on every main-frame navigation, so cosmetic rules and scriptlets follow in-site link navigation to new hosts.
- Extra hardening on top of the filter lists: generic ad-slot and ad-frame hiding, a gesture-aware `window.open` guard that drops popups the page opens without a recent user tap, and scriptlets that run once per document.
- GitHub Actions builds and signs a minified release APK with a fresh temporary key, then publishes it as a private GitHub Release asset on main-branch pushes and manual runs. Pull-request runs do not publish APKs.

## Build and test

The GitHub Actions workflow runs the Rust blocker smoke test, builds the native Android libraries, assembles the release APK, and signs and verifies it with a newly generated temporary key. Main-branch pushes and manual runs publish the APK as a uniquely tagged private GitHub Release asset; pull-request runs build and test without publishing. The APK download link is written to the Actions run summary and requires access to this private repository. The smoke test loads the same bundled Brave filter snapshot used by the app and checks that a known `doubleclick.net` ad request on a matching publisher page is blocked.

For a local Android build, use JDK 17, Android SDK platform 35, NDK 27.2.12479018, Rust stable, and `cargo-ndk`:

```sh
cargo test --manifest-path native-adblock/Cargo.toml --test blocking_smoke
cargo install cargo-ndk --locked
(cd native-adblock && cargo ndk -t arm64-v8a -t armeabi-v7a --platform 24 -o ../app/src/main/jniLibs build --release)
gradle :app:assembleDebug
```

The APK is produced at `app/build/outputs/apk/debug/app-debug.apk`.

## Important limits

Android WebView does not expose the full network-request metadata available to a browser extension. Unavailable resource types are inferred from `Sec-Fetch-Dest` and `Accept` headers, so some type-specific filter rules may not match as precisely as in Brave Browser. WebView callbacks also do not cover every browser-internal or non-HTTP mechanism. Filter data is a pinned bundled snapshot and needs a future updater/release to refresh; this first build does not silently claim live list updates. The release APK uses a temporary key generated for that CI run, not a Play Store key. Because the key changes on each run and is discarded afterward, a later build cannot update an existing installation; uninstall the old APK before installing a new one. Upgrade-compatible distribution requires a persistent signing key stored securely in CI.

See [technical notes](docs/TECHNICAL_NOTES.md), [filter-list attribution](docs/FILTER-LISTS.md), and [third-party notices](THIRD_PARTY_NOTICES.md).
