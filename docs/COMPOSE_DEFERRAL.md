# Compose deferral note (v1.4.0)

## Why Compose was not added in 1.4.0

Jetpack Compose was not adopted in this release, deliberately:

1. **The app is a plain `Activity`, not `AppCompat`.**
   `BrowserActivity` (9,519 lines in 1.3.0) extends
   `android.app.Activity` and builds its entire UI programmatically
   with framework `View`s — toolbar, address bar, tab switcher,
   settings sidebar, panels, overlays. Compose needs a
   `ComponentActivity` (or `AppCompatActivity`) host and a
   `setContent { }` entry point. Adopting it would mean changing the
   activity base class and the way every screen is hosted, not adding
   a library.
2. **Plugin + BOM coupling.** Compose needs the Compose compiler
   plugin (`org.jetbrains.kotlin.plugin.compose`) pinned to Kotlin
   2.0.21, plus a Compose BOM whose library versions must agree
   with each other and with the compiler. Like Room/KSP (see
   `docs/ROOM_MIGRATION.md`), that is a build-time coupling that
   this workstream could not verify — no local Gradle build was
   available, only CI.
3. **No incremental payoff in 1.4.0.** The 1.4.0 UI work (sibling
   streams) is incremental — new panels, animations, and polish on
   the existing programmatic UI. Rewriting any of it in Compose
   would be a parallel rewrite of working code for no user-visible
   gain in this release, and a mixed Compose/View codebase would
   leave two UI systems to maintain.

## The safe path if Compose is adopted later

1. **Do it in a release of its own** (or as the first change of a
   release), with a local build verified before anything else lands.
   Do not bundle it with feature work.
2. **Change the base class first, alone:** make `BrowserActivity`
   extend `ComponentActivity`, keep every existing programmatic
   `View` exactly as it is, and confirm the app still builds and
   behaves identically. `ComponentActivity` is in
   `androidx.activity:activity` (already transitively present via
   `androidx.core`); no Compose dependency is needed for this step.
3. **Add the plugin + BOM second:** apply
   `org.jetbrains.kotlin.plugin.compose` (version matching the
   Kotlin version in use at the time) and
   `androidx.compose:compose-bom:<current>` with
   `implementation(platform(...))`, then `ui`, `material3` (only if
   Material 3 is actually wanted — the app currently uses no
   Material/AppCompat theming, so this is a design decision, not a
   default), and `ui-tooling-preview` for previews.
4. **Migrate one self-contained screen first** — a good candidate
   is a single settings panel or the "Recently closed" panel — via
   `ComposeView` embedded in the existing view hierarchy, or a
   `setContent` screen reached from the existing navigation. Keep
   the rest of the app in Views. Migrate further screens only after
   the first one has shipped and been exercised.
5. **Do not mix state systems at the boundary:** a Compose screen
   should take plain data in and emit callbacks out; the existing
   stores (`store/HistoryStore`, `store/BookmarkStore`,
   `store/TabSessionStore`) are already plain-Kotlin APIs and need
   no changes to be consumed from Compose (via `collectAsState`
   / `remember` over a snapshot, or a simple state holder).
6. **Keep the programmatic theme:** the app's colours are computed
   in code today (light/dark/system themes). A Compose migration
   must carry those values into a `CompositionLocal` / theme object
   rather than adopting Material defaults silently, or the app will
   change appearance in the same release.

## What 1.4.0 does instead

The 1.4.0 UI work stays on the existing stack: framework Views,
`androidx.dynamicanimation:dynamicanimation:1.1.0` and
`com.airbnb.android:lottie:6.6.7` for motion. Nothing in this release
prevents a later Compose adoption — and the persistence layer added
in 1.4.0 is Compose-neutral by design.
