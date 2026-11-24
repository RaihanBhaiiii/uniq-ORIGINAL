# Technical notes

## Webvium reference

Webvium's official browser page describes a lightweight dark interface with search, shortcuts, a tab sheet, and a built-in protection panel. The official site says the Android browser source has been private since 2020, so this project recreates visible design cues rather than copying its browser code. The older `johnoye742/Webvium` GitHub repository is not the current browser UI source. Sources: [Webvium Browser](https://www.webvium.com/browser), [Webvium home page](https://www.webvium.com/), [older public repository](https://github.com/johnoye742/Webvium).

## Brave engine and Android path

The app pins the `adblock` crate at version 0.13.6 from [Brave's adblock-rust project](https://github.com/brave/adblock-rust). Its documented engine API supports network blocking, cosmetic filtering, resource replacements, uBlock-syntax extensions, and native Rust use. The app builds a thread-safe engine configuration and calls the engine from the navigation delegate (`onLoadRequest`, `onSubframeLoadRequest`) and from the extension's page bundle, so top-level navigations, frames and page cosmetic rules are all filtered with the same lists.

Pages are rendered by the Gecko engine through GeckoView 143 (`org.mozilla.geckoview:geckoview`), not by the Android WebView. GeckoSession has no direct script-evaluation entry point, so page integration runs through a built-in Gecko extension installed from `app/src/main/assets/uniq/`: its manifest declares a `document_start` content script, `content.js` asks the app for the page bundle with native messaging and evaluates it in the page world, and `background.js` compiles the bundled Brave filter text into blocking `webRequest` rules that cancel matching requests of every resource type before they load. The app still calls the Rust engine for the page bundle (cosmetic CSS, scriptlets, userscripts, popup guard) and for main-frame/iframe decisions in `GeckoSession.NavigationDelegate`. Playback, download and immersive requests travel back from the page through `window.postMessage`, the content script and the extension's message delegate. Each tab owns a `GeckoSession`, which is what keeps back navigation and cached pages inside the tab. Sources: [GeckoView API](https://mozilla.github.io/geckoview/javadoc/mozilla-central/org/mozilla/geckoview/GeckoSession.html), [WebExtension API](https://mozilla.github.io/geckoview/javadoc/mozilla-central/org/mozilla/geckoview/WebExtension.html).

## Verification boundary

The automated Rust smoke test uses the same bundled Brave filter text and resource JSON as the app and checks a known ad request. This verifies the engine/list match path, but it is not a full device or site-compatibility test. Android CI separately compiles the two native ABIs and assembles one release APK per ABI (no universal APK) with Android SDK platform 36. The CI artifact should be inspected before claiming a successful build.
