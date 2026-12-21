# Technical notes

## Webvium reference

Webvium's official browser page describes a lightweight dark interface with search, shortcuts, a tab sheet, and a built-in protection panel. The official site says the Android browser source has been private since 2020, so this project recreates visible design cues rather than copying its browser code. The older `johnoye742/Webvium` GitHub repository is not the current browser UI source. Sources: [Webvium Browser](https://www.webvium.com/browser), [Webvium home page](https://www.webvium.com/), [older public repository](https://github.com/johnoye742/Webvium).

## Brave engine and Android path

The app pins the `adblock` crate at version 0.13.6 from [Brave's adblock-rust project](https://github.com/brave/adblock-rust). Its documented engine API supports network blocking, cosmetic filtering, resource replacements, uBlock-syntax extensions, and native Rust use. The app builds a thread-safe engine configuration and calls `Engine::check_network_request` from `WebViewClient.shouldInterceptRequest`.

Android documents that `shouldInterceptRequest` is available from API 21, runs off the UI thread, and can return a `WebResourceResponse` instead of allowing WebView to load the request. That supports the app's API 24 minimum and direct request blocking. AndroidX WebKit's document-start script API is feature-checked at runtime; older system WebViews fall back to after-load cosmetic/scriptlet injection. Sources: [Android WebViewClient API](https://developer.android.com/reference/android/webkit/WebViewClient), [AndroidX WebViewCompat API](https://developer.android.com/reference/androidx/webkit/WebViewCompat).

## Verification boundary

The automated Rust smoke test uses the same bundled Brave filter text and resource JSON as the app and checks a known ad request. This verifies the engine/list match path, but it is not a full device or site-compatibility test. Android CI separately compiles the two native ABIs and assembles the actual APK. The CI artifact should be inspected before claiming a successful build.

## Telegram Cloud Sync architecture

History sync uses Telegram MTProto through a prebuilt TDLib AAR (`com.github.capullo-tech:lib-tdlib-android`, TDLib 1.8.x, minSdk 23). TDLib is wrapped by `telegram/TelegramTdlibClient.kt`: one client per process and browser profile, a coroutine request wrapper with timeouts, and shared update flows for upload and download completion. The TDLib database key is random and sealed with the Android Keystore (`telegram/TelegramSecretStore.kt`); the TDLib session restores automatically while that key remains valid.

The pure-Kotlin engine in `telegram/core/` has no Android imports, so the same code runs in the app and in JVM unit tests:

- `VaultCrypto.kt`: PBKDF2-HMAC-SHA256 (210,000 iterations, 16-byte salt) derives a key-encryption key that wraps a random 256-bit vault key with AES-256-GCM. Backups are GZIP-compressed, then encrypted with AES-256-GCM and a fresh 12-byte nonce. Files start with `UQE1`; a version byte and the nonce precede the ciphertext and 128-bit tag. Key envelopes are public JSON and contain no password or raw key.
- `BackupModels.kt`: history record validation, record fingerprint, batch payloads, versioned manifest, vault markers, `TelegramException` with `FLOOD_WAIT` parsing, and `RetryPolicy` with exponential backoff and jitter.
- `SyncQueue.kt`: persistent upload queue with attempt counts, next-attempt time and last error. Batches waiting in the queue are excluded from new uploads and retried with the same batch id, so an interrupted upload never duplicates records.
- `HistoryMerge.kt`: restore merge that never overwrites or removes existing local rows (apart from the 1,000-row cap), skips duplicate URLs and rejects invalid rows.
- `CloudHistoryEngine.kt`: `initializeVault`, `unlockVault`, `changeMasterPassword`, `syncBatch`, `restoreAll`, manifest upload and discovery. The newest usable manifest is preferred, then the pinned index, then older manifests by scan; if no manifest is usable, the index is rebuilt from batch messages. Batch checksums are verified before decryption, and corrupt or missing batches are skipped and reported.

Android integration:

- `telegram/TelegramVaultBackend.kt` implements the vault boundary on TDLib. It looks up `AppSyncVault` before creating it (saved id, main chat list, server search), waits out `FLOOD_WAIT` on creation, falls back to Saved Messages if channel creation fails, and handles upload/download completion updates.
- `telegram/TelegramSyncManager.kt` exposes `TelegramSyncState` (stage, account, vault, encryption status, auto backup, counters, progress, messages) to the Cloud Sync UI and runs all network work on `Dispatchers.IO`.
- `telegram/TelegramSyncWorker.kt` runs background backup with WorkManager (15-minute periodic work, network constraint, exponential backoff). It runs only when automatic backup is on, Telegram is already signed in and the vault key is sealed locally.
- `store/HistoryStore.kt` adds `importMissing`, which inserts only URLs not already stored, keeps original timestamps and visit counts, and applies the 1,000-row cap in one transaction. `BrowserActivity` calls `notifyHistoryChanged()` after a visit is recorded to trigger a debounced automatic backup.

Limits: full MTProto login, channel creation, uploads and downloads need a real Telegram account and network, so they are not covered by JVM tests. Those tests use an in-memory vault fake and cover encryption, wrong passwords, tamper detection, incremental sync, interrupted uploads, persistent queue retries, `FLOOD_WAIT`, manifest recovery, restore merge, duplicate prevention, key rotation and removal of the old Gist sync.

