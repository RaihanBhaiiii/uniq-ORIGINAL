# Technical notes

## Webvium reference

Webvium's official browser page describes a lightweight dark interface with search, shortcuts, a tab sheet, and a built-in protection panel. The official site says the Android browser source has been private since 2020, so this project recreates visible design cues rather than copying its browser code. The older `johnoye742/Webvium` GitHub repository is not the current browser UI source. Sources: [Webvium Browser](https://www.webvium.com/browser), [Webvium home page](https://www.webvium.com/), [older public repository](https://github.com/johnoye742/Webvium).

## Brave engine and Android path

The app pins the `adblock` crate at version 0.13.6 from [Brave's adblock-rust project](https://github.com/brave/adblock-rust). Its documented engine API supports network blocking, cosmetic filtering, resource replacements, uBlock-syntax extensions, and native Rust use. The app builds a thread-safe engine configuration and calls `Engine::check_network_request` from `WebViewClient.shouldInterceptRequest`.

Android documents that `shouldInterceptRequest` is available from API 21, runs off the UI thread, and can return a `WebResourceResponse` instead of allowing WebView to load the request. That supports the app's API 24 minimum and direct request blocking. AndroidX WebKit's document-start script API is feature-checked at runtime; older system WebViews fall back to after-load cosmetic/scriptlet injection. Sources: [Android WebViewClient API](https://developer.android.com/reference/android/webkit/WebViewClient), [AndroidX WebViewCompat API](https://developer.android.com/reference/androidx/webkit/WebViewCompat).

## Verification boundary

The automated Rust smoke test uses the same bundled Brave filter text and resource JSON as the app and checks a known ad request. This verifies the engine/list match path, but it is not a full device or site-compatibility test. Android CI separately compiles the two native ABIs and assembles the actual APK. The CI artifact should be inspected before claiming a successful build.
