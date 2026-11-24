package com.uniqbrowser

import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.content.res.Configuration
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.SpannableString
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.LruCache
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.StorageController
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebResponse
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.concurrent.thread

class BrowserActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("uniq_prefs", Context.MODE_PRIVATE) }

    private var themeMode = THEME_SYSTEM
    @Volatile
    private var blockerEnabled = true

    private val darkMode: Boolean
        get() = when (themeMode) {
            THEME_DARK -> true
            THEME_LIGHT -> false
            else -> (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        }

    private val bg: Int get() = if (darkMode) Color.rgb(32, 33, 36) else Color.WHITE
    private val surface: Int get() = if (darkMode) Color.rgb(48, 50, 54) else Color.rgb(241, 243, 244)
    private val raised: Int get() = if (darkMode) Color.rgb(63, 66, 71) else Color.rgb(232, 234, 237)
    private val fg: Int get() = if (darkMode) Color.rgb(232, 234, 237) else Color.rgb(32, 33, 36)
    private val muted: Int get() = if (darkMode) Color.rgb(154, 160, 166) else Color.rgb(95, 99, 104)
    private val accent: Int get() = if (darkMode) Color.rgb(138, 180, 248) else Color.rgb(26, 115, 232)
    private val omnibox: Int get() = if (darkMode) Color.rgb(62, 65, 71) else Color.rgb(233, 236, 246)
    private val divider: Int get() = if (darkMode) Color.rgb(60, 64, 67) else Color.rgb(232, 234, 237)
    private val scrim: Int get() = Color.argb(if (darkMode) 170 else 120, 0, 0, 0)
    private val incognitoPill: Int get() = if (darkMode) Color.rgb(24, 25, 27) else Color.rgb(48, 52, 58)
    private val incognitoHint: Int = Color.rgb(189, 193, 198)

    private data class SearchEngine(val name: String, val query: String)

    private val engines = listOf(
        SearchEngine("Google", "https://www.google.com/search?q="),
        SearchEngine("DuckDuckGo", "https://duckduckgo.com/?q="),
        SearchEngine("Bing", "https://www.bing.com/search?q="),
        SearchEngine("Brave Search", "https://search.brave.com/search?q="),
        SearchEngine("Startpage", "https://www.startpage.com/sp/search?query=")
    )

    private class BrowserTab(
        var title: String = "New tab",
        @Volatile var url: String = "",
        @Volatile var previousUrl: String = "",
        var view: GeckoView? = null,
        var session: GeckoSession? = null,
        var canGoBack: Boolean = false,
        var canGoForward: Boolean = false,
        var scrollY: Int = 0,
        var icon: Bitmap? = null,
        val incognito: Boolean = false
    )

    private data class HistoryEntry(val title: String, val url: String, val time: Long)

    private data class Shortcut(val label: String, val url: String)

    private data class DownloadInfo(
        val id: Long,
        val title: String,
        val status: Int,
        val progress: Int,
        val mimeType: String?,
        val localUri: Uri?
    )

    private data class UserScript(
        val id: String,
        val name: String,
        val source: String,
        val matches: List<String>,
        val enabled: Boolean
    )

    private val tabs = mutableListOf<BrowserTab>()
    private var activeTab = 0
    @Volatile
    private var blockerReady = false
    @Volatile
    private var blockerError = false
    private var geckoReady = false
    private var extensionFiltersReady = false
    private var adblockExtension: WebExtension? = null
    private var pendingUrl: String? = null
    private var searchEngine = engines.first()

    private lateinit var root: FrameLayout
    private lateinit var topBar: LinearLayout
    private lateinit var pageArea: FrameLayout
    private lateinit var address: EditText
    private lateinit var tabsButton: TextView
    private lateinit var progress: ProgressBar
    private var topBarHeight = 0
    private var toolbarHidden = false
    private var pageImmersive = false
    private var toolbarAnimator: ValueAnimator? = null
    private var toolbarAnimating = false
    private var hideAccum = 0
    private var activeOverlay: View? = null

    private var refreshIndicator: View? = null
    private var pullTracking = false
    private var pullRevealOnly = false
    private var pullStartY = 0f
    private var pullDistance = 0f

    private var pendingDownload: Array<String?>? = null
    private var shortcuts = mutableListOf<Shortcut>()
    private val faviconCache = LruCache<String, Bitmap>(64)
    private var pageFullscreen = false
    private var activityResumed = false
    private var fullscreenOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    private var playbackActive = false

    private var userScripts = mutableListOf<UserScript>()

    private lateinit var suggestPanel: LinearLayout
    private val suggestHandler = Handler(Looper.getMainLooper())
    private var suggestRunnable: Runnable? = null
    private var suggestToken = 0

    private var searchMode = false
    private var syncingAddress = false
    // Launched from a pinned "Add to Home screen" shortcut: page only, no browser UI.
    private val standaloneMode by lazy {
        intent?.getBooleanExtra(EXTRA_STANDALONE, false) == true
    }
    private var desktopSite = false
    private lateinit var contentArea: FrameLayout
    private lateinit var toolbarRow: LinearLayout
    private var homeButton: View? = null
    private var newTabButton: View? = null
    private var moreButton: View? = null
    private var searchScrim: View? = null
    private var toolbarControlsAnimator: ValueAnimator? = null
    private var suggestList: LinearLayout? = null
    private val suggestRows = mutableListOf<LinearLayout>()

    // Gecko reports its own modern Firefox user agent; plain HTTP helpers only need a
    // sensible string here.
    private val HTTP_USER_AGENT =
        "Mozilla/5.0 (Android 14; Mobile; rv:143.0) Gecko/143.0 Firefox/143.0"

    override fun onCreate(savedInstanceState: Bundle?) {
        loadPreferences()
        setTheme(
            if (darkMode) android.R.style.Theme_Material_NoActionBar
            else android.R.style.Theme_Material_Light_NoActionBar
        )
        super.onCreate(savedInstanceState)
        applySystemBars()
        window.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
        )
        buildBrowserUi()
        val startUrl = intent?.data?.toString()
        if (standaloneMode && startUrl.isNullOrBlank()) {
            finish()
            return
        }
        if (standaloneMode) {
            // Show the site name in the recents card instead of the browser name.
            intent?.getStringExtra(EXTRA_STANDALONE_NAME)?.takeIf { it.isNotBlank() }?.let { label ->
                try {
                    setTaskDescription(android.app.ActivityManager.TaskDescription(label))
                } catch (_: Throwable) {
                }
            }
        }
        if (startUrl.isNullOrBlank() && !standaloneMode) restoreSession()
        if (tabs.isEmpty()) addTab() else renderActiveTab()
        if (!startUrl.isNullOrBlank()) pendingUrl = startUrl
        startBlocker()
        maybeShowLastCrash()
    }

    // Shows the trace the crash handler saved on the previous run, so a crash can be reported
    // from the phone without a PC.
    private fun maybeShowLastCrash() {
        val trace = UniqApp.readLastCrash(this) ?: return
        if (trace.isBlank()) return
        AlertDialog.Builder(this)
            .setTitle("Last crash")
            .setMessage(trace)
            .setPositiveButton("Copy") { _, _ ->
                try {
                    getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText("Uniq crash", trace))
                    Toast.makeText(this, "Crash log copied", Toast.LENGTH_SHORT).show()
                } catch (_: Throwable) {
                }
                UniqApp.clearLastCrash(this)
            }
            .setNegativeButton("Dismiss") { _, _ -> UniqApp.clearLastCrash(this) }
            .setOnCancelListener { UniqApp.clearLastCrash(this) }
            .show()
    }

    private fun applySystemBars() {
        window.statusBarColor = bg
        window.navigationBarColor = bg
        // Rebuild the flag set from scratch so leaving a video fullscreen drops every
        // immersive/fullscreen bit and the status bar (clock, battery, wifi) comes back.
        var flags = 0
        window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        if (!darkMode) {
            flags = flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            if (Build.VERSION.SDK_INT >= 26) flags = flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
        window.decorView.systemUiVisibility = flags
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                window.insetsController?.show(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            } catch (_: Throwable) {
            }
        }
    }

    private fun buildBrowserUi() {
        root = FrameLayout(this).apply { setBackgroundColor(bg) }
        val content = FrameLayout(this).apply { setBackgroundColor(bg) }
        contentArea = content

        pageArea = FrameLayout(this).apply {
            setBackgroundColor(bg)
            clipToPadding = false
        }
        content.addView(pageArea, FrameLayout.LayoutParams(-1, -1))

        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            elevation = dp(2).toFloat()
        }

        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(6), dp(2), dp(6))
        }
        toolbarRow = toolbar
        val home = iconButton(R.drawable.ic_home) { showHome() }
        homeButton = home
        toolbar.addView(home, LinearLayout.LayoutParams(dp(42), dp(44)))

        address = EditText(this).apply {
            hint = "Search or type URL"
            setHintTextColor(muted)
            setTextColor(fg)
            textSize = 15f
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setPadding(dp(18), 0, dp(14), 0)
            background = rounded(omnibox, dp(22))
            setSelectAllOnFocus(true)
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE ||
                    event?.keyCode == KeyEvent.KEYCODE_ENTER
                ) {
                    openAddress()
                    true
                } else false
            }
        }
        toolbar.addView(address, LinearLayout.LayoutParams(0, dp(42), 1f).apply {
            leftMargin = dp(4)
            rightMargin = dp(4)
        })

        val newTab = iconButton(R.drawable.ic_add) { addTab() }
        newTabButton = newTab
        toolbar.addView(newTab, LinearLayout.LayoutParams(dp(44), dp(44)))

        tabsButton = TextView(this).apply {
            text = "1"
            textSize = 13f
            setTextColor(fg)
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = tabCountBox()
            isClickable = true
            isFocusable = true
            setOnClickListener { showTabSwitcher() }
        }
        toolbar.addView(tabsButton, LinearLayout.LayoutParams(dp(36), dp(29)).apply { rightMargin = dp(2) })

        val more = iconButton(R.drawable.ic_more_vert) { showSidebar() }
        moreButton = more
        toolbar.addView(more, LinearLayout.LayoutParams(dp(40), dp(44)))
        topBar.addView(toolbar, LinearLayout.LayoutParams(-1, -2))

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = android.content.res.ColorStateList.valueOf(accent)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(surface)
            visibility = View.GONE
        }
        topBar.addView(progress, LinearLayout.LayoutParams(-1, dp(2)))
        topBar.addView(View(this).apply { setBackgroundColor(divider) }, LinearLayout.LayoutParams(-1, 1))

        content.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        suggestPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            elevation = dp(8).toFloat()
            visibility = View.GONE
        }
        content.addView(suggestPanel, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        root.addView(content, FrameLayout.LayoutParams(-1, -1))

        val spinner = FrameLayout(this).apply {
            background = circle(if (darkMode) Color.rgb(60, 64, 67) else Color.WHITE)
            elevation = dp(3).toFloat()
            visibility = View.GONE
            addView(ProgressBar(this@BrowserActivity).apply {
                isIndeterminate = true
                indeterminateTintList = android.content.res.ColorStateList.valueOf(accent)
            }, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        }
        refreshIndicator = spinner
        root.addView(spinner, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(10)
        })

        setContentView(root)

        // Keep the keyboard down on launch: the omnibox must not take focus until the
        // user taps the search bar.
        address.clearFocus()
        root.isFocusableInTouchMode = true
        root.requestFocus()
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(root.windowToken, 0)

        topBar.post {
            topBarHeight = topBar.height
            pageArea.setPadding(0, topBarHeight, 0, 0)
            topBar.translationY = 0f
            (suggestPanel.layoutParams as? FrameLayout.LayoutParams)?.topMargin = topBarHeight
            suggestPanel.requestLayout()
            if (standaloneMode) {
                // Installed site: show the page only, with no browser chrome.
                topBar.visibility = View.GONE
                topBarHeight = 0
                pageArea.setPadding(0, 0, 0, 0)
                suggestPanel.visibility = View.GONE
            }
        }
        // Chrome-style search mode: the omnibox expands, the page dims, and the
        // suggestions list (recent sites first) slides in above the keyboard.
        address.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) enterSearchMode() else exitSearchMode()
        }
        address.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(text: Editable?) {
                if (syncingAddress) return
                updateSuggestions(text?.toString().orEmpty())
            }
        })
    }

    private fun startBlocker() {
        blockerError = false
        blockerReady = false
        geckoReady = false
        extensionFiltersReady = filtersReady
        thread(name = "brave-filter-init") {
            try {
                val filters = assets.open("filters.txt").bufferedReader(Charsets.UTF_8).use { it.readText() }
                val resources = assets.open("brave-resources.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
                val ready = NativeAdBlocker.nativeInit(filters, resources)
                runOnUiThread {
                    if (!ready) {
                        onBlockerFailed()
                        return@runOnUiThread
                    }
                    installAdblockExtension()
                }
            } catch (_: Throwable) {
                runOnUiThread { onBlockerFailed() }
            }
        }
    }

    private fun installAdblockExtension() {
        val runtime = try {
            ensureRuntime()
        } catch (_: Throwable) {
            onBlockerFailed()
            return
        }
        runtime.webExtensionController.ensureBuiltIn(
            "resource://android/assets/uniq/",
            GECKO_EXTENSION_ID
        ).accept({ extension ->
            if (extension == null) {
                onBlockerFailed()
            } else {
                adblockExtension = extension
                extensionFiltersReady = filtersReady
                extension.setMessageDelegate(
                    object : WebExtension.MessageDelegate {
                        override fun onMessage(
                            nativeApp: String,
                            message: Any,
                            sender: WebExtension.MessageSender
                        ): GeckoResult<Any>? = handleExtensionMessage(
                            tabs.getOrNull(activeTab) ?: BrowserTab(),
                            message
                        )
                    },
                    NATIVE_APP
                )
                runtime.webExtensionController.setAllowedInPrivateBrowsing(extension, true).accept({
                    geckoReady = true
                    finishGeckoStartupIfReady()
                    Handler(Looper.getMainLooper()).postDelayed(
                        { startBrowsingIfStillWaiting() },
                        4000
                    )
                }, { onBlockerFailed() })
            }
        }, { onBlockerFailed() })
    }

    // The extension is installed but has not confirmed request blocking yet. Browsing must not
    // wait forever on a startup message, so pages load and blocking joins in when it reports.
    private fun startBrowsingIfStillWaiting() {
        if (blockerReady) return
        blockerError = true
        blockerReady = true
        address.isEnabled = true
        pendingUrl?.let { url -> pendingUrl = null; navigate(url) }
        renderActiveTab()
    }

    // True only when the engine loaded and the extension confirmed request blocking, which is
    // what the settings row reports and what per-request decisions depend on.
    private fun blockingActive(): Boolean = blockerEnabled && blockerReady && extensionFiltersReady

    private fun finishGeckoStartupIfReady() {
        if (!geckoReady || !extensionFiltersReady) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            runOnUiThread { finishGeckoStartupIfReady() }
            return
        }
        blockerReady = true
        blockerError = false
        address.isEnabled = true
        pendingUrl?.let { url -> pendingUrl = null; navigate(url) }
        renderActiveTab()
    }

    private fun handleExtensionMessage(tab: BrowserTab, message: Any): GeckoResult<Any>? {
        // The extension talks to this method from a Gecko thread, and a failure while building
        // a page script must never take the browser down.
        return try {
            if (message !is JSONObject) return GeckoResult.fromValue(JSONObject())
            handleExtensionMessageUnsafe(tab, message)
        } catch (_: Throwable) {
            GeckoResult.fromValue<Any>(JSONObject())
        }
    }

    private fun handleExtensionMessageUnsafe(tab: BrowserTab, message: JSONObject): GeckoResult<Any>? {
        return when (message.optString("type")) {
            // The content script asks for the page bundle at document start.
            "page" -> {
                val url = message.optString("url", tab.url)
                GeckoResult.fromValue(
                    JSONObject()
                        .put("script", buildPageScript(url))
                        .put("blocking", blockerEnabled)
                )
            }
            // The engine is the only thing that knows whether the Brave rule set is loaded,
            // so the extension asks it rather than parsing the list a second time.
            "settings" -> GeckoResult.fromValue(
                JSONObject()
                    .put("blocking", blockerEnabled)
                    .put("ready", NativeAdBlocker.nativeIsReady())
            )
            // One decision per request from the extension's blocking webRequest listener.
            "block" -> {
                val url = message.optString("url")
                val sourceUrl = message.optString("documentUrl", tab.url)
                val requestType = message.optString("requestType", "other")
                val method = message.optString("method", "GET")
                val blocked = blockingActive() && url.isNotBlank() && isWebUrl(url) && try {
                    NativeAdBlocker.nativeShouldBlock(url, sourceUrl, requestType, method)
                } catch (_: Throwable) {
                    false
                }
                GeckoResult.fromValue(JSONObject().put("block", blocked))
            }
            "filters-ready" -> {
                val ready = message.optBoolean("ready")
                val reason = message.optString("reason")
                runOnUiThread {
                    extensionFiltersReady = ready
                    filtersReady = ready
                    if (ready) {
                        finishGeckoStartupIfReady()
                    } else {
                        android.util.Log.w(
                            "UniqProtection",
                            "Request blocking unavailable: $reason"
                        )
                        onBlockerFailed()
                    }
                }
                GeckoResult.fromValue(JSONObject())
            }
            "playing" -> {
                runOnUiThread { onPlaybackChanged(message.optBoolean("value")) }
                GeckoResult.fromValue(JSONObject())
            }
            "download" -> {
                val url = message.optString("url")
                val name = message.optString("name")
                runOnUiThread { if (url.isNotBlank()) startDownload(url, null, null, null, name) }
                GeckoResult.fromValue(JSONObject())
            }
            "scroll" -> {
                runOnUiThread { applyToolbarDelta(message.optInt("delta")) }
                GeckoResult.fromValue(JSONObject())
            }
            "immersive" -> {
                val active = message.optBoolean("value")
                runOnUiThread {
                    pageImmersive = active
                    if (active) hideToolbar() else showToolbar()
                }
                GeckoResult.fromValue(JSONObject())
            }
            else -> GeckoResult.fromValue(JSONObject())
        }
    }

    // Startup failures arrive from Gecko callbacks that may not be on the UI thread, so every
    // state change here is funnelled through the main thread.
    private fun onBlockerFailed() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            runOnUiThread { onBlockerFailed() }
            return
        }
        blockerError = true
        geckoReady = true
        // The engine can still render pages without the filter extension, so browsing stays
        // available instead of leaving the browser stuck on the home screen.
        blockerReady = true
        address.isEnabled = true
        Toast.makeText(
            this,
            "Protection filters could not load. Browsing without blocking.",
            Toast.LENGTH_LONG
        ).show()
        pendingUrl?.let { url -> pendingUrl = null; navigate(url) }
        renderActiveTab()
    }

    private fun addTab(incognito: Boolean = false) {
        tabs.add(BrowserTab(incognito = incognito))
        activeTab = tabs.lastIndex
        renderActiveTab()
        if (incognito) {
            Toast.makeText(this, "Incognito tab — nothing is saved to history", Toast.LENGTH_SHORT).show()
        }
    }

    private fun renderActiveTab() {
        if (tabs.isEmpty()) {
            tabs.add(BrowserTab())
            activeTab = 0
        }
        val tab = tabs[activeTab]
        applyTabChrome(tab)
        hideRefreshIndicator()
        pageArea.removeAllViews()
        // Hidden tabs stay loaded (history, form state, cached pages) but give back memory.
        tabs.forEachIndexed { index, entry ->
            try {
                entry.session?.setActive(activityResumed && index == activeTab)
            } catch (_: Throwable) {
            }
        }
        var view = tab.view
        var attached = false
        if (view == null && tab.url.isNotBlank() && blockerReady) {
            view = createTabView(tab)
            openUrl(tab, tab.url)
            attached = true
        } else if (view != null) {
            tab.session?.setActive(activityResumed)
        }
        if (view == null || tab.url.isBlank()) {
            if (!standaloneMode) {
                pageArea.addView(buildHomePanel(), FrameLayout.LayoutParams(-1, -1))
                address.setText("")
                showToolbar()
            }
        } else {
            if (!attached) pageArea.addView(view, FrameLayout.LayoutParams(-1, -1))
            syncAddress(tab.url)
        }
        updateTabsButton()
    }

    private fun applyTabChrome(tab: BrowserTab) {
        if (!::address.isInitialized) return
        if (tab.incognito) {
            address.hint = "Incognito — search or type URL"
            address.setHintTextColor(incognitoHint)
            address.setTextColor(Color.WHITE)
            address.background = rounded(incognitoPill, dp(22))
        } else {
            address.hint = "Search or type URL"
            address.setHintTextColor(muted)
            address.setTextColor(fg)
            address.background = rounded(omnibox, dp(22))
        }
    }

    private fun updateTabsButton() {
        if (::tabsButton.isInitialized) tabsButton.text = tabs.size.toString()
    }

    private fun buildHomePanel(): View {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(bg)
            attachScrollHide(this)
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(40), dp(24), dp(28))
            setBackgroundColor(bg)
        }
        column.addView(buildWordmark(), LinearLayout.LayoutParams(-1, -2))

        if (!blockerReady) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(16), dp(18), dp(16))
                background = rounded(surface, dp(16))
            }
            card.addView(TextView(this).apply {
                text = if (blockerError) "Ad blocking failed to load" else "Starting ad blocking\u2026"
                textSize = 15f
                setTextColor(fg)
                typeface = Typeface.DEFAULT_BOLD
            })
            card.addView(TextView(this).apply {
                text = if (blockerError) "Browsing stays paused until the filter engine is ready."
                else "Preparing ad and tracker filters."
                textSize = 13f
                setTextColor(muted)
                setPadding(0, dp(6), 0, 0)
            })
            if (blockerError) {
                card.addView(TextView(this).apply {
                    text = "Retry"
                    textSize = 14f
                    setTextColor(accent)
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(0, dp(12), 0, 0)
                    isClickable = true
                    setOnClickListener { startBlocker() }
                })
            }
            column.addView(card, LinearLayout.LayoutParams(-1, -2))
        }

        val shortcutsHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(22), dp(4), dp(14))
        }
        shortcutsHeader.addView(TextView(this).apply {
            text = "SHORTCUTS"
            textSize = 11f
            setTextColor(muted)
            letterSpacing = 0.08f
        }, LinearLayout.LayoutParams(0, -2, 1f))
        shortcutsHeader.addView(TextView(this).apply {
            text = "Hold to edit"
            textSize = 11f
            setTextColor(muted)
        })
        column.addView(shortcutsHeader, LinearLayout.LayoutParams(-1, -2))
        column.addView(buildShortcutGrid(), LinearLayout.LayoutParams(-1, -2))

        column.addView(buildHomeDownloadsCard(), LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(18)
        })

        animateHomeIn(column)
        scroll.addView(column)
        return scroll
    }

    private fun ensureRuntime(): GeckoRuntime {
        runtime?.let { return it }
        // The runtime outlives the activity, so it must not hold on to it.
        val created = GeckoRuntime.create(applicationContext)
        runtime = created
        return created
    }

    private fun isWebUrl(url: String): Boolean =
        url.startsWith("http://") || url.startsWith("https://")

    private fun openExternally(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Throwable) {
        }
    }

    private fun createTabView(tab: BrowserTab): GeckoView {
        val view = GeckoView(this)
        view.setBackgroundColor(if (darkMode) Color.rgb(24, 25, 27) else Color.WHITE)
        view.setSession(openSession(tab))
        view.setOnTouchListener { _, event ->
            handlePullToRefresh(tab, event)
            false
        }
        tab.view = view
        return view
    }

    private fun geckoSessionSettings(tab: BrowserTab): GeckoSessionSettings {
        val builder = GeckoSessionSettings.Builder()
            .usePrivateMode(tab.incognito)
            .useTrackingProtection(blockerEnabled)
            .allowJavascript(true)
            // Audio and video keep running while this tab sits in the background.
            .suspendMediaWhenInactive(false)
        if (desktopSite) {
            builder.userAgentMode(GeckoSessionSettings.USER_AGENT_MODE_DESKTOP)
            builder.viewportMode(GeckoSessionSettings.VIEWPORT_MODE_DESKTOP)
        } else {
            builder.userAgentMode(GeckoSessionSettings.USER_AGENT_MODE_MOBILE)
            builder.viewportMode(GeckoSessionSettings.VIEWPORT_MODE_MOBILE)
        }
        return builder.build()
    }

    private fun openSession(tab: BrowserTab): GeckoSession {
        val session = GeckoSession(geckoSessionSettings(tab))
        session.setNavigationDelegate(object : GeckoSession.NavigationDelegate {
            override fun onLocationChange(
                session: GeckoSession,
                url: String?,
                permissions: List<GeckoSession.PermissionDelegate.ContentPermission>,
                hasUserGesture: Boolean
            ) {
                if (url == null || !isWebUrl(url)) return
                tab.url = url
                tab.title = Uri.parse(url).host ?: url
                if (tabs.getOrNull(activeTab) === tab) {
                    syncAddress(url)
                    // Chrome stays the way the user left it: following a link while the bar
                    // was scrolled away must not bring it back. Only leaving a page that
                    // forced immersive mode restores it.
                    val wasImmersive = pageImmersive
                    pageImmersive = false
                    if (wasImmersive) showToolbar()
                }
            }

            override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
                tab.canGoBack = canGoBack
            }

            override fun onCanGoForward(session: GeckoSession, canGoForward: Boolean) {
                tab.canGoForward = canGoForward
            }

            override fun onLoadRequest(
                session: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest
            ): GeckoResult<AllowOrDeny>? {
                val target = request.uri
                if (!isWebUrl(target)) {
                    val scheme = Uri.parse(target).scheme?.lowercase(Locale.ROOT).orEmpty()
                    // In-page and Gecko-internal schemes stay inside the engine.
                    if (scheme == "about" || scheme == "data" || scheme == "javascript" ||
                        scheme == "blob"
                    ) {
                        return null
                    }
                    if (scheme == "file" || scheme == "content") {
                        return GeckoResult.deny()
                    }
                    // mailto:, intent:, market: and similar links belong to another app.
                    openExternally(target)
                    return GeckoResult.deny()
                }
                if (blockerEnabled && blockerReady) {
                    val blocked = try {
                        NativeAdBlocker.nativeShouldBlock(target, tab.url, "document", "GET")
                    } catch (_: Throwable) {
                        false
                    }
                    if (blocked) return GeckoResult.deny()
                }
                return null
            }

            override fun onSubframeLoadRequest(
                session: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest
            ): GeckoResult<AllowOrDeny>? {
                val target = request.uri
                if (!isWebUrl(target) || !blockerEnabled || !blockerReady) return null
                val blocked = try {
                    NativeAdBlocker.nativeShouldBlock(target, tab.url, "subdocument", "GET")
                } catch (_: Throwable) {
                    false
                }
                return if (blocked) GeckoResult.deny() else null
            }

            // Uniq is single-window. target="_blank" links and popups load in this tab,
            // which keeps one history per tab instead of stacking windows on the page.
            override fun onNewSession(
                session: GeckoSession,
                uri: String
            ): GeckoResult<GeckoSession>? {
                if (isWebUrl(uri) && tabs.getOrNull(activeTab) === tab) {
                    Handler(Looper.getMainLooper()).post {
                        if (tab.session === session) session.loadUri(uri)
                    }
                }
                return null
            }
        })
        session.setProgressDelegate(object : GeckoSession.ProgressDelegate {
            override fun onPageStart(session: GeckoSession, url: String) {
                if (!isWebUrl(url)) return
                tab.url = url
                tab.scrollY = 0
                if (tabs.getOrNull(activeTab) === tab) {
                    syncAddress(url)
                    val wasImmersive = pageImmersive
                    pageImmersive = false
                    hideAccum = 0
                    if (wasImmersive) showToolbar()
                    progress.visibility = View.VISIBLE
                    progress.progress = 8
                }
            }

            override fun onProgressChange(session: GeckoSession, value: Int) {
                if (tabs.getOrNull(activeTab) !== tab) return
                progress.progress = value
                progress.visibility = if (value >= 100) View.GONE else View.VISIBLE
            }

            override fun onPageStop(session: GeckoSession, success: Boolean) {
                if (tabs.getOrNull(activeTab) === tab) {
                    progress.visibility = View.GONE
                    hideRefreshIndicator()
                }
                if (success && tab.url.isNotBlank() && !tab.incognito) {
                    recordHistory(tab.url, tab.title)
                }
            }
        })
        session.setScrollDelegate(object : GeckoSession.ScrollDelegate {
            override fun onScrollChanged(session: GeckoSession, scrollX: Int, scrollY: Int) {
                // A freshly loaded page drops its scroll offset back to zero. That jump is not
                // an upward scroll gesture, so it must not reveal the toolbar.
                val jumpToTop = scrollY <= 0 && tab.scrollY > 0
                val delta = scrollY - tab.scrollY
                tab.scrollY = scrollY
                if (tabs.getOrNull(activeTab) !== tab) return
                if (jumpToTop) return
                applyToolbarDelta(delta)
            }
        })
        session.setContentDelegate(object : GeckoSession.ContentDelegate {
            override fun onTitleChange(session: GeckoSession, title: String?) {
                if (!title.isNullOrBlank()) tab.title = title
            }

            override fun onFullScreen(session: GeckoSession, fullScreen: Boolean) {
                if (fullScreen) enterFullscreen() else exitFullscreen()
            }

            override fun onExternalResponse(session: GeckoSession, response: WebResponse) {
                // Gecko hands downloads and other non-renderable responses to the app.
                val disposition = response.headers.entries.firstOrNull {
                    it.key.equals("content-disposition", ignoreCase = true)
                }?.value
                val mime = response.headers.entries.firstOrNull {
                    it.key.equals("content-type", ignoreCase = true)
                }?.value?.substringBefore(';')
                startDownload(response.uri, null, disposition, mime)
            }

            // A page asking to close itself closes its tab.
            override fun onCloseRequest(session: GeckoSession) {
                val index = tabs.indexOfFirst { it.session === session }
                if (index >= 0) closeTab(index)
            }

            override fun onCrash(session: GeckoSession) {
                if (tabs.getOrNull(activeTab) !== tab) return
                Toast.makeText(this@BrowserActivity, "The page crashed — reloading", Toast.LENGTH_SHORT).show()
                session.reload()
            }
        })
        adblockExtension?.let { extension ->
            session.webExtensionController.setMessageDelegate(
                extension,
                object : WebExtension.MessageDelegate {
                    override fun onMessage(
                        nativeApp: String,
                        message: Any,
                        sender: WebExtension.MessageSender
                    ): GeckoResult<Any>? = handleExtensionMessage(tab, message)
                },
                NATIVE_APP
            )
        }
        session.open(ensureRuntime())
        session.setActive(activityResumed && tabs.getOrNull(activeTab) === tab)
        tab.session = session
        return session
    }

    private fun applyDesktopModeToSessions() {
        tabs.forEach { tab ->
            val settings = tab.session?.settings ?: return@forEach
            if (desktopSite) {
                settings.userAgentMode = GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                settings.viewportMode = GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
            } else {
                settings.userAgentMode = GeckoSessionSettings.USER_AGENT_MODE_MOBILE
                settings.viewportMode = GeckoSessionSettings.VIEWPORT_MODE_MOBILE
            }
        }
    }

    private fun setDesktopSite(enabled: Boolean) {
        desktopSite = enabled
        prefs.edit().putBoolean(KEY_DESKTOP, enabled).apply()
        applyDesktopModeToSessions()
        tabs.getOrNull(activeTab)?.takeIf { it.url.isNotBlank() }?.session?.reload()
        Toast.makeText(
            this,
            if (enabled) "Desktop site on" else "Desktop site off",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun startDownload(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        preferredName: String? = null
    ) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            Toast.makeText(this, "This link can't be downloaded", Toast.LENGTH_SHORT).show()
            return
        }
        if (url.substringBefore('?').endsWith(".user.js", ignoreCase = true)) {
            confirmUserScriptInstall(url)
            return
        }
        if (Build.VERSION.SDK_INT < 29 &&
            checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingDownload = arrayOf(url, userAgent, contentDisposition, mimeType, preferredName)
            requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_DOWNLOAD)
            return
        }
        enqueueDownload(url, userAgent, contentDisposition, mimeType, preferredName)
    }

    private fun enqueueDownload(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        preferredName: String? = null
    ) {
        try {
            val guessed = guessDownloadFileName(url, contentDisposition, mimeType)
            val preferred = preferredName?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            val name = when {
                preferred == null -> guessed
                preferred.contains('.') -> preferred
                else -> preferred + "." + guessed.substringAfterLast('.', "bin")
            }
            val request = DownloadManager.Request(Uri.parse(url)).apply {
                setTitle(name)
                setDescription("Downloading from ${Uri.parse(url).host ?: "the web"}")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setAllowedOverMetered(true)
                setAllowedOverRoaming(false)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                if (!mimeType.isNullOrBlank()) setMimeType(mimeType)
                userAgent?.takeIf { it.isNotBlank() }?.let { addRequestHeader("User-Agent", it) }
            }
            val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val id = manager.enqueue(request)
            rememberDownloadId(id)
            Toast.makeText(this, "Download started", Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
            Toast.makeText(this, "Could not start the download", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_DOWNLOAD) return
        val data = pendingDownload
        pendingDownload = null
        if (data != null && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            enqueueDownload(data[0].orEmpty(), data[1], data[2], data[3], data.getOrNull(4))
        } else {
            Toast.makeText(this, "Storage permission is needed to save downloads", Toast.LENGTH_SHORT).show()
        }
    }

    private fun handlePullToRefresh(tab: BrowserTab, event: MotionEvent) {
        val indicator = refreshIndicator ?: return
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pullTracking = tab.scrollY <= 0
                pullStartY = event.y
                pullDistance = 0f
                pullRevealOnly = toolbarHidden
            }
            MotionEvent.ACTION_MOVE -> {
                if (!pullTracking) return
                pullDistance = (event.y - pullStartY).coerceAtLeast(0f)
                if (pullRevealOnly && pullDistance > dp(24)) {
                    pageImmersive = false
                    showToolbar()
                }
                if (pullDistance > dp(6)) {
                    if (indicator.visibility != View.VISIBLE) indicator.visibility = View.VISIBLE
                    val base = if (toolbarHidden) 0f else topBarHeight.toFloat()
                    indicator.translationY = (base + pullDistance * 0.5f).coerceAtMost(base + dp(70))
                    indicator.alpha = (pullDistance / dp(140).toFloat()).coerceIn(0.35f, 1f)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val shouldReload = pullTracking && pullDistance > dp(110) && !pullRevealOnly
                pullTracking = false
                pullDistance = 0f
                if (shouldReload) {
                    tab.session?.reload()
                    Toast.makeText(this, "Reloading", Toast.LENGTH_SHORT).show()
                }
                hideRefreshIndicator()
            }
        }
    }

    private fun hideRefreshIndicator() {
        val indicator = refreshIndicator ?: return
        indicator.visibility = View.GONE
        indicator.translationY = 0f
        indicator.alpha = 1f
    }

    private fun buildInjectionScript(url: String): String {
        val css = try { NativeAdBlocker.nativeCosmeticCss(url) } catch (_: Throwable) { "" }
        val scriptlets = try { NativeAdBlocker.nativeScriptlets(url) } catch (_: Throwable) { "" }
        val cssJson = JSONObject.quote(css + "\n" + EXTRA_CSS)
        val scriptCode = if (scriptlets.isBlank()) "" else "try { $scriptlets } catch(e) {}"
        return """
            (function(){
              try {
                if (!window.__uniqHardened) {
                  window.__uniqHardened = true;
                  var gestureAt = 0;
                  var markGesture = function(){ gestureAt = Date.now(); };
                  ['pointerdown','touchstart','mousedown','keydown','click'].forEach(function(name){
                    window.addEventListener(name, markGesture, {capture:true, passive:true});
                  });
                  var realOpen = window.open;
                  window.open = function(){
                    if (Date.now() - gestureAt < 1200) return realOpen.apply(window, arguments);
                    return null;
                  };
                }
              } catch(e) {}
              if (!window.__uniqScriptlets) {
                window.__uniqScriptlets = true;
                $scriptCode
              }
              var applyUniqCss=function(){
                try {
                  var css=$cssJson;
                  if(!css) return;
                  var root=document.head||document.documentElement;
                  if(!root){document.addEventListener('DOMContentLoaded',applyUniqCss,{once:true});return;}
                  if(document.getElementById('uniq-brave-cosmetic')) return;
                  var style=document.createElement('style');style.id='uniq-brave-cosmetic';style.textContent=css;root.appendChild(style);
                } catch(e) {}
              };
              if(document.readyState==='loading') document.addEventListener('DOMContentLoaded',applyUniqCss,{once:true}); else applyUniqCss();
            })();
        """.trimIndent()
    }

    private val EXTRA_CSS = """
        ins.adsbygoogle,.adsbygoogle,[id^="google_ads_"],[id^="div-gpt-ad"],[id^="ad-slot-"],[data-ad-client],[data-ad-slot],iframe[src*="doubleclick.net"],iframe[src*="googlesyndication.com"],iframe[src*="/ads/"],.ad-slot,.ad-container,.ad-wrapper,.sponsored-ad{display:none !important;}
    """.trimIndent()

    private fun buildPageScript(url: String): String {
        val adblock = if (blockerEnabled) buildInjectionScript(url) else ""
        return BRIDGE_SCRIPT + "\n" + PLAYBACK_SCRIPT + "\n" + CHROME_SCRIPT + "\n" +
            userscriptBundle(url) + "\n" + adblock
    }

    // Gecko content scripts run in an isolated world and cannot use Android's JavascriptInterface.
    // Page-side actions are forwarded to this content script with window messages instead.
    private val BRIDGE_SCRIPT = """
        (function(){
          function send(type, values){
            try { window.postMessage(Object.assign({__uniqBrowserBridge:true,type:type},values||{}),'*'); } catch(e) {}
          }
          window.UniqPlayback={setPlaying:function(value){send('playing',{value:!!value});}};
          window.UniqChrome={
            onScrollDelta:function(delta){send('scroll',{delta:Number(delta)||0});},
            setImmersive:function(value){send('immersive',{value:!!value});}
          };
          window.UniqDownload={start:function(url,name){send('download',{url:String(url||''),name:String(name||'')});}};
        })();
    """.trimIndent()

    private val CHROME_SCRIPT = """
        (function(){
          try {
            if (window.__uniqChromeScript) return;
            window.__uniqChromeScript = true;
            var bridge = window.UniqChrome;
            if (!bridge) return;
            var shortsPattern = /\/(shorts|reel|reels|status)\//i;
            var tiktokPattern = /(^|\.)tiktok\.com$/i;
            var immersive = null;
            var check = function(){
              try {
                var active = shortsPattern.test(location.href) ||
                  (tiktokPattern.test(location.hostname) && /\/video\//i.test(location.pathname));
                if (active !== immersive) { immersive = active; bridge.setImmersive(active); }
              } catch(e) {}
            };
            var prev = new WeakMap();
            var lastDocY = window.scrollY || 0;
            var report = function(event){
              try {
                var docY = window.scrollY || document.documentElement.scrollTop || 0;
                if (docY !== lastDocY) { lastDocY = docY; return; }
                var target = event && event.target;
                if (!target || target === document || target === window) return;
                if (typeof target.scrollTop !== 'number') return;
                var previous = prev.get(target);
                if (previous === undefined) { prev.set(target, target.scrollTop); return; }
                var delta = target.scrollTop - previous;
                prev.set(target, target.scrollTop);
                if (delta !== 0) bridge.onScrollDelta(Math.round(delta));
              } catch(e) {}
            };
            window.addEventListener('scroll', report, true);
            document.addEventListener('scroll', report, true);
            setInterval(check, 700);
            check();
          } catch(e) {}
        })();
    """.trimIndent()

    private val PLAYBACK_SCRIPT = """
        (function(){
          try {
            if (window.__uniqBackgroundPlay) return;
            window.__uniqBackgroundPlay = true;
            var force = function(target, name, value){
              try { Object.defineProperty(target, name, { configurable: true, get: function(){ return value; } }); } catch(e) {}
            };
            force(Document.prototype, 'hidden', false);
            force(Document.prototype, 'visibilityState', 'visible');
            force(Document.prototype, 'webkitHidden', false);
            force(Document.prototype, 'webkitVisibilityState', 'visible');
            try {
              Object.defineProperty(document, 'hidden', { configurable: true, get: function(){ return false; } });
              Object.defineProperty(document, 'visibilityState', { configurable: true, get: function(){ return 'visible'; } });
              Object.defineProperty(document, 'onvisibilitychange', { configurable: true, get: function(){ return null; }, set: function(){} });
            } catch(e) {}
            var realAdd = EventTarget.prototype.addEventListener;
            EventTarget.prototype.addEventListener = function(type, listener, options){
              if (type === 'visibilitychange' || type === 'webkitvisibilitychange' || type === 'pagehide') return;
              return realAdd.call(this, type, listener, options);
            };
            var bridge = window.UniqPlayback;
            if (!bridge) return;
            var last = null;
            var report = function(){
              var playing = false;
              try {
                var media = document.querySelectorAll('video,audio');
                for (var i = 0; i < media.length; i++) {
                  var item = media[i];
                  if (!item.paused && !item.ended && !item.muted) { playing = true; break; }
                }
              } catch(e) {}
              if (playing === last) return;
              last = playing;
              try { bridge.setPlaying(playing); } catch(e) {}
            };
            ['play','playing','pause','ended','emptied','volumechange'].forEach(function(name){
              document.addEventListener(name, function(){ setTimeout(report, 400); }, true);
            });
            setInterval(report, 5000);
            report();
          } catch(e) {}
        })();
    """.trimIndent()

    private val USERSCRIPT_SHIM = """
        (function(){
          if (window.__uniqUserScriptShim) return;
          window.__uniqUserScriptShim = true;
          window.unsafeWindow = window;
          var store = window.localStorage;
          window.GM_addStyle = function(css){
            var style = document.createElement('style');
            style.textContent = css;
            (document.head || document.documentElement).appendChild(style);
            return style;
          };
          window.GM_setValue = function(key, value){ try { store.setItem('uniq_gm__' + key, JSON.stringify(value)); } catch(e) {} };
          window.GM_getValue = function(key, fallback){
            try { var raw = store.getItem('uniq_gm__' + key); return raw === null ? fallback : JSON.parse(raw); } catch(e) { return fallback; }
          };
          window.GM_deleteValue = function(key){ try { store.removeItem('uniq_gm__' + key); } catch(e) {} };
          window.GM_download = function(details){
            try { window.UniqDownload.start(details.url || '', details.name || ''); } catch(e) {}
          };
          window.GM_openInTab = function(url){ window.open(url, '_blank'); };
          window.GM_xmlhttpRequest = function(details){
            var options = { method: details.method || 'GET', headers: details.headers || {} };
            if (details.data) options.body = details.data;
            fetch(details.url, options).then(function(response){
              return response.text().then(function(text){
                if (details.onload) details.onload({ status: response.status, responseText: text, finalUrl: response.url });
              });
            }).catch(function(error){ if (details.onerror) details.onerror(error); });
          };
          window.GM_notification = function(title, text){ if (window.console) console.info(title + ': ' + text); };
        })();
    """.trimIndent()

    private data class SuggestItem(val label: String, val detail: String?, val url: String?)

    private fun updateSuggestions(raw: String) {
        suggestRunnable?.let { suggestHandler.removeCallbacks(it) }
        suggestRunnable = null
        val query = raw.trim()
        if (!::address.isInitialized || !address.hasFocus() || !searchMode) {
            hideSuggestions()
            return
        }
        // Chrome's empty state: recent search terms only, never history URLs.
        if (query.isEmpty()) {
            suggestToken++
            renderSuggestions(recentSuggestions(), "")
            return
        }
        val token = ++suggestToken
        val task = Runnable { fetchSuggestions(query, token) }
        suggestRunnable = task
        suggestHandler.postDelayed(task, 120)
    }

    private fun recentSuggestions(): List<SuggestItem> =
        loadRecentSearches().take(6).map { SuggestItem(it, null, null) }

    private fun historySuggestions(query: String, limit: Int): List<SuggestItem> {
        val needle = query.lowercase(Locale.ROOT)
        return loadHistory().asSequence()
            .filter {
                it.url.lowercase(Locale.ROOT).contains(needle) ||
                    it.title.lowercase(Locale.ROOT).contains(needle)
            }
            .take(limit)
            .map { SuggestItem(it.title.ifBlank { displayUrl(it.url) }, displayUrl(it.url), it.url) }
            .toList()
    }

    private fun fetchSuggestions(query: String, token: Int) {
        thread(name = "uniq-suggestions") {
            val asUrl = if (looksLikeUrl(query)) normalizeUrl(query) else null
            // Chromium's history provider matches the URL and the page title, top three.
            val local = historySuggestions(query, 3)
            val remote = try {
                querySuggestions(query)
            } catch (_: Throwable) {
                emptyList()
            }
            val seen = mutableSetOf<String>()
            val items = mutableListOf<SuggestItem>()
            // Chromium always ranks the typed text first with its default action.
            if (asUrl != null) {
                items.add(SuggestItem(asUrl, "Open site", asUrl))
                seen.add(asUrl.lowercase(Locale.ROOT))
            } else {
                items.add(SuggestItem(query, "Search ${searchEngine.name}", null))
                seen.add(query.lowercase(Locale.ROOT))
            }
            local.forEach { item ->
                val key = (item.url ?: item.label).lowercase(Locale.ROOT)
                if (seen.add(key)) items.add(item)
            }
            remote.forEach { suggestion ->
                if (seen.add(suggestion.lowercase(Locale.ROOT))) {
                    items.add(SuggestItem(suggestion, null, null))
                }
            }
            runOnUiThread {
                if (token != suggestToken || !address.hasFocus()) return@runOnUiThread
                renderSuggestions(items.take(6), query)
            }
        }
    }

    private fun suggestionEndpoint(): String = when (searchEngine.name) {
        "DuckDuckGo" -> "https://duckduckgo.com/ac/?type=list&q="
        "Bing" -> "https://api.bing.com/osjson.aspx?query="
        else -> "https://suggestqueries.google.com/complete/search?client=firefox&q="
    }

    private fun querySuggestions(query: String): List<String> {
        val connection = (URL(suggestionEndpoint() + Uri.encode(query)).openConnection() as HttpURLConnection).apply {
            connectTimeout = 4000
            readTimeout = 4000
            setRequestProperty("User-Agent", HTTP_USER_AGENT)
            setRequestProperty("Accept", "application/json")
        }
        try {
            if (connection.responseCode !in 200..299) return emptyList()
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val parsed = JSONArray(body)
            val list = parsed.optJSONArray(1) ?: return emptyList()
            val items = mutableListOf<String>()
            for (index in 0 until list.length()) {
                val value = list.optString(index).trim()
                if (value.isNotEmpty() && !items.contains(value)) items.add(value)
                if (items.size >= 6) break
            }
            return items
        } finally {
            try {
                connection.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    private fun renderSuggestions(items: List<SuggestItem>, query: String) {
        if (!::suggestPanel.isInitialized) return
        if (items.isEmpty()) {
            suggestPanel.visibility = View.GONE
            return
        }
        val list = ensureSuggestList()
        // Reuse the existing rows and only rewrite their text, so new suggestions
        // replace the old ones without rebuilding or re-fading the whole panel.
        while (suggestRows.size < items.size) {
            val row = buildSuggestionRow()
            suggestRows.add(row)
            list.addView(row, LinearLayout.LayoutParams(-1, -2))
        }
        items.forEachIndexed { index, item ->
            val row = suggestRows[index]
            val primary = row.getChildAt(0) as TextView
            val secondary = row.getChildAt(1) as TextView
            primary.text = highlightMatch(item.label, query)
            val detail = item.detail
            if (!detail.isNullOrBlank() && detail != item.label) {
                secondary.text = detail
                secondary.visibility = View.VISIBLE
            } else {
                secondary.visibility = View.GONE
            }
            row.setOnClickListener {
                val target = item.url
                if (target != null) {
                    address.clearFocus()
                    navigate(target)
                } else {
                    pickSuggestion(item.label)
                }
            }
            row.visibility = View.VISIBLE
        }
        for (index in items.size until suggestRows.size) {
            suggestRows[index].visibility = View.GONE
        }
        if (suggestPanel.visibility != View.VISIBLE) {
            suggestPanel.visibility = View.VISIBLE
            suggestPanel.alpha = 0f
            suggestPanel.animate().alpha(1f).setDuration(120).start()
        }
    }

    private fun ensureSuggestList(): LinearLayout {
        suggestList?.let { return it }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        suggestPanel.addView(list, LinearLayout.LayoutParams(-1, -2))
        suggestPanel.addView(
            View(this).apply { setBackgroundColor(divider) },
            LinearLayout.LayoutParams(-1, 1)
        )
        suggestList = list
        return list
    }

    private fun buildSuggestionRow(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(9), dp(18), dp(9))
            isClickable = true
            isFocusable = false
            foreground = selectableForeground()
        }
        row.addView(TextView(this).apply {
            textSize = 15f
            setTextColor(fg)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(-1, -2))
        row.addView(TextView(this).apply {
            textSize = 12f
            setTextColor(muted)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
            visibility = View.GONE
        }, LinearLayout.LayoutParams(-1, -2))
        return row
    }

    // Chrome bolds (and tints) the part of a suggestion that matches what was typed.
    private fun highlightMatch(text: String, query: String): CharSequence {
        val needle = query.trim()
        if (needle.isEmpty()) return text
        val start = text.lowercase(Locale.ROOT).indexOf(needle.lowercase(Locale.ROOT))
        if (start < 0) return text
        val end = (start + needle.length).coerceAtMost(text.length)
        val span = SpannableString(text)
        span.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        span.setSpan(ForegroundColorSpan(accent), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return span
    }

    private fun pickSuggestion(suggestion: String) {
        address.setText(suggestion)
        address.setSelection(suggestion.length)
        hideSuggestions()
        openAddress()
    }

    private fun hideSuggestions() {
        if (::suggestPanel.isInitialized) suggestPanel.visibility = View.GONE
        suggestToken++
        suggestRunnable?.let { suggestHandler.removeCallbacks(it) }
        suggestRunnable = null
    }

    // Chrome-style omnibox: the host is shown without the scheme or a leading "www.",
    // and the full address appears only while the field is being edited.
    private fun displayUrl(url: String): String {
        if (url.isBlank()) return ""
        return try {
            val uri = Uri.parse(url)
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            if (scheme != "http" && scheme != "https") {
                url
            } else {
                val host = uri.host?.removePrefix("www.")
                if (host.isNullOrBlank()) {
                    url
                } else {
                    val path = uri.path.orEmpty().trimEnd('/')
                    buildString {
                        append(host)
                        append(path)
                        uri.query?.takeIf { it.isNotBlank() }?.let { append('?').append(it) }
                    }
                }
            }
        } catch (_: Throwable) {
            url
        }
    }

    private fun syncAddress(url: String) {
        if (!::address.isInitialized) return
        if (address.hasFocus()) return
        syncingAddress = true
        address.setText(displayUrl(url))
        syncingAddress = false
    }

    private fun enterSearchMode() {
        if (searchMode) {
            showKeyboard()
            return
        }
        searchMode = true
        showToolbar()
        val url = tabs.getOrNull(activeTab)?.url.orEmpty()
        syncingAddress = true
        if (url.isNotBlank()) address.setText(url)
        syncingAddress = false
        address.selectAll()
        setToolbarControlsVisible(false)
        val scrim = ensureSearchScrim()
        scrim.visibility = View.VISIBLE
        scrim.animate().alpha(1f).setDuration(170).start()
        renderSuggestions(recentSuggestions(), "")
        showKeyboard()
    }

    private fun exitSearchMode() {
        hideSuggestions()
        // Closing the search bar closes the keyboard with it.
        hideKeyboard()
        if (!searchMode) return
        searchMode = false
        setToolbarControlsVisible(true)
        searchScrim?.let { scrim ->
            scrim.animate().alpha(0f).setDuration(140).withEndAction {
                if (!searchMode) scrim.visibility = View.GONE
            }.start()
        }
        val tab = tabs.getOrNull(activeTab) ?: return
        applyTabChrome(tab)
        syncAddress(tab.url)
    }

    // One animator drives every control so the bar expands/collapses in a single pass.
    // No layout transitions here: they re-animate the whole row on each visibility change.
    private fun setToolbarControlsVisible(visible: Boolean) {
        if (!::toolbarRow.isInitialized) return
        val controls = listOfNotNull(homeButton, newTabButton, tabsButton, moreButton)
        if (controls.isEmpty()) return
        val bases = controls.map { view ->
            val width = when (view) {
                homeButton -> dp(42)
                newTabButton -> dp(44)
                tabsButton -> dp(36)
                moreButton -> dp(40)
                else -> (view.layoutParams as? LinearLayout.LayoutParams)?.width ?: dp(40)
            }
            view to width
        }
        toolbarControlsAnimator?.cancel()
        controls.forEach { it.visibility = View.VISIBLE }
        bases.forEach { (view, baseWidth) ->
            (view.layoutParams as? LinearLayout.LayoutParams)?.let { params ->
                params.width = if (visible) 0 else baseWidth
                view.layoutParams = params
            }
            view.alpha = if (visible) 0f else 1f
            view.isClickable = !visible
        }
        toolbarControlsAnimator = ValueAnimator.ofFloat(
            if (visible) 0f else 1f,
            if (visible) 1f else 0f
        ).apply {
            duration = 200L
            interpolator = DecelerateInterpolator()
            addUpdateListener { animator ->
                val scale = animator.animatedValue as Float
                bases.forEach { (view, baseWidth) ->
                    (view.layoutParams as? LinearLayout.LayoutParams)?.let { params ->
                        params.width = (baseWidth * scale).toInt()
                        view.layoutParams = params
                    }
                    view.alpha = scale
                    view.isClickable = scale > 0.5f
                }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    bases.forEach { (view, baseWidth) ->
                        (view.layoutParams as? LinearLayout.LayoutParams)?.let { params ->
                            params.width = if (visible) baseWidth else 0
                            view.layoutParams = params
                        }
                        view.alpha = if (visible) 1f else 0f
                        view.visibility = if (visible) View.VISIBLE else View.GONE
                        view.isClickable = visible
                    }
                }
            })
            start()
        }
    }

    private fun ensureSearchScrim(): View {
        searchScrim?.let { return it }
        val scrim = View(this).apply {
            setBackgroundColor(if (darkMode) Color.argb(160, 0, 0, 0) else Color.argb(96, 0, 0, 0))
            alpha = 0f
            visibility = View.GONE
            isClickable = true
            setOnClickListener { address.clearFocus() }
        }
        contentArea.addView(scrim, 1, FrameLayout.LayoutParams(-1, -1))
        searchScrim = scrim
        return scrim
    }

    private fun openAddress() {
        val raw = address.text.toString().trim()
        if (raw.isEmpty()) return
        val target = resolveAddress(raw)
        // Only typed queries are remembered for the empty-state list, never page URLs.
        if (!looksLikeUrl(raw)) recordSearch(raw)
        hideKeyboard()
        address.clearFocus()
        navigate(target)
    }

    private fun looksLikeUrl(raw: String): Boolean {
        val value = raw.trim()
        if (value.startsWith("https://", true) || value.startsWith("http://", true)) return true
        return value.isNotEmpty() && !value.contains(' ') && value.contains('.') &&
            !value.startsWith(".")
    }

    private fun normalizeUrl(raw: String): String {
        val value = raw.trim()
        return if (value.startsWith("http://", true) || value.startsWith("https://", true)) {
            value
        } else {
            "https://$value"
        }
    }

    private fun resolveAddress(raw: String): String =
        if (looksLikeUrl(raw)) normalizeUrl(raw) else searchEngine.query + Uri.encode(raw)

    private fun hideKeyboard() {
        if (!::address.isInitialized) return
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(address.windowToken, 0)
    }

    private fun loadRecentSearches(): List<String> {
        val raw = prefs.getString(KEY_RECENT_SEARCHES, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            val list = mutableListOf<String>()
            for (index in 0 until array.length()) {
                val value = array.optString(index).trim()
                if (value.isNotEmpty()) list.add(value)
            }
            list
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun recordSearch(query: String) {
        val value = query.trim()
        if (value.isEmpty()) return
        val searches = loadRecentSearches()
            .filterNot { it.equals(value, ignoreCase = true) }
            .toMutableList()
        searches.add(0, value)
        val array = JSONArray()
        searches.take(RECENT_SEARCH_LIMIT).forEach { array.put(it) }
        prefs.edit().putString(KEY_RECENT_SEARCHES, array.toString()).apply()
    }

    private fun navigate(url: String) {
        hideSuggestions()
        if (!blockerReady) {
            pendingUrl = url
            return
        }
        val tab = tabs.getOrNull(activeTab) ?: run { addTab(); tabs[activeTab] }
        applyTabChrome(tab)
        // Navigating from the address bar, a bookmark or history is a deliberate chrome
        // action, so the bar comes back for it.
        showToolbar()
        address.clearFocus()
        openUrl(tab, url)
        updateTabsButton()
    }

    // Loads a page in the tab's existing GeckoSession, so its back history and the pages
    // cached in it survive: going back restores a page instead of re-downloading it.
    private fun openUrl(tab: BrowserTab, url: String) {
        tab.previousUrl = tab.url
        tab.url = url
        tab.title = Uri.parse(url).host ?: url
        val view = tab.view ?: createTabView(tab)
        tab.session?.setActive(activityResumed)
        pageArea.removeAllViews()
        pageArea.addView(view, FrameLayout.LayoutParams(-1, -1))
        syncAddress(url)
        progress.visibility = View.VISIBLE
        progress.progress = 0
        tab.session?.loadUri(url)
    }

    private fun showHome() {
        hideSuggestions()
        val tab = tabs.getOrNull(activeTab) ?: return
        tab.session?.stop()
        tab.url = ""
        tab.canGoBack = false
        tab.canGoForward = false
        tab.scrollY = 0
        renderActiveTab()
    }

    private fun goBack() {
        val tab = tabs.getOrNull(activeTab)
        if (tab?.canGoBack == true) tab.session?.goBack() else showHome()
    }

    private fun attachScrollHide(view: View) {
        view.setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
            if (topBarHeight == 0 || toolbarAnimating) return@setOnScrollChangeListener
            if (::address.isInitialized && address.hasFocus()) {
                hideAccum = 0
                showToolbar()
                return@setOnScrollChangeListener
            }
            if (scrollY <= 0) {
                hideAccum = 0
                showToolbar()
                return@setOnScrollChangeListener
            }
            val delta = scrollY - oldScrollY
            if (delta > 0) {
                hideAccum = (hideAccum + delta).coerceAtMost(dp(16))
                if (hideAccum >= dp(16) && scrollY > topBarHeight) hideToolbar()
            } else if (delta < 0) {
                hideAccum = (hideAccum + delta).coerceAtMost(0)
                if (hideAccum <= -dp(16)) showToolbar()
            }
        }
    }

    private fun showToolbar() = setToolbarHidden(false)

    private fun applyToolbarDelta(delta: Int) {
        if (topBarHeight == 0 || toolbarAnimating || pageFullscreen) return
        if (pageImmersive || !::address.isInitialized || address.hasFocus()) return
        if (delta == 0) return
        hideAccum = (hideAccum + delta).coerceIn(-dp(160), dp(160))
        if (delta > 0 && hideAccum >= dp(48)) {
            hideToolbar()
        } else if (delta < 0 && hideAccum <= -dp(48)) {
            showToolbar()
        }
    }

    private fun hideToolbar() {
        if (::address.isInitialized && address.hasFocus()) return
        setToolbarHidden(true)
    }

    private fun setToolbarHidden(hidden: Boolean) {
        if (pageFullscreen) return
        if (toolbarHidden == hidden || topBarHeight == 0) return
        val page = pageArea.getChildAt(0) ?: return
        toolbarHidden = hidden
        hideAccum = 0
        toolbarAnimator?.cancel()
        toolbarAnimating = true
        if (hidden) {
            pageArea.setPadding(0, 0, 0, 0)
            page.translationY = topBarHeight.toFloat()
            topBar.translationY = 0f
        } else {
            pageArea.setPadding(0, topBarHeight, 0, 0)
            page.translationY = -topBarHeight.toFloat()
            topBar.translationY = -topBarHeight.toFloat()
        }
        toolbarAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 190L
            interpolator = DecelerateInterpolator()
            addUpdateListener { animator ->
                val t = animator.animatedFraction
                if (hidden) {
                    topBar.translationY = -topBarHeight * t
                    page.translationY = topBarHeight * (1f - t)
                } else {
                    topBar.translationY = -topBarHeight * (1f - t)
                    page.translationY = -topBarHeight * (1f - t)
                }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    page.translationY = 0f
                    topBar.translationY = if (toolbarHidden) -topBarHeight.toFloat() else 0f
                    toolbarAnimating = false
                }
            })
            start()
        }
    }

    private fun showOverlay(overlay: View) {
        activeOverlay?.let { previous -> if (previous !== overlay) root.removeView(previous) }
        activeOverlay = overlay
        overlay.alpha = 0f
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        overlay.animate().alpha(1f).setDuration(160).start()
    }

    private fun hideOverlay(overlay: View) {
        if (activeOverlay === overlay) activeOverlay = null
        overlay.isClickable = false
        overlay.animate().alpha(0f).setDuration(120).withEndAction {
            try {
                root.removeView(overlay)
            } catch (_: Throwable) {
            }
        }.start()
    }

    private fun animatePanelIn(panel: View) {
        panel.alpha = 0f
        panel.translationY = dp(26).toFloat()
        panel.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(220)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun animateHomeIn(column: LinearLayout) {
        column.post {
            for (index in 0 until column.childCount) {
                val child = column.getChildAt(index)
                child.alpha = 0f
                child.translationY = dp(16).toFloat()
                child.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setStartDelay((index * 40).toLong())
                    .setDuration(240)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            }
        }
    }

    private fun showTabSwitcher() {
        val overlay = FrameLayout(this).apply { setBackgroundColor(scrim) }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(16), dp(18), dp(16), dp(16))
        }
        overlay.setOnClickListener { hideOverlay(overlay) }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "Tabs"
            textSize = 20f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(TextView(this).apply {
            text = "New tab"
            textSize = 14f
            setTextColor(accent)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(6), dp(12), dp(6))
            isClickable = true
            setOnClickListener {
                hideOverlay(overlay)
                addTab()
            }
        })
        header.addView(glyphButton("\u2715") { hideOverlay(overlay) }, LinearLayout.LayoutParams(dp(40), dp(40)))
        panel.addView(header, LinearLayout.LayoutParams(-1, -2))
        panel.addView(TextView(this).apply {
            text = "${tabs.size} open"
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(2), 0, dp(12))
        })

        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        tabs.forEachIndexed { index, tab ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(6), dp(12))
                background = rounded(if (index == activeTab) raised else surface, dp(14))
                isClickable = true
                setOnClickListener {
                    activeTab = index
                    hideOverlay(overlay)
                    renderActiveTab()
                }
            }
            val labels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            labels.addView(TextView(this).apply {
                text = tab.title.ifBlank { if (tab.incognito) "New incognito tab" else "New tab" }
                textSize = 14f
                setTextColor(fg)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(-1, -2))
            labels.addView(TextView(this).apply {
                text = tab.url.ifBlank { if (tab.incognito) "Incognito" else "New tab" }
                textSize = 12f
                setTextColor(muted)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(3), 0, 0)
            }, LinearLayout.LayoutParams(-1, -2))
            tab.icon?.let { icon ->
                card.addView(ImageView(this).apply {
                    setImageBitmap(icon)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { rightMargin = dp(10) })
            }
            card.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
            card.addView(glyphButton("\u2715") {
                closeTab(index)
                hideOverlay(overlay)
                if (tabs.isNotEmpty()) showTabSwitcher()
            }, LinearLayout.LayoutParams(dp(40), dp(40)))
            list.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }

        val scroll = ScrollView(this).apply { setBackgroundColor(bg) }
        scroll.addView(list)
        panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        overlay.addView(panel, FrameLayout.LayoutParams(-1, -1))
        animatePanelIn(panel)
        showOverlay(overlay)
    }

    private fun closeTab(index: Int) {
        if (tabs.size <= 1) {
            disposeTab(tabs[0])
            tabs[0] = BrowserTab()
            activeTab = 0
        } else {
            disposeTab(tabs.removeAt(index))
            activeTab = activeTab.coerceAtMost(tabs.lastIndex)
        }
        renderActiveTab()
    }

    private fun disposeTab(tab: BrowserTab) {
        tab.view?.let { view ->
            pageArea.removeView(view)
            try {
                view.releaseSession()
            } catch (_: Throwable) {
            }
        }
        tab.view = null
        val session = tab.session
        tab.session = null
        if (session != null) {
            try {
                session.stop()
                session.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun showSidebar() {
        val overlay = FrameLayout(this).apply { setBackgroundColor(scrim) }
        val panelWidth = minOf(dp(300), (resources.displayMetrics.widthPixels * 0.84f).toInt())
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(18), dp(18), dp(18), dp(12))
            elevation = dp(8).toFloat()
        }
        overlay.setOnClickListener { dismissSidebar(overlay, panel) }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "Settings"
            textSize = 20f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(glyphButton("\u2715") { dismissSidebar(overlay, panel) }, LinearLayout.LayoutParams(dp(40), dp(40)))
        panel.addView(header, LinearLayout.LayoutParams(-1, -2))

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, dp(8))
        }

        val toggleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(6), dp(10))
            background = rounded(surface, dp(14))
        }
        val toggleLabels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        toggleLabels.addView(TextView(this).apply {
            text = "Ad blocking"
            textSize = 15f
            setTextColor(fg)
        })
        toggleLabels.addView(TextView(this).apply {
            text = when {
                !blockerReady -> "Starting\u2026"
                blockerError || !extensionFiltersReady ->
                    "Filters not loaded \u2014 browsing without blocking"
                else -> "Ads and trackers are blocked"
            }
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(3), 0, 0)
        })
        toggleRow.addView(toggleLabels, LinearLayout.LayoutParams(0, -2, 1f))
        val blockerSwitch = Switch(this).apply {
            isChecked = blockerEnabled
            isEnabled = blockerReady
            setOnCheckedChangeListener { _, checked ->
                blockerEnabled = checked
                prefs.edit().putBoolean(KEY_BLOCKING, checked).apply()
                tabs.forEach { tab -> tab.session?.settings?.setUseTrackingProtection(checked) }
                tabs.getOrNull(activeTab)?.takeIf { it.url.isNotBlank() }?.session?.reload()
                Toast.makeText(
                    this@BrowserActivity,
                    if (checked) "Ad blocking on" else "Ad blocking off",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        toggleRow.addView(blockerSwitch)
        body.addView(toggleRow, LinearLayout.LayoutParams(-1, -2))

        if (!blockerReady) {
            body.addView(settingsRow("Retry ad blocking") {
                dismissSidebar(overlay, panel)
                startBlocker()
            })
        }

        val desktopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(6), dp(10))
            background = rounded(surface, dp(14))
        }
        val desktopLabels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        desktopLabels.addView(TextView(this).apply {
            text = "Desktop site"
            textSize = 15f
            setTextColor(fg)
        })
        desktopLabels.addView(TextView(this).apply {
            text = "Load the full desktop version of pages"
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(3), 0, 0)
        })
        desktopRow.addView(desktopLabels, LinearLayout.LayoutParams(0, -2, 1f))
        desktopRow.addView(Switch(this).apply {
            isChecked = desktopSite
            setOnCheckedChangeListener { _, checked -> setDesktopSite(checked) }
        })
        body.addView(desktopRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

        val engineRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isClickable = true
            background = rounded(surface, dp(14))
        }
        engineRow.addView(TextView(this).apply {
            text = "Search engine"
            textSize = 15f
            setTextColor(fg)
        })
        val engineValue = TextView(this).apply {
            text = searchEngine.name
            textSize = 12f
            setTextColor(accent)
            setPadding(0, dp(3), 0, 0)
        }
        engineRow.addView(engineValue)
        engineRow.setOnClickListener {
            val names = engines.map { it.name }.toTypedArray()
            val checked = engines.indexOfFirst { it.name == searchEngine.name }.coerceAtLeast(0)
            AlertDialog.Builder(this)
                .setTitle("Search engine")
                .setSingleChoiceItems(names, checked) { dialog, which ->
                    searchEngine = engines[which]
                    prefs.edit().putString(KEY_ENGINE, searchEngine.name).apply()
                    engineValue.text = searchEngine.name
                    dialog.dismiss()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        body.addView(engineRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

        val themeRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isClickable = true
            background = rounded(surface, dp(14))
        }
        themeRow.addView(TextView(this).apply {
            text = "Dark mode"
            textSize = 15f
            setTextColor(fg)
        })
        val themeValue = TextView(this).apply {
            text = themeName(themeMode)
            textSize = 12f
            setTextColor(accent)
            setPadding(0, dp(3), 0, 0)
        }
        themeRow.addView(themeValue)
        themeRow.setOnClickListener {
            val names = arrayOf("System default", "Light", "Dark")
            AlertDialog.Builder(this)
                .setTitle("Dark mode")
                .setSingleChoiceItems(names, themeMode) { dialog, which ->
                    prefs.edit().putInt(KEY_THEME, which).apply()
                    dialog.dismiss()
                    themeValue.text = themeName(which)
                    recreate()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        body.addView(themeRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

        body.addView(sectionLabel("BROWSER"))
        body.addView(settingsRow("Add to Home screen", "Install this site as an app icon") {
            dismissSidebar(overlay, panel)
            promptAddToHome()
        })
        body.addView(settingsRow("New incognito tab", "Nothing is saved to history") {
            dismissSidebar(overlay, panel)
            addTab(incognito = true)
        })
        body.addView(settingsRow("Add shortcut", "Pin a site to your home screen") {
            dismissSidebar(overlay, panel)
            showHome()
            showShortcutEditor(null)
        })
        val history = loadHistory()
        body.addView(settingsRow(
            "History",
            if (history.isEmpty()) "No pages yet"
            else "${history.size} page${if (history.size == 1) "" else "s"}"
        ) {
            dismissSidebar(overlay, panel)
            showHistoryPanel()
        })
        body.addView(settingsRow("Downloads", "Saved files and progress") {
            dismissSidebar(overlay, panel)
            showDownloadsPanel()
        })

        body.addView(sectionLabel("EXTENSIONS"))
        body.addView(settingsRow(
            "Userscripts",
            if (userScripts.isEmpty()) "Add your own page scripts"
            else "${userScripts.count { it.enabled }} of ${userScripts.size} active"
        ) {
            dismissSidebar(overlay, panel)
            showUserScriptsPanel()
        })

        body.addView(sectionLabel("PRIVACY"))
        body.addView(settingsRow("Clear browsing data") {
            dismissSidebar(overlay, panel)
            clearBrowsingData()
        })

        body.addView(sectionLabel("ABOUT"))
        body.addView(settingsRow("About Uniq") { showAbout() })

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(bg)
        }
        scroll.addView(body)
        panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        overlay.addView(panel, FrameLayout.LayoutParams(panelWidth, -1, Gravity.END))
        showOverlay(overlay)
        panel.translationX = panelWidth.toFloat()
        panel.animate().translationX(0f).setDuration(200).start()
    }

    private fun themeName(mode: Int): String = when (mode) {
        THEME_LIGHT -> "Light"
        THEME_DARK -> "Dark"
        else -> "System default"
    }

    private fun dismissSidebar(overlay: View, panel: View) {
        panel.animate().translationX(panel.width.toFloat()).setDuration(160).withEndAction {
            hideOverlay(overlay)
        }.start()
    }

    private fun showHistoryPanel() {
        val overlay = FrameLayout(this).apply { setBackgroundColor(scrim) }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(16), dp(18), dp(16), dp(16))
        }
        overlay.setOnClickListener { hideOverlay(overlay) }

        val history = loadHistory()
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "History"
            textSize = 20f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (history.isNotEmpty()) {
            header.addView(TextView(this).apply {
                text = "Clear"
                textSize = 14f
                setTextColor(accent)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(12), dp(6), dp(12), dp(6))
                isClickable = true
                setOnClickListener {
                    clearHistory()
                    hideOverlay(overlay)
                    showHistoryPanel()
                }
            })
        }
        header.addView(glyphButton("\u2715") { hideOverlay(overlay) }, LinearLayout.LayoutParams(dp(40), dp(40)))
        panel.addView(header, LinearLayout.LayoutParams(-1, -2))
        panel.addView(TextView(this).apply {
            text = if (history.isEmpty()) "No pages yet"
            else "${history.size} recent page${if (history.size == 1) "" else "s"}"
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(2), 0, dp(12))
        })

        if (history.isEmpty()) {
            panel.addView(TextView(this).apply {
                text = "Pages you open appear here. Incognito tabs are never saved."
                textSize = 14f
                setTextColor(muted)
                setPadding(dp(4), dp(8), dp(4), 0)
            })
        } else {
            val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            history.forEach { entry ->
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14), dp(11), dp(14), dp(11))
                    background = rounded(surface, dp(14))
                    isClickable = true
                    setOnClickListener {
                        hideOverlay(overlay)
                        navigate(entry.url)
                    }
                }
                val labels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                labels.addView(TextView(this).apply {
                    text = entry.title.ifBlank { entry.url }
                    textSize = 14f
                    setTextColor(fg)
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(-1, -2))
                labels.addView(TextView(this).apply {
                    text = entry.url
                    textSize = 12f
                    setTextColor(muted)
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(3), 0, 0)
                }, LinearLayout.LayoutParams(-1, -2))
                card.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
                card.addView(TextView(this).apply {
                    text = relativeTime(entry.time)
                    textSize = 11f
                    setTextColor(muted)
                    setPadding(dp(10), 0, 0, 0)
                })
                list.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            }
            val scroll = ScrollView(this).apply { setBackgroundColor(bg) }
            scroll.addView(list)
            panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        }

        overlay.addView(panel, FrameLayout.LayoutParams(-1, -1))
        animatePanelIn(panel)
        showOverlay(overlay)
    }

    private fun loadHistory(): MutableList<HistoryEntry> {
        val entries = mutableListOf<HistoryEntry>()
        val raw = prefs.getString(KEY_HISTORY, null) ?: return entries
        try {
            val array = JSONArray(raw)
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val url = item.optString("url")
                if (url.isBlank()) continue
                entries.add(HistoryEntry(item.optString("title"), url, item.optLong("time")))
            }
        } catch (_: Throwable) {
            entries.clear()
        }
        return entries
    }

    private fun recordHistory(url: String, title: String) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return
        try {
            val entries = loadHistory()
            entries.removeAll { it.url == url }
            val label = title.ifBlank { Uri.parse(url).host ?: url }
            entries.add(0, HistoryEntry(label, url, System.currentTimeMillis()))
            while (entries.size > HISTORY_LIMIT) entries.removeAt(entries.lastIndex)
            val array = JSONArray()
            entries.forEach { entry ->
                array.put(
                    JSONObject()
                        .put("title", entry.title)
                        .put("url", entry.url)
                        .put("time", entry.time)
                )
            }
            prefs.edit().putString(KEY_HISTORY, array.toString()).apply()
        } catch (_: Throwable) {
        }
    }

    private fun clearHistory() {
        prefs.edit().remove(KEY_HISTORY).apply()
    }

    private fun relativeTime(time: Long): String {
        if (time <= 0L) return ""
        return android.text.format.DateUtils.getRelativeTimeSpanString(
            time,
            System.currentTimeMillis(),
            android.text.format.DateUtils.MINUTE_IN_MILLIS
        ).toString()
    }

    private fun openSystemDownloads() {
        try {
            startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
        } catch (_: Throwable) {
            Toast.makeText(this, "No download manager available", Toast.LENGTH_SHORT).show()
        }
    }

    private fun buildHomeDownloadsCard(): View {
        val entries = loadDownloads()
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = rounded(surface, dp(16))
            isClickable = true
            foreground = selectableForeground()
            setOnClickListener { showDownloadsPanel() }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "Downloads"
            textSize = 15f
            setTextColor(fg)
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(TextView(this).apply {
            text = if (entries.isEmpty()) "Open"
            else "${entries.size} file${if (entries.size == 1) "" else "s"}"
            textSize = 12f
            setTextColor(accent)
        })
        card.addView(header, LinearLayout.LayoutParams(-1, -2))
        if (entries.isEmpty()) {
            card.addView(TextView(this).apply {
                text = "Files you download in Uniq show up here."
                textSize = 12f
                setTextColor(muted)
                setPadding(0, dp(6), 0, 0)
            })
        } else {
            entries.take(2).forEach { entry ->
                card.addView(TextView(this).apply {
                    text = entry.title
                    textSize = 13f
                    setTextColor(fg)
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(8), 0, 0)
                })
                card.addView(TextView(this).apply {
                    text = downloadStatusText(entry)
                    textSize = 11f
                    setTextColor(muted)
                })
            }
        }
        return card
    }

    private fun showDownloadsPanel() {
        val overlay = FrameLayout(this).apply { setBackgroundColor(scrim) }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(16), dp(18), dp(16), dp(10))
        }
        overlay.setOnClickListener { hideOverlay(overlay) }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "Downloads"
            textSize = 20f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(glyphButton("\u2715") { hideOverlay(overlay) }, LinearLayout.LayoutParams(dp(40), dp(40)))
        panel.addView(header, LinearLayout.LayoutParams(-1, -2))
        panel.addView(TextView(this).apply {
            text = "Files are saved to your Downloads folder"
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(2), 0, dp(10))
        })

        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { setBackgroundColor(bg) }
        scroll.addView(list)
        panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        panel.addView(TextView(this).apply {
            text = "Open system Downloads"
            textSize = 13f
            setTextColor(accent)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4), dp(8), 0, dp(6))
            isClickable = true
            setOnClickListener { openSystemDownloads() }
        })

        populateDownloads(overlay, list)
        scheduleDownloadsRefresh(overlay, list)
        overlay.addView(panel, FrameLayout.LayoutParams(-1, -1))
        animatePanelIn(panel)
        showOverlay(overlay)
    }

    private fun populateDownloads(overlay: View, list: LinearLayout) {
        if (activeOverlay !== overlay) return
        list.removeAllViews()
        val entries = loadDownloads()
        if (entries.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "Nothing downloaded yet. Files you save from a website appear here with their progress."
                textSize = 14f
                setTextColor(muted)
                setPadding(dp(4), dp(10), dp(4), 0)
            })
            return
        }
        entries.forEach { entry ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = rounded(surface, dp(14))
                isClickable = true
                foreground = selectableForeground()
                setOnClickListener { openDownloaded(entry) }
                setOnLongClickListener { confirmDeleteDownload(entry); true }
            }
            val top = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            top.addView(TextView(this).apply {
                text = entry.title
                textSize = 14f
                setTextColor(fg)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, -2, 1f))
            top.addView(TextView(this).apply {
                text = "\u2715"
                textSize = 16f
                setTextColor(muted)
                gravity = Gravity.CENTER
                isClickable = true
                setOnClickListener { confirmDeleteDownload(entry) }
            }, LinearLayout.LayoutParams(dp(32), dp(32)))
            row.addView(top, LinearLayout.LayoutParams(-1, -2))
            row.addView(TextView(this).apply {
                text = downloadStatusText(entry)
                textSize = 12f
                setTextColor(muted)
                setPadding(0, dp(3), 0, 0)
            })
            if (entry.status == DownloadManager.STATUS_RUNNING ||
                entry.status == DownloadManager.STATUS_PAUSED ||
                entry.status == DownloadManager.STATUS_PENDING
            ) {
                row.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 100
                    progress = entry.progress
                    progressTintList = android.content.res.ColorStateList.valueOf(accent)
                    progressBackgroundTintList = android.content.res.ColorStateList.valueOf(raised)
                }, LinearLayout.LayoutParams(-1, dp(4)).apply { topMargin = dp(8) })
            }
            list.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
    }

    private fun scheduleDownloadsRefresh(overlay: View, list: LinearLayout) {
        list.postDelayed(object : Runnable {
            override fun run() {
                if (!list.isAttachedToWindow || activeOverlay !== overlay) return
                populateDownloads(overlay, list)
                list.postDelayed(this, 1000)
            }
        }, 1000)
    }

    private fun confirmDeleteDownload(entry: DownloadInfo) {
        AlertDialog.Builder(this)
            .setTitle("Delete download?")
            .setMessage("${entry.title}\n\nThe downloaded file is removed from your device.")
            .setPositiveButton("Delete") { _, _ ->
                try {
                    (getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager)?.remove(entry.id)
                } catch (_: Throwable) {
                }
                forgetDownload(entry.id)
                Toast.makeText(this, "Download removed", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openDownloaded(entry: DownloadInfo) {
        if (entry.status != DownloadManager.STATUS_SUCCESSFUL) {
            val message = when (entry.status) {
                DownloadManager.STATUS_FAILED -> "This download failed"
                else -> "Still downloading"
            }
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            return
        }
        val mime = resolveDownloadMime(entry)
        val candidates = mutableListOf<Uri>()
        try {
            (getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager)
                ?.getUriForDownloadedFile(entry.id)
                ?.let { candidates.add(it) }
        } catch (_: Throwable) {
        }
        entry.localUri
            ?.takeIf { it.scheme?.lowercase(Locale.ROOT) != "file" }
            ?.let { if (it !in candidates) candidates.add(it) }
        mediaStoreDownloadUri(entry)?.let { if (it !in candidates) candidates.add(it) }
        if (candidates.isEmpty()) {
            candidates.add(Uri.parse("content://downloads/all_downloads/${entry.id}"))
        }
        for (uri in candidates) {
            if (launchFileView(uri, mime)) return
            if (launchFileView(uri, "*/*")) return
        }
        Toast.makeText(this, "No installed app can open this file", Toast.LENGTH_SHORT).show()
    }

    private fun launchFileView(uri: Uri, mime: String): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (intent.resolveActivity(packageManager) == null) return false
            startActivity(intent)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun resolveDownloadMime(entry: DownloadInfo): String {
        val declared = entry.mimeType?.trim()?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotBlank() && it != "application/octet-stream" && it != "binary/octet-stream" }
        if (declared != null) return declared
        return java.net.URLConnection.guessContentTypeFromName(entry.title) ?: "*/*"
    }

    private fun guessDownloadFileName(url: String, disposition: String?, mimeType: String?): String {
        val fromDisposition = Regex("(?i)filename\\*?=(?:UTF-8'')?\\\"?([^;\\\"]+)")
            .find(disposition.orEmpty())?.groupValues?.getOrNull(1)?.trim()?.let(Uri::decode)
        val pathName = Uri.parse(url).lastPathSegment?.takeIf { it.isNotBlank() }
        val name = fromDisposition ?: pathName ?: "download"
        if (name.contains('.')) return name
        val extension = when (mimeType?.substringBefore(';')?.lowercase(Locale.ROOT)) {
            "application/pdf" -> "pdf"
            "application/zip" -> "zip"
            "application/json" -> "json"
            "text/plain" -> "txt"
            "text/html" -> "html"
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "audio/mpeg" -> "mp3"
            "video/mp4" -> "mp4"
            else -> "bin"
        }
        return "$name.$extension"
    }

    private fun mediaStoreDownloadUri(entry: DownloadInfo): Uri? {
        if (Build.VERSION.SDK_INT < 29) return null
        return try {
            contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Downloads._ID),
                "${MediaStore.Downloads.DISPLAY_NAME} = ?",
                arrayOf(entry.title),
                "${MediaStore.Downloads._ID} DESC"
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    ContentUris.withAppendedId(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID))
                    )
                } else null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun loadUserScripts(): MutableList<UserScript> {
        val scripts = mutableListOf<UserScript>()
        val raw = prefs.getString(KEY_USERSCRIPTS, null) ?: return scripts
        try {
            val array = JSONArray(raw)
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val source = item.optString("source")
                if (source.isBlank()) continue
                val matches = mutableListOf<String>()
                item.optJSONArray("matches")?.let { list ->
                    for (position in 0 until list.length()) {
                        val pattern = list.optString(position)
                        if (pattern.isNotBlank()) matches.add(pattern)
                    }
                }
                scripts.add(
                    UserScript(
                        id = item.optString("id").ifBlank { "script-$index" },
                        name = item.optString("name").ifBlank { "Userscript" },
                        source = source,
                        matches = matches,
                        enabled = item.optBoolean("enabled", true)
                    )
                )
            }
        } catch (_: Throwable) {
            scripts.clear()
        }
        return scripts
    }

    private fun saveUserScripts(scripts: List<UserScript>) {
        val array = JSONArray()
        scripts.forEach { script ->
            val matches = JSONArray()
            script.matches.forEach { matches.put(it) }
            array.put(
                JSONObject()
                    .put("id", script.id)
                    .put("name", script.name)
                    .put("source", script.source)
                    .put("matches", matches)
                    .put("enabled", script.enabled)
            )
        }
        prefs.edit().putString(KEY_USERSCRIPTS, array.toString()).apply()
        userScripts = scripts.toMutableList()
    }

    // Drop the old preloaded example script from devices that already stored it.
    private fun removeExampleUserScript() {
        val scripts = loadUserScripts()
        val kept = scripts.filterNot { script ->
            script.name.equals("Universal Video Downloader", ignoreCase = true) &&
                script.source.contains("__uniqVideoDownloader")
        }
        if (kept.size != scripts.size) saveUserScripts(kept)
    }

    private fun parseUserScript(code: String, fallbackName: String): UserScript? {
        if (!code.contains("==UserScript==")) return null
        val namePattern = Regex("(?m)^\\s*//\\s*@name\\s+(.+?)\\s*$")
        val matchPattern = Regex("(?m)^\\s*//\\s*@(?:match|include)\\s+(\\S+)\\s*$")
        val name = namePattern.find(code)?.groupValues?.getOrNull(1)?.trim()
            ?.takeIf { it.isNotBlank() } ?: fallbackName
        val matches = matchPattern.findAll(code)
            .mapNotNull { result -> result.groupValues.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() } }
            .distinct()
            .toList()
        return UserScript(
            id = name.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "-").trim('-') +
                "-" + System.currentTimeMillis(),
            name = name,
            source = code,
            matches = matches,
            enabled = true
        )
    }

    private fun installUserScript(code: String, fallbackName: String) {
        val script = parseUserScript(code, fallbackName)
        if (script == null) {
            Toast.makeText(this, "That file is not a userscript", Toast.LENGTH_SHORT).show()
            return
        }
        val scripts = loadUserScripts().filterNot { it.name.equals(script.name, ignoreCase = true) }
            .toMutableList()
        scripts.add(0, script)
        saveUserScripts(scripts)
        Toast.makeText(this, "Installed ${script.name}", Toast.LENGTH_SHORT).show()
        reloadForUserScripts()
    }

    private fun reloadForUserScripts() {
        val tab = tabs.getOrNull(activeTab) ?: return
        val session = tab.session ?: return
        val url = tab.url
        if (url.isBlank()) {
            renderActiveTab()
            return
        }
        session.reload()
    }

    private fun isUserScriptActive(script: UserScript, url: String): Boolean {
        if (!script.enabled) return false
        if (script.matches.isEmpty()) return true
        return script.matches.any { pattern ->
            try {
                globToRegex(pattern).matches(url)
            } catch (_: Throwable) {
                false
            }
        }
    }

    private fun globToRegex(pattern: String): Regex {
        val trimmed = pattern.trim()
        if (trimmed == "<all_urls>") return Regex("^https?://.*")
        val separator = trimmed.indexOf("://")
        val scheme = if (separator > 0) trimmed.substring(0, separator) else "*"
        val rest = if (separator > 0) trimmed.substring(separator + 3) else trimmed
        val slash = rest.indexOf('/')
        val host = if (slash >= 0) rest.substring(0, slash) else rest
        val path = if (slash >= 0) rest.substring(slash) else "/"
        val schemePart = if (scheme == "*" || scheme == "http*" || scheme == "https?") "https?" else Regex.escape(scheme)
        val hostPart = when {
            host == "*" -> "[^/]+"
            host.startsWith("*.") -> "([^/]+\\.)?" + Regex.escape(host.removePrefix("*."))
            else -> Regex.escape(host)
        }
        val pathPart = buildString {
            path.forEach { character ->
                if (character == '*') append(".*") else append(Regex.escape(character.toString()))
            }
        }
        return Regex("^$schemePart://$hostPart$pathPart$", RegexOption.IGNORE_CASE)
    }

    private fun userscriptBundle(url: String): String {
        val active = userScripts.filter { isUserScriptActive(it, url) }
        if (active.isEmpty()) return ""
        val builder = StringBuilder(USERSCRIPT_SHIM)
        active.forEach { script ->
            val guard = "__uniqScript_" + script.id.replace(Regex("[^A-Za-z0-9]"), "")
            builder
                .append("\nif (!window.")
                .append(guard)
                .append(") { window.")
                .append(guard)
                .append(" = true; try {\n")
                .append(script.source)
                .append("\n} catch (e) { if (window.console) console.warn('Uniq userscript failed: ' + e); } }\n")
        }
        return builder.toString()
    }

    private fun confirmUserScriptInstall(url: String) {
        AlertDialog.Builder(this)
            .setTitle("Install this userscript?")
            .setMessage("Uniq reads the script from this link and runs it on the sites it matches.")
            .setPositiveButton("Install") { _, _ ->
                Toast.makeText(this, "Fetching userscript…", Toast.LENGTH_SHORT).show()
                thread(name = "uniq-userscript-install") {
                    val code = fetchUserScriptSource(url)
                    runOnUiThread {
                        if (code == null) {
                            Toast.makeText(this, "Could not read that userscript", Toast.LENGTH_LONG).show()
                        } else {
                            val label = Uri.parse(url).lastPathSegment
                                ?.removeSuffix(".user.js")
                                ?.takeIf { it.isNotBlank() } ?: "Userscript"
                            installUserScript(code, label)
                        }
                    }
                }
            }
            .setNegativeButton("Download file instead") { _, _ ->
                enqueueDownload(url, null, null, null)
            }
            .show()
    }

    private fun fetchUserScriptSource(url: String, depth: Int = 0): String? {
        val body = httpGetText(url) ?: return null
        if (body.contains("==UserScript==")) return body
        if (depth > 1) return null
        val linkPattern = Regex(
            "href=[\"']([^\"']+?(?:\\.user\\.js|/scripts/\\d+/[^\"']*/code))[\"']",
            RegexOption.IGNORE_CASE
        )
        val href = linkPattern.find(body)?.groupValues?.getOrNull(1) ?: return null
        val resolved = try {
            URL(URL(url), href.replace("&amp;", "&")).toString()
        } catch (_: Throwable) {
            return null
        }
        return fetchUserScriptSource(resolved, depth + 1)
    }

    private fun httpGetText(url: String): String? {
        return try {
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 15000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", HTTP_USER_AGENT)
                setRequestProperty("Accept", "*/*")
            }
            try {
                if (connection.responseCode !in 200..299) {
                    null
                } else {
                    connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                }
            } finally {
                try {
                    connection.disconnect()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun promptInstallFromUrl() {
        val input = EditText(this).apply {
            hint = "https://greasyfork.org/scripts/…"
            setHintTextColor(muted)
            setTextColor(fg)
            textSize = 14f
            isSingleLine = true
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        AlertDialog.Builder(this)
            .setTitle("Install userscript")
            .setMessage("Paste a Greasy Fork page link or any .user.js link.")
            .setView(input)
            .setPositiveButton("Install") { _, _ ->
                val value = input.text.toString().trim()
                if (value.isEmpty()) return@setPositiveButton
                val link = if (value.contains("://")) value else "https://$value"
                Toast.makeText(this, "Fetching userscript…", Toast.LENGTH_SHORT).show()
                thread(name = "uniq-userscript-fetch") {
                    val code = fetchUserScriptSource(link)
                    runOnUiThread {
                        if (code == null) {
                            Toast.makeText(this, "Could not read a userscript from that link", Toast.LENGTH_LONG)
                                .show()
                        } else {
                            installUserScript(code, "Userscript")
                            activeOverlay?.let { hideOverlay(it) }
                            showUserScriptsPanel()
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptPasteScript() {
        val input = EditText(this).apply {
            hint = "// ==UserScript=="
            setHintTextColor(muted)
            setTextColor(fg)
            textSize = 13f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 8
            gravity = Gravity.TOP or Gravity.START
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        AlertDialog.Builder(this)
            .setTitle("Paste userscript")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val code = input.text.toString()
                if (code.isBlank()) return@setPositiveButton
                installUserScript(code, "Userscript")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showUserScriptsPanel() {
        val overlay = FrameLayout(this).apply { setBackgroundColor(scrim) }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(16), dp(18), dp(16), dp(16))
        }
        overlay.setOnClickListener { hideOverlay(overlay) }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "Userscripts"
            textSize = 20f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(glyphButton("\u2715") { hideOverlay(overlay) }, LinearLayout.LayoutParams(dp(40), dp(40)))
        panel.addView(header, LinearLayout.LayoutParams(-1, -2))
        panel.addView(TextView(this).apply {
            text = "Scripts run automatically on the pages they match. Install one from Greasy Fork or paste your own JavaScript."
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(2), 0, dp(10))
        })

        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        list.addView(settingsRow("Install from URL", "Greasy Fork page or any .user.js link") {
            hideOverlay(overlay)
            promptInstallFromUrl()
        })
        list.addView(settingsRow("Paste script", "Add userscript code directly") {
            hideOverlay(overlay)
            promptPasteScript()
        })
        list.addView(sectionLabel("INSTALLED"))
        if (userScripts.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "No scripts installed yet."
                textSize = 14f
                setTextColor(muted)
                setPadding(dp(4), dp(8), dp(4), 0)
            })
        }
        userScripts.forEach { script ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(10), dp(6), dp(10))
                background = rounded(surface, dp(14))
                isClickable = true
                foreground = selectableForeground()
                setOnLongClickListener {
                    AlertDialog.Builder(this@BrowserActivity)
                        .setTitle("Remove ${script.name}?")
                        .setPositiveButton("Remove") { _, _ ->
                            saveUserScripts(userScripts.filterNot { it.id == script.id })
                            hideOverlay(overlay)
                            showUserScriptsPanel()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                    true
                }
            }
            val labels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            labels.addView(TextView(this).apply {
                text = script.name
                textSize = 15f
                setTextColor(fg)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(-1, -2))
            labels.addView(TextView(this).apply {
                text = if (script.matches.isEmpty()) "Runs on every site"
                else script.matches.joinToString(", ").take(70)
                textSize = 11f
                setTextColor(muted)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(3), 0, 0)
            }, LinearLayout.LayoutParams(-1, -2))
            row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(Switch(this).apply {
                isChecked = script.enabled
                setOnCheckedChangeListener { _, checked ->
                    saveUserScripts(userScripts.map {
                        if (it.id == script.id) it.copy(enabled = checked) else it
                    })
                    reloadForUserScripts()
                }
            })
            list.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
        list.addView(TextView(this).apply {
            text = "Long press a script to remove it."
            textSize = 11f
            setTextColor(muted)
            setPadding(dp(4), dp(8), 0, dp(8))
        })

        val scroll = ScrollView(this).apply { setBackgroundColor(bg) }
        scroll.addView(list)
        panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        overlay.addView(panel, FrameLayout.LayoutParams(-1, -1))
        animatePanelIn(panel)
        showOverlay(overlay)
    }

    private fun loadDownloads(): List<DownloadInfo> {
        val ids = loadDownloadIds()
        if (ids.isEmpty()) return emptyList()
        val manager = getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return emptyList()
        val cursor: Cursor = try {
            manager.query(DownloadManager.Query().setFilterById(*ids.toLongArray()))
        } catch (_: Throwable) {
            return emptyList()
        }
        val entries = mutableListOf<DownloadInfo>()
        try {
            while (cursor.moveToNext()) {
                try {
                    val id = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_ID))
                    val title = cursor.getString(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TITLE))
                    val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                    val total = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                    val soFar = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                    val mime = cursor.getString(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_MEDIA_TYPE))
                    val progress = if (total > 0L) ((soFar * 100L) / total).toInt().coerceIn(0, 100) else 0
                    val localUri = if (status == DownloadManager.STATUS_SUCCESSFUL) {
                        manager.getUriForDownloadedFile(id)
                    } else null
                    entries.add(
                        DownloadInfo(
                            id = id,
                            title = title?.takeIf { it.isNotBlank() } ?: "File",
                            status = status,
                            progress = progress,
                            mimeType = mime,
                            localUri = localUri
                        )
                    )
                } catch (_: Throwable) {
                }
            }
        } finally {
            cursor.close()
        }
        return entries.sortedByDescending { it.id }
    }

    private fun downloadStatusText(entry: DownloadInfo): String = when (entry.status) {
        DownloadManager.STATUS_RUNNING -> "Downloading ${entry.progress}%"
        DownloadManager.STATUS_PAUSED -> "Paused"
        DownloadManager.STATUS_PENDING -> "Waiting to start"
        DownloadManager.STATUS_SUCCESSFUL -> "Tap to open"
        DownloadManager.STATUS_FAILED -> "Failed"
        else -> "Unknown"
    }

    private fun loadDownloadIds(): List<Long> =
        (prefs.getString(KEY_DOWNLOADS, null) ?: "")
            .split(',')
            .mapNotNull { it.trim().toLongOrNull() }

    private fun saveDownloadIds(ids: List<Long>) {
        prefs.edit().putString(KEY_DOWNLOADS, ids.joinToString(",")).apply()
    }

    private fun rememberDownloadId(id: Long) {
        val ids = loadDownloadIds().toMutableList()
        if (id !in ids) ids.add(0, id)
        saveDownloadIds(ids.take(50))
    }

    private fun forgetDownload(id: Long) {
        saveDownloadIds(loadDownloadIds().filter { it != id })
    }

    private fun sectionLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 11f
        setTextColor(muted)
        letterSpacing = 0.08f
        setPadding(dp(4), dp(18), 0, dp(6))
    }

    private fun settingsRow(label: String, detail: String? = null, action: () -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isClickable = true
            isFocusable = true
            foreground = selectableForeground()
            setOnClickListener { action() }
        }
        row.addView(TextView(this).apply {
            text = label
            textSize = 15f
            setTextColor(fg)
        }, LinearLayout.LayoutParams(-1, -2))
        if (!detail.isNullOrBlank()) {
            row.addView(TextView(this).apply {
                text = detail
                textSize = 12f
                setTextColor(muted)
                setPadding(0, dp(3), 0, 0)
            }, LinearLayout.LayoutParams(-1, -2))
        }
        return row
    }

    private fun promptAddToHome() {
        val tab = tabs.getOrNull(activeTab) ?: return
        val url = tab.url
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            Toast.makeText(this, "Open a website first", Toast.LENGTH_SHORT).show()
            return
        }
        val host = Uri.parse(url).host?.removePrefix("www.") ?: url
        val suggested = tab.title.takeIf { it.isNotBlank() && it != url && it != host } ?: host
        val input = EditText(this).apply {
            setText(suggested)
            setSelection(suggested.length)
            setHintTextColor(muted)
            setTextColor(fg)
            textSize = 16f
            isSingleLine = true
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        AlertDialog.Builder(this)
            .setTitle("Add to Home screen")
            .setMessage("Choose a name for this shortcut.")
            .setView(input)
            .setPositiveButton("Add") { _, _ ->
                val name = input.text.toString().trim().ifBlank { host }
                pinSiteShortcut(name, url)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pinSiteShortcut(name: String, url: String) {
        val host = Uri.parse(url).host
        thread(name = "uniq-pin-shortcut") {
            val cached = faviconCache.get(url)
            val bitmap = cached ?: host?.let { fetchFavicon(it) } ?: appIconBitmap()
            runOnUiThread {
                if (bitmap != null) faviconCache.put(url, bitmap)
                placeSiteShortcut(name, url, bitmap)
            }
        }
    }

    private fun placeSiteShortcut(name: String, url: String, icon: Bitmap?) {
        val launch = Intent(this, BrowserActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = Uri.parse(url)
            putExtra(EXTRA_STANDALONE, true)
            putExtra(EXTRA_STANDALONE_NAME, name)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        }
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(ShortcutManager::class.java)
            if (manager == null || !manager.isRequestPinShortcutSupported) {
                Toast.makeText(this, "This launcher can't pin shortcuts", Toast.LENGTH_SHORT).show()
                return
            }
            val shortcut = ShortcutInfo.Builder(this, "site-" + System.currentTimeMillis())
                .setShortLabel(name)
                .setLongLabel(name)
                .setIntent(launch)
                .apply { icon?.let { setIcon(Icon.createWithBitmap(it)) } }
                .build()
            val callback = PendingIntent.getBroadcast(
                this,
                0,
                Intent(ACTION_SHORTCUT_PINNED).setPackage(packageName),
                PendingIntent.FLAG_IMMUTABLE
            )
            manager.requestPinShortcut(shortcut, callback.intentSender)
        } else {
            val install = Intent(LEGACY_INSTALL_SHORTCUT).apply {
                putExtra(Intent.EXTRA_SHORTCUT_NAME, name)
                putExtra(Intent.EXTRA_SHORTCUT_INTENT, launch)
                icon?.let { putExtra(Intent.EXTRA_SHORTCUT_ICON, it) }
                putExtra("duplicate", false)
            }
            try {
                sendBroadcast(install)
                Toast.makeText(this, "Added to Home screen", Toast.LENGTH_SHORT).show()
            } catch (_: Throwable) {
                Toast.makeText(this, "This launcher can't add shortcuts", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun appIconBitmap(): Bitmap? = try {
        BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher)
    } catch (_: Throwable) {
        null
    }

    private fun showAbout() {
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (_: Throwable) {
            "1.0.0"
        }
        AlertDialog.Builder(this)
            .setTitle("Uniq")
            .setMessage(
                "Version $version\n\nFast, private browsing with built-in ad and tracker blocking."
            )
            .setPositiveButton("Close", null)
            .show()
    }

    private fun clearBrowsingData() {
        AlertDialog.Builder(this).setTitle("Clear browsing data")
            .setMessage("Clear cached pages, cookies, and history stored by this browser?")
            .setPositiveButton("Clear") { _, _ ->
                clearHistory()
                prefs.edit().remove(KEY_RECENT_SEARCHES).apply()
                tabs.forEach { tab -> disposeTab(tab) }
                ensureRuntime().storageController
                    .clearData(StorageController.ClearFlags.ALL)
                    .accept({
                        renderActiveTab()
                        Toast.makeText(this, "Browsing data cleared", Toast.LENGTH_SHORT).show()
                    }, {
                        renderActiveTab()
                        Toast.makeText(this, "Some browsing data could not be cleared", Toast.LENGTH_SHORT).show()
                    })
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun showKeyboard() {
        address.post {
            address.requestFocus()
            (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.showSoftInput(address, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun loadPreferences() {
        searchEngine = engines.firstOrNull { it.name == prefs.getString(KEY_ENGINE, null) } ?: engines.first()
        themeMode = prefs.getInt(KEY_THEME, THEME_SYSTEM)
        blockerEnabled = prefs.getBoolean(KEY_BLOCKING, true)
        desktopSite = prefs.getBoolean(KEY_DESKTOP, false)
        shortcuts = loadShortcuts()
        userScripts = loadUserScripts()
        removeExampleUserScript()
    }

    private fun saveSession() {
        try {
            val list = JSONArray()
            val savable = tabs.withIndex().filter { !it.value.incognito }
            savable.forEach { entry ->
                list.put(JSONObject().put("url", entry.value.url).put("title", entry.value.title))
            }
            val activeIndex = savable.indexOfFirst { it.index == activeTab }.coerceAtLeast(0)
            prefs.edit()
                .putString(KEY_TABS, list.toString())
                .putInt(KEY_ACTIVE_TAB, activeIndex)
                .apply()
        } catch (_: Throwable) {
        }
    }

    private fun restoreSession() {
        if (standaloneMode) return
        val raw = prefs.getString(KEY_TABS, null) ?: return
        val restored = mutableListOf<BrowserTab>()
        try {
            val list = JSONArray(raw)
            for (index in 0 until list.length()) {
                val entry = list.optJSONObject(index) ?: continue
                val url = entry.optString("url")
                val title = entry.optString("title").ifBlank { if (url.isBlank()) "New tab" else url }
                restored.add(BrowserTab(title = title, url = url))
            }
        } catch (_: Throwable) {
            return
        }
        if (restored.isEmpty()) return
        tabs.clear()
        tabs.addAll(restored)
        activeTab = prefs.getInt(KEY_ACTIVE_TAB, 0).coerceIn(0, tabs.lastIndex)
    }

    override fun onPause() {
        if (!standaloneMode) saveSession()
        activityResumed = false
        tabs.forEach { it.session?.setActive(false) }
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        tabs.forEachIndexed { index, tab -> tab.session?.setActive(index == activeTab) }
    }

    private fun onPlaybackChanged(playing: Boolean) {
        if (playbackActive == playing) return
        playbackActive = playing
        if (playing) {
            ensureNotificationPermission()
            try {
                val intent = Intent(this, PlaybackService::class.java)
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent)
                else startService(intent)
            } catch (_: Throwable) {
            }
        } else {
            try {
                stopService(Intent(this, PlaybackService::class.java))
            } catch (_: Throwable) {
            }
        }
    }

    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) return
        if (checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED) return
        try {
            requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), REQ_NOTIFY)
        } catch (_: Throwable) {
        }
    }

    private fun buildWordmark(): View {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(4), 0, dp(28))
        }
        val word = TextView(this).apply {
            text = "Uniq"
            textSize = 58f
            gravity = Gravity.CENTER
            typeface = Typeface.create("serif", Typeface.BOLD)
            includeFontPadding = false
            letterSpacing = 0.02f
        }
        word.post {
            val width = word.paint.measureText(word.text.toString())
            if (width > 0f) {
                word.paint.shader = LinearGradient(
                    0f, 0f, width, word.paint.textSize,
                    intArrayOf(
                        Color.rgb(66, 133, 244),
                        Color.rgb(155, 114, 203),
                        Color.rgb(217, 101, 112),
                        Color.rgb(244, 180, 0)
                    ),
                    null,
                    Shader.TileMode.CLAMP
                )
                word.invalidate()
            }
        }
        header.addView(word, LinearLayout.LayoutParams(-2, -2))
        header.addView(TextView(this).apply {
            text = "Fast, private, ad-free browsing"
            textSize = 13f
            setTextColor(muted)
            letterSpacing = 0.02f
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        })
        return header
    }

    private fun buildShortcutGrid(): View {
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val slots = mutableListOf<Shortcut?>()
        slots.addAll(shortcuts)
        slots.add(null)
        var index = 0
        while (index < slots.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
                setPadding(0, 0, 0, dp(16))
            }
            for (cell in 0 until 4) {
                if (index < slots.size) {
                    val shortcut = slots[index++]
                    row.addView(
                        buildShortcutTile(shortcut),
                        LinearLayout.LayoutParams(0, -2, 1f)
                    )
                } else {
                    row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
                }
            }
            grid.addView(row, LinearLayout.LayoutParams(-1, -2))
        }
        return grid
    }

    private fun buildShortcutTile(shortcut: Shortcut?): View {
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isClickable = true
            isFocusable = true
            foreground = selectableForeground()
        }
        val frame = FrameLayout(this).apply {
            background = circle(surface)
            clipToOutline = true
        }
        val icon = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        if (shortcut == null) {
            icon.setImageResource(R.drawable.ic_add)
            icon.setColorFilter(accent)
            icon.scaleType = ImageView.ScaleType.FIT_CENTER
            icon.setPadding(dp(16), dp(16), dp(16), dp(16))
            tile.contentDescription = "Add shortcut"
            tile.setOnClickListener { showShortcutEditor(null) }
        } else {
            tile.setOnClickListener { navigate(shortcut.url) }
            tile.setOnLongClickListener {
                showShortcutOptions(shortcut)
                true
            }
            tile.contentDescription = shortcut.label
            val cached = faviconCache.get(shortcut.url)
            if (cached != null) icon.setImageBitmap(cached) else loadShortcutIcon(shortcut, icon)
        }
        frame.addView(icon, FrameLayout.LayoutParams(-1, -1))
        tile.addView(frame, LinearLayout.LayoutParams(dp(52), dp(52)))
        if (shortcut != null) {
            tile.addView(TextView(this).apply {
                text = shortcut.label
                textSize = 12f
                setTextColor(fg)
                gravity = Gravity.CENTER
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(8), 0, 0)
            }, LinearLayout.LayoutParams(-1, -2))
        }
        return tile
    }

    private fun loadShortcuts(): MutableList<Shortcut> {
        val defaults = mutableListOf(
            Shortcut("Google", "https://www.google.com"),
            Shortcut("YouTube", "https://www.youtube.com"),
            Shortcut("Wikipedia", "https://www.wikipedia.org"),
            Shortcut("GitHub", "https://github.com")
        )
        val raw = prefs.getString(KEY_SHORTCUTS, null) ?: return defaults
        val loaded = mutableListOf<Shortcut>()
        try {
            val array = JSONArray(raw)
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val url = item.optString("url")
                if (url.isBlank()) continue
                val label = item.optString("label").ifBlank { Uri.parse(url).host ?: url }
                loaded.add(Shortcut(label, url))
            }
        } catch (_: Throwable) {
            return defaults
        }
        return loaded
    }

    private fun saveShortcuts() {
        val array = JSONArray()
        shortcuts.forEach { shortcut ->
            array.put(JSONObject().put("label", shortcut.label).put("url", shortcut.url))
        }
        prefs.edit().putString(KEY_SHORTCUTS, array.toString()).apply()
    }

    private fun showShortcutEditor(existing: Shortcut?) {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(6), dp(20), 0)
        }
        val nameInput = EditText(this).apply {
            hint = "Name"
            setHintTextColor(muted)
            setTextColor(fg)
            setSingleLine(true)
            setText(existing?.label.orEmpty())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        }
        val urlInput = EditText(this).apply {
            hint = "Website, for example reddit.com"
            setHintTextColor(muted)
            setTextColor(fg)
            setSingleLine(true)
            setText(existing?.url.orEmpty())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        column.addView(nameInput, LinearLayout.LayoutParams(-1, -2))
        column.addView(urlInput, LinearLayout.LayoutParams(-1, -2))
        AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Add shortcut" else "Edit shortcut")
            .setView(column)
            .setPositiveButton(if (existing == null) "Add" else "Save") { _, _ ->
                val url = normalizeShortcutUrl(urlInput.text.toString())
                if (url == null) {
                    Toast.makeText(this, "Type a website address, for example reddit.com", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val label = nameInput.text.toString().trim().ifBlank { Uri.parse(url).host ?: url }
                if (existing == null) {
                    if (shortcuts.none { it.url == url }) shortcuts.add(Shortcut(label, url))
                } else {
                    val index = shortcuts.indexOfFirst { it.url == existing.url }
                    if (index >= 0) shortcuts[index] = Shortcut(label, url)
                }
                saveShortcuts()
                rebuildHome()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showShortcutOptions(shortcut: Shortcut) {
        AlertDialog.Builder(this)
            .setTitle(shortcut.label)
            .setItems(arrayOf("Edit", "Remove")) { _, which ->
                if (which == 0) {
                    showShortcutEditor(shortcut)
                } else {
                    shortcuts.removeAll { it.url == shortcut.url }
                    saveShortcuts()
                    rebuildHome()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun normalizeShortcutUrl(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        if (value.startsWith("http://", true) || value.startsWith("https://", true)) return value
        if (value.contains(' ') || !value.contains('.')) return null
        return "https://$value"
    }

    private fun rebuildHome() {
        val tab = tabs.getOrNull(activeTab) ?: return
        if (tab.url.isBlank()) renderActiveTab()
    }

    private fun loadShortcutIcon(shortcut: Shortcut, target: ImageView) {
        val host = try { Uri.parse(shortcut.url).host } catch (_: Throwable) { null } ?: return
        thread(name = "uniq-favicon") {
            val bitmap = fetchFavicon(host) ?: return@thread
            faviconCache.put(shortcut.url, bitmap)
            runOnUiThread {
                if (target.isAttachedToWindow) target.setImageBitmap(bitmap)
            }
        }
    }

    private fun fetchFavicon(host: String): Bitmap? {
        val candidates = listOf(
            "https://www.google.com/s2/favicons?domain=$host&sz=128",
            "https://icons.duckduckgo.com/ip3/$host.ico",
            "https://$host/favicon.ico"
        )
        for (candidate in candidates) {
            try {
                val connection = (URL(candidate).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 4000
                    readTimeout = 4000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) Uniq")
                }
                val raw = try {
                    connection.inputStream.use { it.readBytes() }
                } finally {
                    connection.disconnect()
                }
                val bitmap = BitmapFactory.decodeByteArray(raw, 0, raw.size)
                if (bitmap != null && bitmap.width > 1 && bitmap.height > 1) return circularBitmap(bitmap)
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun circularBitmap(source: Bitmap): Bitmap {
        val size = minOf(source.width, source.height).coerceAtLeast(1)
        val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = android.graphics.BitmapShader(source, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
        return output
    }

    // Gecko renders fullscreen content itself, so the activity only has to drop its chrome
    // and go immersive while the page is fullscreen.
    private fun enterFullscreen() {
        if (pageFullscreen) return
        pageFullscreen = true
        toolbarAnimator?.cancel()
        toolbarAnimating = false
        toolbarHidden = false
        hideAccum = 0
        hideRefreshIndicator()
        topBar.visibility = View.GONE
        topBar.translationY = 0f
        pageArea.setPadding(0, 0, 0, 0)
        pageArea.getChildAt(0)?.translationY = 0f
        // Fullscreen video is always landscape, whatever the video's shape. The sensor only
        // decides which landscape side is upright, so it can't flip upside down.
        fullscreenOrientation = requestedOrientation
        try {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } catch (_: Throwable) {
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
    }

    private fun exitFullscreen() {
        cleanupFullscreen()
    }

    private fun cleanupFullscreen() {
        if (!pageFullscreen) return
        pageFullscreen = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        try {
            requestedOrientation = fullscreenOrientation
        } catch (_: Throwable) {
        }
        if (::topBar.isInitialized) {
            topBar.visibility = if (standaloneMode) View.GONE else View.VISIBLE
            topBar.translationY = 0f
            toolbarHidden = false
            hideAccum = 0
            if (topBarHeight > 0) pageArea.setPadding(0, topBarHeight, 0, 0)
            pageArea.getChildAt(0)?.translationY = 0f
        }
        applySystemBars()
    }

    private fun iconButton(icon: Int, action: () -> Unit): FrameLayout {
        val frame = FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            setOnClickListener { action() }
            foreground = selectableForeground()
        }
        frame.addView(ImageView(this).apply {
            setImageResource(icon)
            setColorFilter(fg)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
        return frame
    }

    private fun selectableForeground(): android.graphics.drawable.Drawable? {
        val value = android.util.TypedValue()
        val found = theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, value, true)
        return if (found) getDrawable(value.resourceId) else null
    }

    private fun tabCountBox(): GradientDrawable = GradientDrawable().apply {
        setColor(bg)
        cornerRadius = dp(8).toFloat()
        setStroke(dp(2), fg)
    }

    private fun glyphButton(label: String, action: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 24f
        setTextColor(fg)
        gravity = Gravity.CENTER
        isClickable = true
        isFocusable = true
        setOnClickListener { action() }
    }

    private fun rounded(color: Int, radius: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius.toFloat()
    }

    private fun circle(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (pageFullscreen) {
            exitFullscreen()
            return
        }
        if (standaloneMode) {
            val tab = tabs.getOrNull(activeTab)
            if (tab?.canGoBack == true) tab.session?.goBack() else finish()
            return
        }
        if (searchMode) {
            address.clearFocus()
            hideSuggestions()
            return
        }
        val overlay = activeOverlay
        if (overlay != null) {
            hideOverlay(overlay)
            return
        }
        val tab = tabs.getOrNull(activeTab)
        when {
            tab?.canGoBack == true -> tab.session?.goBack()
            tabs.size > 1 -> closeTab(activeTab)
            else -> showHome()
        }
    }

    override fun onDestroy() {
        if (!standaloneMode) saveSession()
        playbackActive = false
        try {
            stopService(Intent(this, PlaybackService::class.java))
        } catch (_: Throwable) {
        }
        tabs.forEach { tab -> disposeTab(tab) }
        super.onDestroy()
    }

    private companion object {
        // One Gecko runtime is shared by every session in the process.
        private var runtime: GeckoRuntime? = null

        @Volatile
        private var filtersReady = false

        const val GECKO_EXTENSION_ID = "uniq-browser@uniqbrowser.app"
        const val NATIVE_APP = "uniq"

        const val KEY_ENGINE = "search_engine"
        const val KEY_TABS = "open_tabs"
        const val KEY_ACTIVE_TAB = "active_tab"
        const val KEY_HISTORY = "history"
        const val KEY_THEME = "theme_mode"
        const val KEY_BLOCKING = "adblock_enabled"
        const val KEY_DESKTOP = "desktop_site"
        const val KEY_SHORTCUTS = "shortcuts"
        const val KEY_DOWNLOADS = "download_ids"
        const val KEY_USERSCRIPTS = "userscripts"
        const val KEY_RECENT_SEARCHES = "recent_searches"
        const val RECENT_SEARCH_LIMIT = 10
        const val EXTRA_STANDALONE = "com.uniqbrowser.extra.STANDALONE"
        const val EXTRA_STANDALONE_NAME = "com.uniqbrowser.extra.STANDALONE_NAME"
        const val ACTION_SHORTCUT_PINNED = "com.uniqbrowser.action.SHORTCUT_PINNED"
        const val LEGACY_INSTALL_SHORTCUT = "com.android.launcher.action.INSTALL_SHORTCUT"
        const val HISTORY_LIMIT = 300
        const val THEME_SYSTEM = 0
        const val THEME_LIGHT = 1
        const val THEME_DARK = 2
        const val REQ_DOWNLOAD = 41
        const val REQ_NOTIFY = 42
    }
}
