package com.uniqbrowser

import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.ScriptHandler
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.Locale
import kotlin.concurrent.thread

class BrowserActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("uniq_prefs", Context.MODE_PRIVATE) }

    private var themeMode = THEME_SYSTEM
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

    private data class BrowserTab(
        var title: String = "New tab",
        @Volatile var url: String = "",
        @Volatile var previousUrl: String = "",
        var webView: WebView? = null,
        var startScript: ScriptHandler? = null,
        var documentStartReady: Boolean = false,
        val incognito: Boolean = false
    )

    private data class HistoryEntry(val title: String, val url: String, val time: Long)

    private val tabs = mutableListOf<BrowserTab>()
    private var activeTab = 0
    private var blockerReady = false
    private var blockerError = false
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
    private var toolbarAnimator: ValueAnimator? = null
    private var toolbarAnimating = false
    private var hideAccum = 0
    private var activeOverlay: View? = null

    private var refreshIndicator: View? = null
    private var pullTracking = false
    private var pullStartY = 0f
    private var pullDistance = 0f

    private var pendingDownload: Array<String?>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        loadPreferences()
        setTheme(
            if (darkMode) android.R.style.Theme_Material_NoActionBar
            else android.R.style.Theme_Material_Light_NoActionBar
        )
        super.onCreate(savedInstanceState)
        applySystemBars()
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        buildBrowserUi()
        val startUrl = intent?.data?.toString()
        if (startUrl.isNullOrBlank()) restoreSession()
        if (tabs.isEmpty()) addTab() else renderActiveTab()
        if (!startUrl.isNullOrBlank()) pendingUrl = startUrl
        startBlocker()
    }

    private fun applySystemBars() {
        window.statusBarColor = bg
        window.navigationBarColor = bg
        var flags = window.decorView.systemUiVisibility
        flags = flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
        if (Build.VERSION.SDK_INT >= 26) {
            flags = flags and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
        }
        if (!darkMode) {
            flags = flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            if (Build.VERSION.SDK_INT >= 26) flags = flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
        window.decorView.systemUiVisibility = flags
    }

    private fun buildBrowserUi() {
        root = FrameLayout(this).apply { setBackgroundColor(bg) }
        val content = FrameLayout(this).apply { setBackgroundColor(bg) }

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
        toolbar.addView(iconButton(R.drawable.ic_home) { showHome() }, LinearLayout.LayoutParams(dp(42), dp(44)))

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

        toolbar.addView(iconButton(R.drawable.ic_add) { addTab() }, LinearLayout.LayoutParams(dp(44), dp(44)))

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

        toolbar.addView(iconButton(R.drawable.ic_more_vert) { showSidebar() }, LinearLayout.LayoutParams(dp(40), dp(44)))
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

        topBar.post {
            topBarHeight = topBar.height
            pageArea.setPadding(0, topBarHeight, 0, 0)
            topBar.translationY = 0f
        }
        address.setOnFocusChangeListener { _, hasFocus -> if (hasFocus) showToolbar() }
    }

    private fun startBlocker() {
        blockerError = false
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
                    blockerReady = true
                    blockerError = false
                    address.isEnabled = true
                    pendingUrl?.let { url -> pendingUrl = null; navigate(url) }
                    renderActiveTab()
                }
            } catch (_: Throwable) {
                runOnUiThread { onBlockerFailed() }
            }
        }
    }

    private fun onBlockerFailed() {
        blockerReady = false
        blockerError = true
        address.isEnabled = false
        Toast.makeText(this, "Ad blocking could not start. Open Settings to retry.", Toast.LENGTH_LONG).show()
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
        var web = tab.webView
        if (web == null && tab.url.isNotBlank() && blockerReady) {
            web = createWebView(tab)
            installPageRules(tab, tab.url)
            web.loadUrl(tab.url)
            progress.visibility = View.VISIBLE
            progress.progress = 0
        }
        if (web == null || tab.url.isBlank()) {
            pageArea.addView(buildHomePanel(), FrameLayout.LayoutParams(-1, -1))
            address.setText("")
            showToolbar()
        } else {
            pageArea.addView(web, FrameLayout.LayoutParams(-1, -1))
            address.setText(tab.url)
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
        column.addView(ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            contentDescription = "Uniq"
            scaleType = ImageView.ScaleType.FIT_CENTER
        }, LinearLayout.LayoutParams(dp(58), dp(58)).apply { bottomMargin = dp(14) })
        column.addView(TextView(this).apply {
            text = "Uniq"
            textSize = 40f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            letterSpacing = 0.01f
            setPadding(0, 0, 0, dp(26))
        })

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
                else "Loading the bundled Brave filter lists."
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
            scroll.addView(column)
            return scroll
        }

        column.addView(TextView(this).apply {
            text = "Search or type URL"
            textSize = 15f
            setTextColor(muted)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
            background = rounded(surface, dp(26))
            setOnClickListener { address.requestFocus(); showKeyboard() }
        }, LinearLayout.LayoutParams(-1, dp(52)))

        column.addView(TextView(this).apply {
            text = "SHORTCUTS"
            textSize = 11f
            setTextColor(muted)
            letterSpacing = 0.08f
            setPadding(dp(4), dp(28), 0, dp(14))
        })

        val shortcuts = listOf(
            "Google" to "https://www.google.com",
            "YouTube" to "https://www.youtube.com",
            "Wikipedia" to "https://www.wikipedia.org",
            "GitHub" to "https://github.com"
        )
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }
        shortcuts.forEach { (label, url) ->
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                isClickable = true
                setOnClickListener { navigate(url) }
            }
            tile.addView(TextView(this).apply {
                text = label.take(1).uppercase(Locale.ROOT)
                textSize = 20f
                setTextColor(accent)
                gravity = Gravity.CENTER
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                background = circle(surface)
            }, LinearLayout.LayoutParams(dp(56), dp(56)))
            tile.addView(TextView(this).apply {
                text = label
                textSize = 12f
                setTextColor(fg)
                gravity = Gravity.CENTER
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(8), 0, 0)
            }, LinearLayout.LayoutParams(-1, -2))
            row.addView(tile, LinearLayout.LayoutParams(0, -2, 1f))
        }
        column.addView(row, LinearLayout.LayoutParams(-1, -2))

        scroll.addView(column)
        return scroll
    }

    private fun createWebView(tab: BrowserTab): WebView {
        return WebView(this).apply {
            if (darkMode) {
                setBackgroundColor(Color.rgb(24, 25, 27))
                if (WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK)) {
                    WebSettingsCompat.setForceDark(settings, WebSettingsCompat.FORCE_DARK_ON)
                }
            } else {
                setBackgroundColor(Color.WHITE)
            }
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            settings.mediaPlaybackRequiresUserGesture = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            if (tab.incognito) settings.cacheMode = WebSettings.LOAD_NO_CACHE
            if (Build.VERSION.SDK_INT >= 26) settings.safeBrowsingEnabled = true
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
            attachScrollHide(this)
            setOnTouchListener { view, event ->
                handlePullToRefresh(view as WebView, event)
                false
            }
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest): WebResourceResponse? {
                    val requestUrl = request.url.toString()
                    if (!requestUrl.startsWith("http://") && !requestUrl.startsWith("https://")) return null
                    if (!blockerEnabled || !blockerReady) return null
                    val headers = request.requestHeaders.entries.associate {
                        it.key.lowercase(Locale.ROOT) to it.value.lowercase(Locale.ROOT)
                    }
                    val source = headers["referer"]?.takeIf { it.isNotBlank() }
                        ?: if (request.isForMainFrame) tab.previousUrl else tab.url
                    val type = classifyRequest(request, headers)
                    val blocked = try {
                        NativeAdBlocker.nativeShouldBlock(requestUrl, source, type, request.method ?: "GET")
                    } catch (_: Throwable) {
                        true
                    }
                    if (!blocked) return null
                    return WebResourceResponse(
                        "text/plain", "UTF-8", 403, "Blocked by Brave protection",
                        mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(ByteArray(0))
                    )
                }

                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest): Boolean {
                    val target = request.url.toString()
                    if (target.startsWith("http://") || target.startsWith("https://")) {
                        if (request.isForMainFrame) {
                            tab.previousUrl = tab.url
                            tab.url = target
                        }
                        return false
                    }
                    return try {
                        startActivity(Intent(Intent.ACTION_VIEW, request.url))
                        true
                    } catch (_: Throwable) {
                        true
                    }
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                        tab.url = url
                        tab.title = Uri.parse(url).host ?: url
                        if (tabs.getOrNull(activeTab) === tab) {
                            address.setText(url)
                            showToolbar()
                            this@BrowserActivity.progress.visibility = View.VISIBLE
                            this@BrowserActivity.progress.progress = 8
                            installPageRules(tab, url)
                        }
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    this@BrowserActivity.progress.visibility = View.GONE
                    hideRefreshIndicator()
                    if (url != null && blockerReady && blockerEnabled) injectPageRules(view, url)
                    if (url != null && !tab.incognito) recordHistory(url, tab.title)
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    if (tabs.getOrNull(activeTab) === tab) {
                        this@BrowserActivity.progress.progress = newProgress
                        this@BrowserActivity.progress.visibility =
                            if (newProgress >= 100) View.GONE else View.VISIBLE
                    }
                }

                override fun onReceivedTitle(view: WebView?, pageTitle: String?) {
                    if (!pageTitle.isNullOrBlank()) tab.title = pageTitle
                }
            }
            setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
                startDownload(url, userAgent, contentDisposition, mimeType)
            }
        }.also { tab.webView = it }
    }

    private fun startDownload(url: String, userAgent: String?, contentDisposition: String?, mimeType: String?) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            Toast.makeText(this, "This link can't be downloaded", Toast.LENGTH_SHORT).show()
            return
        }
        if (Build.VERSION.SDK_INT < 29 &&
            checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingDownload = arrayOf(url, userAgent, contentDisposition, mimeType)
            requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_DOWNLOAD)
            return
        }
        enqueueDownload(url, userAgent, contentDisposition, mimeType)
    }

    private fun enqueueDownload(url: String, userAgent: String?, contentDisposition: String?, mimeType: String?) {
        try {
            val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
            val request = DownloadManager.Request(Uri.parse(url)).apply {
                setTitle(name)
                setDescription("Downloading from ${Uri.parse(url).host ?: "the web"}")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setAllowedOverMetered(true)
                setAllowedOverRoaming(false)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                if (!mimeType.isNullOrBlank()) setMimeType(mimeType)
                userAgent?.takeIf { it.isNotBlank() }?.let { addRequestHeader("User-Agent", it) }
                CookieManager.getInstance().getCookie(url)?.let { addRequestHeader("Cookie", it) }
            }
            val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            manager.enqueue(request)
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
            enqueueDownload(data[0].orEmpty(), data[1], data[2], data[3])
        } else {
            Toast.makeText(this, "Storage permission is needed to save downloads", Toast.LENGTH_SHORT).show()
        }
    }

    private fun handlePullToRefresh(view: WebView, event: MotionEvent) {
        val indicator = refreshIndicator ?: return
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pullTracking = !view.canScrollVertically(-1)
                pullStartY = event.y
                pullDistance = 0f
            }
            MotionEvent.ACTION_MOVE -> {
                if (!pullTracking) return
                pullDistance = (event.y - pullStartY).coerceAtLeast(0f)
                if (pullDistance > dp(6)) {
                    if (indicator.visibility != View.VISIBLE) indicator.visibility = View.VISIBLE
                    val base = if (toolbarHidden) 0f else topBarHeight.toFloat()
                    indicator.translationY = (base + pullDistance * 0.5f).coerceAtMost(base + dp(70))
                    indicator.alpha = (pullDistance / dp(140).toFloat()).coerceIn(0.35f, 1f)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val shouldReload = pullTracking && pullDistance > dp(110)
                pullTracking = false
                pullDistance = 0f
                if (shouldReload) {
                    view.reload()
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

    private fun installPageRules(tab: BrowserTab, url: String) {
        val web = tab.webView ?: return
        tab.startScript?.remove()
        tab.startScript = null
        tab.documentStartReady = false
        if (!blockerReady || !blockerEnabled) return
        val script = buildInjectionScript(url)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try {
                val uri = Uri.parse(url)
                val scheme = uri.scheme ?: return
                val host = uri.host ?: return
                val port = if (uri.port >= 0) ":${uri.port}" else ""
                tab.startScript = WebViewCompat.addDocumentStartJavaScript(
                    web, script, setOf("$scheme://$host$port")
                )
                tab.documentStartReady = true
            } catch (_: Throwable) {
                tab.documentStartReady = false
            }
        }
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

    private fun injectPageRules(view: WebView?, url: String) {
        if (view == null || !blockerReady) return
        view.evaluateJavascript(buildInjectionScript(url), null)
    }

    private fun classifyRequest(request: WebResourceRequest, headers: Map<String, String>): String {
        if (request.isForMainFrame) return "document"
        return when (headers["sec-fetch-dest"].orEmpty()) {
            "iframe", "frame" -> "subdocument"
            "script" -> "script"
            "style" -> "stylesheet"
            "image" -> "image"
            "font" -> "font"
            "audio", "video" -> "media"
            "object", "embed" -> "object"
            "document" -> "subdocument"
            "empty" -> if (headers.containsKey("x-requested-with")) "xmlhttprequest" else "fetch"
            else -> {
                val accept = headers["accept"].orEmpty()
                when {
                    accept.contains("text/css") -> "stylesheet"
                    accept.contains("image/") -> "image"
                    accept.contains("font/") || accept.contains("woff") -> "font"
                    accept.contains("javascript") -> "script"
                    accept.contains("audio/") || accept.contains("video/") -> "media"
                    accept.contains("text/html") -> "subdocument"
                    headers.containsKey("x-requested-with") || accept.contains("application/json") -> "xmlhttprequest"
                    else -> "other"
                }
            }
        }
    }

    private fun openAddress() {
        val raw = address.text.toString().trim()
        if (raw.isEmpty()) return
        val target = resolveAddress(raw)
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(address.windowToken, 0)
        address.clearFocus()
        navigate(target)
    }

    private fun resolveAddress(raw: String): String {
        if (raw.startsWith("https://", true) || raw.startsWith("http://", true)) return raw
        if (!raw.contains(' ') && raw.contains('.') && !raw.startsWith(".")) return "https://$raw"
        return searchEngine.query + Uri.encode(raw)
    }

    private fun navigate(url: String) {
        if (!blockerReady) {
            pendingUrl = url
            return
        }
        val tab = tabs.getOrNull(activeTab) ?: run { addTab(); tabs[activeTab] }
        applyTabChrome(tab)
        val web = tab.webView ?: createWebView(tab)
        tab.previousUrl = tab.url
        tab.url = url
        tab.title = Uri.parse(url).host ?: url
        pageArea.removeAllViews()
        pageArea.addView(web, FrameLayout.LayoutParams(-1, -1))
        address.setText(url)
        address.clearFocus()
        installPageRules(tab, url)
        showToolbar()
        progress.visibility = View.VISIBLE
        progress.progress = 0
        web.loadUrl(url)
        updateTabsButton()
    }

    private fun showHome() {
        val tab = tabs.getOrNull(activeTab) ?: return
        tab.startScript?.remove()
        tab.startScript = null
        tab.documentStartReady = false
        tab.webView?.stopLoading()
        tab.url = ""
        renderActiveTab()
    }

    private fun goBack() {
        val web = tabs.getOrNull(activeTab)?.webView
        if (web?.canGoBack() == true) web.goBack() else showHome()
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

    private fun hideToolbar() {
        if (::address.isInitialized && address.hasFocus()) return
        setToolbarHidden(true)
    }

    private fun setToolbarHidden(hidden: Boolean) {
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
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
    }

    private fun hideOverlay(overlay: View) {
        if (activeOverlay === overlay) activeOverlay = null
        root.removeView(overlay)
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
        showOverlay(overlay)
    }

    private fun closeTab(index: Int) {
        if (tabs.size <= 1) {
            val tab = tabs[0]
            tab.startScript?.remove()
            tab.webView?.let { pageArea.removeView(it); it.stopLoading(); it.destroy() }
            tabs[0] = BrowserTab()
            activeTab = 0
        } else {
            val removed = tabs.removeAt(index)
            removed.startScript?.remove()
            removed.webView?.let { pageArea.removeView(it); it.stopLoading(); it.destroy() }
            activeTab = activeTab.coerceAtMost(tabs.lastIndex)
        }
        renderActiveTab()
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
            text = if (blockerReady) "Brave filter engine" else "Not ready"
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
        body.addView(settingsRow("New incognito tab", "Nothing is saved to history") {
            dismissSidebar(overlay, panel)
            addTab(incognito = true)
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
        body.addView(settingsRow("Downloads", "Open saved files") {
            dismissSidebar(overlay, panel)
            openDownloads()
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
        panel.addView(TextView(this).apply {
            text = "Network filtering by Brave adblock-rust"
            textSize = 11f
            setTextColor(muted)
            setPadding(dp(4), dp(6), 0, dp(4))
        })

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

    private fun openDownloads() {
        try {
            startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
        } catch (_: Throwable) {
            Toast.makeText(this, "No download manager available", Toast.LENGTH_SHORT).show()
        }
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

    private fun showAbout() {
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (_: Throwable) {
            "1.0.0"
        }
        AlertDialog.Builder(this)
            .setTitle("Uniq")
            .setMessage(
                "Version $version\n\nA lightweight WebView browser with network and cosmetic filtering from Brave's adblock-rust engine. Bundled filter lists are a pinned snapshot and are not updated live."
            )
            .setPositiveButton("Close", null)
            .show()
    }

    private fun clearBrowsingData() {
        AlertDialog.Builder(this).setTitle("Clear browsing data")
            .setMessage("Clear cached pages, cookies, and history stored by this browser?")
            .setPositiveButton("Clear") { _, _ ->
                tabs.forEach { it.webView?.clearHistory(); it.webView?.clearCache(true) }
                CookieManager.getInstance().removeAllCookies(null)
                CookieManager.getInstance().flush()
                clearHistory()
                Toast.makeText(this, "Browsing data cleared", Toast.LENGTH_SHORT).show()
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
        saveSession()
        super.onPause()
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
        val overlay = activeOverlay
        if (overlay != null) {
            hideOverlay(overlay)
            return
        }
        val web = tabs.getOrNull(activeTab)?.webView
        when {
            web?.canGoBack() == true -> web.goBack()
            tabs.size > 1 -> closeTab(activeTab)
            else -> showHome()
        }
    }

    override fun onDestroy() {
        saveSession()
        tabs.forEach { tab ->
            tab.startScript?.remove()
            tab.webView?.stopLoading()
            tab.webView?.destroy()
        }
        super.onDestroy()
    }

    private companion object {
        const val KEY_ENGINE = "search_engine"
        const val KEY_TABS = "open_tabs"
        const val KEY_ACTIVE_TAB = "active_tab"
        const val KEY_HISTORY = "history"
        const val KEY_THEME = "theme_mode"
        const val KEY_BLOCKING = "adblock_enabled"
        const val HISTORY_LIMIT = 300
        const val THEME_SYSTEM = 0
        const val THEME_LIGHT = 1
        const val THEME_DARK = 2
        const val REQ_DOWNLOAD = 41
    }
}
