# Uniq Browser — v1.4.0 upgrade notes

Version **1.4.0** (`versionCode` 7), upgrading from 1.3.0 (`versionCode` 6).
Base commit: `db6d0a152106e25fa811e248ce784ded83b482eb` (main).

> This file documents the shipped v1.4.0 upgrade. Every section below
> describes code that is in the release; deferred items are listed under
> "Known limitations".

## Version bump (coordinator applies)

- `app/build.gradle.kts`: `versionName "1.3.0"` → `"1.4.0"`,
  `versionCode 6` → `7`.
- `README.md`: "The app version in this source is `1.3.0`
  (`versionCode` 6)" → "The app version in this source is `1.4.0`
  (`versionCode` 7)", and "To test a forced upgrade after installing
  `1.3.0`, publish a Worker version higher than `1.3.0`" →
  "…after installing `1.4.0`, publish a Worker version higher than
  `1.4.0`". Both applied by the coordinator.
- **Worker note (not changed in this repo):** the Cloudflare Worker
  still advertises `1.2.1` with a placeholder `downloadUrl` (see
  README.md, "Force updates"). The Worker lives in Cloudflare, not in
  this repository, so it must be updated separately: publish the 1.4.0
  APK, then set the Worker's `latestVersion` to `1.4.0` and
  `downloadUrl` to the real APK URL. Until that happens, devices on
  1.3.0 will not be force-upgraded to 1.4.0, and devices on 1.4.0 will
  see no newer version advertised (correct behaviour — do not point
  the Worker at 1.4.0 before the APK is published).

## Dependencies added (coordinator adds to `app/build.gradle.kts`)

Only these, plus the existing `androidx.core:core:1.16.0` and
`androidx.webkit:webkit:1.16.0`:

| Dependency | Version | Used by |
|---|---|---|
| `androidx.work:work-runtime-ktx` | 2.10.0 | Background sync (periodic + one-shot) |
| `androidx.dynamicanimation:dynamicanimation` | 1.1.0 | Animations |
| `com.airbnb.android:lottie` | 6.6.7 | Animations |
| `com.google.zxing:core` | 3.5.3 | QR |
| `org.jetbrains.kotlinx:kotlinx-coroutines-android` | 1.10.2 | Coroutines |
| `androidx.core:core-ktx` | 1.16.0 | Kotlin extensions |

No Compose, no Room/KSP, no Material/AppCompat, no Robolectric, no
new test dependencies. See `docs/ROOM_MIGRATION.md` and
`docs/COMPOSE_DEFERRAL.md` for why those two were deferred.

## Feature groups

### Group 6 — Persistence, refactor, tests, docs (this workstream)

**Activation status (important):** the SQLite stores and the
`TabSessionStore` ship in 1.4.0, but only the tab-session store is wired
into `BrowserActivity`. The history and bookmark stores are **not**
activated yet: `BrowserSyncManager` reads the `"history"` and
`"bookmarks"` prefs keys directly, so migrating those keys would make
sync see empty lists and could push deletions to other devices.
Activation is gated on switching the sync read path to the new stores,
planned for 1.5. The stores, their migration code, and their docs ship
now so that switch is a small, safe change.

**SQLite history store** (`store/HistoryStore.kt`) — ships dormant in 1.4.0 (see activation note above)

- History moves from a JSON string in SharedPreferences (key
  `"history"`, capped at 300 entries, whole list rewritten on every
  visit) to a SQLite table (`url` PRIMARY KEY, `title`, `time`,
  `visit_count`), capped at **1000 rows** — matching the "History
  (latest 1,000)" sync category the README already promised.
- Repeat visits upsert in place and bump `visit_count` instead of
  duplicating rows. `search()` adds case-insensitive title/URL search
  for the history UI. `clear()` / `delete(url)` replace the old
  prefs removal.
- One-time migration imports the legacy prefs JSON on first use and
  then clears the `"history"` key. Idempotent: `INSERT OR IGNORE`
  plus key-removal only after commit.

**SQLite bookmarks + reading list** (`store/BookmarkStore.kt`) — ships dormant in 1.4.0 (see activation note above)

- Bookmarks and reading list move from prefs keys `"bookmarks"` /
  `"reading_list"` to one table (`saved_pages`, composite PRIMARY KEY
  `(id, kind)`, `kind` = `"bookmark"` / `"reading_list"`).
- Preserved per entry: `id`, `title`, `url`, `time`, `updatedAt`,
  `deleted` tombstone, and list order (`sort_order`). The sync
  merge (by `id` + `updatedAt`, tombstones propagate deletions)
  therefore keeps working unchanged — but see "Integration points":
  the sync code must read from `BookmarkStore` instead of prefs.
- Same idempotent migration pattern as history, for both keys.

**JSON-file tab sessions** (`store/TabSessionStore.kt`)

- Saved tab groups and recently closed tabs move from prefs keys
  `"saved_tab_groups"` / `"recently_closed"` to one internal-storage
  file (`tab_sessions.json`, per-profile suffix for non-default
  profiles), written atomically (temp file + rename). Caps unchanged
  (20 groups, 20 closed tabs, newest first).
- Self-contained data classes (`SavedGroup`, `SessionTab`,
  `ClosedTab`); it does not reference BrowserActivity's private
  `SavedTabGroup` / `ClosedTab` / `Shortcut` types.
- Same idempotent migration pattern; a corrupt file reads as empty
  rather than crashing the browser.

**Pure-Kotlin refactors** (`refactor/`)

- `UrlNormalizer.kt` — the single unit-testable home for omnibox
  address resolution: URL-vs-search detection (delegates to the
  existing `UrlTools` so the two cannot drift), scheme normalisation,
  search-URL building (`resolve(input, searchQueryUrl)`), query
  encoding matching `Uri.encode` (spaces → `%20`), and a pure
  `displayHost` (no `android.net.Uri`). Also contains `HttpsOnly`,
  the pure decision core of the HTTPS-only feature: public `http://`
  URLs upgrade to `https://`; `https://`, non-http schemes, and
  local/private hosts (`localhost`, `*.local`, `10/8`, `172.16/12`,
  `192.168/16`, `127/8`, `169.254/16`, `::1`) are exempt. 1.3.0 had
  no HTTPS-only behaviour; the wired feature (setting + per-site
  exceptions) is `privacy/HttpsOnly.kt`, and the two are reconciled in
  1.4.0: `privacy.HttpsOnly.upgradeUrl` consults
  `refactor.HttpsOnly.shouldUpgrade` as the single upgrade-eligibility
  rule (local/private hosts exempt), keeping its own enabled flag and
  exception list on top. `HttpsOnlyLogicTest` pins the shipped behaviour.
- `DownloadNameHelper.kt` — pure filename sanitising (illegal /
  control characters → `_`, trailing dots/spaces stripped, 200-char
  cap with extension preserved, `"download"` fallback) and
  collision numbering (`"report (1).pdf"`, matching
  `DownloadCenter.uniqueFile` in 1.3.0) for the download auto-rename
  feature. No Android classes, no filesystem access.

**Unit tests** (`app/src/test/java/com/uniqbrowser/`)

- New: `UrlNormalizerTest.kt`, `DownloadNameHelperTest.kt`,
  `HttpsOnlyLogicTest.kt` — pure JVM, JUnit 4.13.2 only, no
  `android.*` imports, no `org.json` (not reliably available in
  local unit tests). Existing `UrlToolsTest.kt` is untouched.
- The SQLite stores and `TabSessionStore` use Android framework
  classes (`SQLiteOpenHelper`, `Context`, `org.json`) and therefore
  have no local unit tests; they are verified by the manual test
  plan below, not by mocked Android classes.

**Docs**

- This file; `docs/ROOM_MIGRATION.md` (the documented Room path);
  `docs/COMPOSE_DEFERRAL.md` (why Compose was not added).

### Group 1 — Animations & motion

- Springy toolbar hide/show (`MotionKit.springToolbar`, DynamicAnimation
  springs; the `ValueAnimator` path stays as the reduced-motion fallback).
- Tab-switcher card entrance (staggered, skipped for inactive cards) and
  swipe-to-close (`MotionKit.animateTabCardEntrance` /
  `attachSwipeToClose`); closing from a swipe re-shows the switcher.
- Staggered fade-in for overlay lists (`showOverlay` +
  `MotionKit.staggeredFadeIn`).
- Address-bar expand on entering search mode (`MotionKit.expandAddressBar`).
  The collapse on exit is intentionally skipped: `exitSearchMode` resets
  the address alpha/scale itself.
- Reader-mode crossfade between rebuilds (`MotionKit.crossfadeReader`);
  animated in-place text size is deferred (the rebuild + crossfade
  already smooths size changes).
- Elastic pull-to-refresh (`MotionKit.elasticPull`) with a spring-back
  indicator (`MotionKit.springBackIndicator`).
- Lottie splash with a gradient-U fallback (`anim/SplashScreen.kt`,
  900 ms cap, 350 ms floor, forwards the launch intent; dark-mode
  background).
- Long-press haptics on the address bar; tab-close haptics.
- Reduced-motion toggle (`uniq14_reduce_motion`) and an animations
  master toggle; both are honoured by every `MotionKit` call site.
- `DownloadProgressView` (progress ring → checkmark) and
  `ShimmerSkeletonView` ship as views but are not wired to any 1.3.0 UI
  (no download-ring or skeleton UI existed to attach them to).
- Theme crossfade (`MotionKit.themeCrossfade`) is not wired: theme
  changes call `recreate()`, which a crossfade cannot survive.

### Group 2 — Look & feel

- Material 3-style dynamic color, implemented manually (no Material /
  AppCompat dependency): wallpaper accent via `WallpaperManager`
  (`DynamicColor.accent`, off by default) and AMOLED pure-black theme
  (`DynamicColor.themeColors`, off by default), wired through the
  `bg` / `surface` / `raised` / `accent` getters.
- Predictive back: `android:enableOnBackInvokedCallback="true"` in the
  manifest. Edge-to-edge was already handled by the app's own inset
  code and is unchanged.
- Reader fonts (serif / sans / mono) and line spacing (1.0×–2.0×),
  applied to reader paragraphs (`DynamicColor.applyToReaderText`);
  the reader title keeps its serif-bold style.
- Haptics (`ui/Haptics.kt`), toggled in the sidebar.
- Home widget (`UniqWidgetProvider`, search / new tab / incognito /
  voice), app shortcuts (`res/xml/shortcuts.xml`), and a Quick
  Settings tile (`UniqTileService`) toggling the existing
  `adblock_enabled` key. The tile takes effect on the next browser
  start (the flag is only read in `loadPreferences()`).
- Better error states: `showLoadError` now uses `ErrorStates`
  (kind-specific title/copy/glyph, offline detection, same retry
  behaviour). A new sidebar section ("UNIQ 1.4") holds the toggles
  for animations, reduce motion, dynamic color, AMOLED, haptics,
  splash, HTTPS-only, Wi-Fi-only downloads, reader font, and reader
  line spacing.

### Group 3 — Browser superpowers

- Adblock stats dashboard (`stats/AdblockStats.kt`): every real block
  is counted in `shouldInterceptRequest`; totals and today's count are
  shown as a row in the safety-check panel, opening a dashboard panel
  with a master toggle.
- Picture-in-picture (`media/PictureInPictureHelper.kt`): enters PiP
  from `onUserLeaveHint` while a video plays and from the address
  menu; manifest gains `supportsPictureInPicture`.
- Background audio controls: `PlaybackService` is replaced (same
  channel `uniq_background_playback`, id 1107, `START_STICKY`,
  4-hour wake lock) with Play/Pause and Stop notification actions;
  `PlaybackControls.MediaControlReceiver` is registered in `onCreate`
  and drives page media via JavaScript, with a delayed state update
  when the page never reports back.
- QR share (`media/QrShare.kt`, ZXing core only), full-page screenshot
  (`media/ScreenshotHelper.kt`, capped at 4× viewport, saved via
  MediaStore), built-in PDF viewer (`media/PdfViewer.kt`, framework
  `PdfRenderer`, opened from the downloads list for `application/pdf`),
  and voice search (`media/VoiceSearch.kt`, speech-to-text feeding the
  existing `pickSuggestion` path, `RECORD_AUDIO` runtime grant
  requested on demand). All four are reachable from the address menu.
- Per-site desktop mode already existed in 1.3.0 and is unchanged.

### Group 4 — Privacy & security

- HTTPS-only mode (`privacy/HttpsOnly.kt`, off by default): upgrades
  `http://` navigations in `navigate()` and `shouldOverrideUrlLoading`
  (main frame only). Local/private hosts are always exempt via the
  single tested rule `refactor.HttpsOnly.shouldUpgrade` (see Group 6);
  the scheme check is case-insensitive and the original URL casing is
  preserved. Per-site exceptions are toggled in the site-permissions
  panel.
- Per-site controls (`privacy/SitePrivacy.kt`): third-party cookies,
  fingerprint reduction, and clear-on-exit, toggled per host in the
  site-permissions panel and re-applied on `createWebView` and
  `onPageStarted`. Clear-on-exit wipes cookies only once the last
  tab of a listed host closes (`CookieManager.removeAllCookies` is
  global, so per-host wiping is not possible).
- Password breach check (`privacy/BreachCheck.kt`): Have I Been Pwned
  k-anonymity — only the first 5 SHA-1 hex characters leave the
  device; the suffix match happens locally. Reached from a button in
  the passwords panel; checks all saved logins and reports a summary.
- Biometric unlock for individual tabs (`privacy/TabLock.kt`):
  framework `BiometricPrompt` (API 28+) with a Keyguard fallback
  (`REQ_TAB_UNLOCK` = 47). Tabs are locked/unlocked from the address
  menu; switching to a locked tab (and restoring one) prompts first,
  and unlocks last for the session.

### Group 5 — Sync, downloads & media

- WorkManager background sync (`sync/SyncWorker.kt`): periodic sync
  every 15 minutes (the WorkManager minimum) with a
  `NetworkType.CONNECTED` constraint, plus a one-shot sync from the
  existing "Sync now" row. No new method on `BrowserSyncManager`
  was needed (`syncNow()` / `pullNow()` / `schedulePush()` are
  already public). No manifest entry (merged from the library) and
  no new permission.
- Download scheduler (`downloads/DownloadScheduler.kt`): Wi-Fi-only
  gate at the top of `enqueueDownload` (refused with a message, no
  silent queue — there is no retry queue in 1.4.0), speed display
  helpers (`formatSpeed` / `formatBytes` / `SpeedTracker`), and
  automatic filename dedup inside `DownloadCenter.createTarget`
  (MediaStore path; the pre-29 path already deduped via
  `uniqueFile`).
- Send-to-device history (`sync/SendHistory.kt`): every sent tab is
  recorded (`recordSent` in `showSendTabPanel`). The conflict UI
  (`buildConflictPanel`, KEEP_MINE / KEEP_THEIRS / KEEP_BOTH) ships
  but is not wired: the merge path in `BrowserSyncManager` was not
  changed in 1.4.0, so there is no hook to show it from yet.

## Files added (this workstream)

```
app/src/main/java/com/uniqbrowser/store/HistoryStore.kt
app/src/main/java/com/uniqbrowser/store/BookmarkStore.kt
app/src/main/java/com/uniqbrowser/store/TabSessionStore.kt
app/src/main/java/com/uniqbrowser/refactor/UrlNormalizer.kt
app/src/main/java/com/uniqbrowser/refactor/DownloadNameHelper.kt
app/src/test/java/com/uniqbrowser/UrlNormalizerTest.kt
app/src/test/java/com/uniqbrowser/DownloadNameHelperTest.kt
app/src/test/java/com/uniqbrowser/HttpsOnlyLogicTest.kt
docs/UPGRADE_1.4.md          (this file)
docs/ROOM_MIGRATION.md
docs/COMPOSE_DEFERRAL.md
INTEGRATION_C.md            (staging root; not shipped in the APK)
```

The other workstreams add the files listed in the pull-request
description (animations, UI, stats, media, privacy, sync,
downloads). `INTEGRATION_A.md` / `INTEGRATION_B.md` /
`INTEGRATION_C.md` are staging notes and are not shipped.

The coordinator applied the wiring for this release: `BrowserActivity.kt`
(tab-session delegation only), `app/build.gradle.kts` (version bump +
dependencies), `README.md` (version + 1.4.0 features), the manifest
(splash, PiP, widget, tile, shortcuts), `PlaybackService.kt`
(replacement), `DownloadCenter.kt` (filename dedup), and
`privacy/HttpsOnly.kt` (local-host rule reconciliation).

## Integration points (summary — exact snippets in INTEGRATION_C.md)

1. `BrowserActivity`: only the `tabSessionStore` lazy field is added
   in 1.4.0, delegating `loadSavedGroups` / `saveSavedGroups` /
   `rememberClosedTab` / `loadClosedTabs` to it (mapping between the
   store's public data classes and the activity's private ones) and
   routing the recently-closed "Clear list" action to
   `tabSessionStore.clearClosed()`. `historyStore` / `bookmarkStore`
   fields and the `loadHistory` / `recordHistory` / `clearHistory` /
   `loadSavedPages` / `saveSavedPages` delegation are **not** applied
   (see the activation note under Group 6): history and bookmarks
   still live in SharedPreferences in 1.4.0 exactly as in 1.3.0.
2. Sync (`sync/BrowserSyncManager.kt`): it still reads bookmarks and
   history from the prefs JSON in 1.4.0, and the stores are not
   activated, so there is no divergence to reconcile in this release.
   The planned 1.5 switch must move the sync reads to `BookmarkStore`
   / `HistoryStore` (or to the activity's delegated loaders) **before**
   the migration is enabled; enabling migration first would make sync
   see empty lists after the first run and could push deletions to
   other devices. **This is the highest-risk integration point for
   1.5 — verify explicitly before that release.**
3. Downloads (sibling stream): call `DownloadNameHelper.sanitize`
   then `uniqueName` before creating the target file; keep
   `DownloadCenter.uniqueFile` as the final filesystem guard — the
   numbering schemes agree, so a double application is harmless
   (it would only add a suffix if the file actually exists).
4. Privacy: `HttpsOnly.upgradeUrl` is wired into `navigate()` and
   `shouldOverrideUrlLoading`, with a sidebar toggle and per-site
   exceptions in the site-permissions panel; local hosts stay on
   http by design (see Group 4).
5. After the 1.4.0 tab-session migration, nothing reads the prefs
   keys `"saved_tab_groups"` / `"recently_closed"` any more. The
   `"history"`, `"bookmarks"`, and `"reading_list"` keys are still
   read by the activity and by sync in 1.4.0. Passwords
   (`"saved_passwords"`), site decisions, shortcuts, open tabs, and
   custom downloads are **not** migrated in 1.4.0 and stay in
   SharedPreferences.

## How to test manually

Unit tests (CI):

```
./gradlew :app:testDebugUnitTest
```

Expect the existing `UrlToolsTest` plus the three new test classes
to pass. No emulator or device is needed for these.

Migration — tab sessions (do this on a device / profile that has 1.3.0 data):

1. Install 1.3.0, save a tab group, close a tab.
2. Install 1.4.0 over it (same signing key) and launch.
3. Saved tab groups and Recently closed show the same entries.
4. Kill the app and relaunch: nothing is duplicated and nothing is
   lost (migration runs once; the second launch is a no-op).
5. Close another tab: it appears in Recently closed immediately and
   survives a restart. Clear the Recently closed list: it empties
   and stays empty after relaunch.

History and bookmark migration is NOT active in 1.4.0 (see the
activation note under Group 6): history and bookmarks behave exactly
as in 1.3.0, and the SQLite migration for them is tested when the
sync read-path switch lands in 1.5.

Corrupt-data check (optional): with the app stopped, corrupting
`tab_sessions.json` is not directly possible without root; instead
verify the code path by inspection — a corrupt file reads as empty
rather than crashing the browser.

HTTPS-only (enable it in the sidebar under "UNIQ 1.4" first — it is
off by default):

1. Open `http://example.com` — loads as `https://example.com`.
2. Open `http://localhost:8080` and `http://192.168.1.1` — stay on
   http.
3. Open an `https://` URL — unchanged.
4. Except a site in its site-permissions panel — it stays on http.

Download auto-rename (wired into `DownloadCenter.createTarget`):

1. Download a file twice into the same folder — the second copy is
   named `name (1).ext`, not overwritten.
2. Enable Wi-Fi-only downloads in the sidebar, turn Wi-Fi off, and
   start a download — it is refused with a message instead of
   starting on mobile data.

## Known limitations

- The SQLite stores and `TabSessionStore` have no automated tests:
  they depend on Android framework classes, and Robolectric was
  explicitly out of scope for 1.4.0. They are covered by the manual
  plan above.
- Tab-session migration is lazy (first read/write of the store). If
  the user never opens saved groups or Recently closed, the legacy
  `"saved_tab_groups"` / `"recently_closed"` keys simply stay until
  they do; that is harmless — the data is still imported when first
  needed. History/bookmark migration is not enabled in 1.4.0 at all
  (see integration point 2).
- Migration reads the legacy data through the *active* profile's
  prefs. Switching profiles before first launch of 1.4.0 migrates
  only the active profile's data; other profiles migrate when they
  become active. This matches how 1.3.0 scoped the data.
- History search (`HistoryStore.search`) is a `LIKE` query over the
  table; it is fine at 1000 rows and is not a full-text index.
- `TabSessionStore` keeps the JSON-document shape rather than a
  database because the data is tiny (≤ 20 groups, ≤ 20 closed tabs)
  and is always read/written whole.
- Passwords, site decisions, shortcuts, open tabs, and custom
  downloads remain JSON in SharedPreferences in 1.4.0. They are
  candidates for the same treatment in a later release, not this one.
- The Worker / force-update flow is unchanged (see "Worker note"
  above). The version bump alone does not deliver the update to
  installed devices.
