package com.uniqbrowser

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.content.Context
import android.text.InputType
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class BrowserActivity : Activity() {
    private val bg = Color.rgb(17, 18, 22)
    private val surface = Color.rgb(28, 30, 36)
    private val raised = Color.rgb(37, 40, 48)
    private val fg = Color.rgb(240, 241, 245)
    private val muted = Color.rgb(158, 162, 174)
    private val accent = Color.rgb(166, 200, 255)

    private data class BrowserTab(
        var title: String = "New tab",
        @Volatile var url: String = "",
        @Volatile var previousUrl: String = "",
        var webView: WebView? = null,
        var blocked: AtomicInteger = AtomicInteger(0),
        var startScript: ScriptHandler? = null,
        var documentStartReady: Boolean = false
    )

    private val tabs = mutableListOf<BrowserTab>()
    private var activeTab = 0
    private var blockerReady = false
    private var blockerEnabled = true
    private var pendingUrl: String? = null

    private lateinit var pageArea: FrameLayout
    private lateinit var address: EditText
    private lateinit var goButton: TextView
    private lateinit var shieldButton: TextView
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView
    private lateinit var tabsButton: TextView
    private lateinit var homePanel: View

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        buildBrowserUi()
        addTab()
        intent?.data?.toString()?.let { pendingUrl = it }
        initializeBraveBlocker()
    }

    private fun buildBrowserUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
        }

        val addressRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(6))
        }
        address = EditText(this).apply {
            hint = "Search or enter address"
            setHintTextColor(muted)
            setTextColor(fg)
            textSize = 15f
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setPadding(dp(16), 0, dp(12), 0)
            background = rounded(surface, dp(24))
            setSelectAllOnFocus(true)
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE || event?.keyCode == KeyEvent.KEYCODE_ENTER) {
                    openAddress()
                    true
                } else false
            }
        }
        addressRow.addView(address, LinearLayout.LayoutParams(0, dp(48), 1f))
        goButton = textButton("Go", accent) { openAddress() }
        addressRow.addView(goButton, LinearLayout.LayoutParams(dp(48), dp(48)))
        root.addView(addressRow)

        val shieldRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, dp(16), dp(8))
        }
        status = TextView(this).apply {
            text = "Starting Brave protection…"
            textSize = 12f
            setTextColor(muted)
        }
        shieldButton = textButton("Shield · ON", accent) { toggleProtection() }.apply {
            textSize = 12f
        }
        shieldRow.addView(status, LinearLayout.LayoutParams(0, dp(34), 1f))
        shieldRow.addView(shieldButton)
        root.addView(shieldRow)

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = android.content.res.ColorStateList.valueOf(accent)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(surface)
            visibility = View.GONE
        }
        root.addView(progress, LinearLayout.LayoutParams(-1, dp(2)))

        pageArea = FrameLayout(this).apply { setBackgroundColor(bg) }
        root.addView(pageArea, LinearLayout.LayoutParams(-1, 0, 1f))

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(6), dp(6), dp(8))
            setBackgroundColor(bg)
        }
        bottom.addView(textButton("‹", fg) { goBack() }, weightedButton())
        bottom.addView(textButton("›", fg) { goForward() }, weightedButton())
        bottom.addView(textButton("Home", fg) { showHome() }, weightedButton())
        tabsButton = textButton("Tabs 1", fg) { showTabs() }
        bottom.addView(tabsButton, weightedButton())
        bottom.addView(textButton("Menu", fg) { showMenu() }, weightedButton())
        root.addView(bottom)

        setContentView(root)
    }

    private fun initializeBraveBlocker() {
        status.text = "Loading Brave filter engine…"
        thread(name = "brave-filter-init") {
            try {
                val filters = assets.open("filters.txt").bufferedReader(Charsets.UTF_8).use { it.readText() }
                val resources = assets.open("brave-resources.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
                val ready = NativeAdBlocker.nativeInit(filters, resources)
                runOnUiThread {
                    blockerReady = ready
                    if (!ready) {
                        status.text = "Protection failed to load · browsing paused"
                        address.isEnabled = false
                        return@runOnUiThread
                    }
                    address.isEnabled = true
                    refreshStatus()
                    pendingUrl?.let { pendingUrl = null; navigate(it) }
                }
            } catch (_: Throwable) {
                runOnUiThread {
                    blockerReady = false
                    status.text = "Protection failed to load · browsing paused"
                    address.isEnabled = false
                    Toast.makeText(this, "Brave protection could not start. Browsing is paused.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun addTab() {
        tabs.add(BrowserTab())
        activeTab = tabs.lastIndex
        renderActiveTab()
    }

    private fun renderActiveTab() {
        if (tabs.isEmpty()) addTab()
        val tab = tabs[activeTab]
        pageArea.removeAllViews()
        val web = tab.webView
        if (web == null || tab.url.isBlank()) {
            homePanel = buildHomePanel()
            pageArea.addView(homePanel, FrameLayout.LayoutParams(-1, -1))
            address.setText("")
        } else {
            web.visibility = View.VISIBLE
            pageArea.addView(web, FrameLayout.LayoutParams(-1, -1))
            address.setText(tab.url)
        }
        tabsButton.text = "Tabs ${tabs.size}"
        refreshStatus()
    }

    private fun buildHomePanel(): View {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(bg)
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(46), dp(24), dp(30))
            setBackgroundColor(bg)
        }
        val brand = TextView(this).apply {
            this.text = "uniq"
            textSize = 42f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            letterSpacing = 0.025f
        }
        column.addView(brand)
        column.addView(TextView(this).apply {
            text = "A calmer web, with Brave protection."
            textSize = 15f
            setTextColor(muted)
            setPadding(0, dp(4), 0, dp(24))
        })

        val searchCard = TextView(this).apply {
            text = "Search the web or enter an address above"
            textSize = 14f
            setTextColor(muted)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, dp(16), 0)
            background = rounded(surface, dp(18))
            setOnClickListener { address.requestFocus(); showKeyboard() }
        }
        column.addView(searchCard, LinearLayout.LayoutParams(-1, dp(54)))

        val section = TextView(this).apply {
            text = "SHORTCUTS"
            textSize = 11f
            setTextColor(muted)
            letterSpacing = 0.08f
            setPadding(dp(2), dp(28), 0, dp(12))
        }
        column.addView(section)
        val shortcuts = listOf(
            "Google" to "https://www.google.com",
            "YouTube" to "https://www.youtube.com",
            "Wikipedia" to "https://www.wikipedia.org",
            "GitHub" to "https://github.com"
        )
        shortcuts.chunked(2).forEach { pair ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            pair.forEach { (label, url) ->
                val tile = TextView(this).apply {
                    text = label
                    textSize = 14f
                    setTextColor(fg)
                    gravity = Gravity.CENTER
                    background = rounded(surface, dp(16))
                    setOnClickListener { navigate(url) }
                }
                row.addView(tile, LinearLayout.LayoutParams(0, dp(58), 1f).apply {
                    if (row.childCount > 0) leftMargin = dp(10)
                    bottomMargin = dp(10)
                })
            }
            if (pair.size == 1) row.addView(View(this), LinearLayout.LayoutParams(0, dp(58), 1f))
            column.addView(row)
        }

        val shieldCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = rounded(surface, dp(16))
            setOnClickListener { showProtectionDetails() }
        }
        shieldCard.addView(TextView(this).apply {
            text = "Brave shield is ${if (blockerReady && blockerEnabled) "on" else "starting"}"
            textSize = 14f
            setTextColor(fg)
            typeface = Typeface.DEFAULT_BOLD
        })
        shieldCard.addView(TextView(this).apply {
            text = "${tabs.getOrNull(activeTab)?.blocked?.get() ?: 0} requests blocked on this tab"
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(5), 0, 0)
        })
        column.addView(shieldCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
        scroll.addView(column)
        return scroll
    }

    private fun createWebView(tab: BrowserTab): WebView {
        return WebView(this).apply {
            setBackgroundColor(Color.WHITE)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            settings.mediaPlaybackRequiresUserGesture = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            if (Build.VERSION.SDK_INT >= 26) settings.safeBrowsingEnabled = true
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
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
                    tab.blocked.incrementAndGet()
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
                    } catch (_: Throwable) { true }
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                        tab.url = url
                        tab.title = Uri.parse(url).host ?: url
                        if (tabs.getOrNull(activeTab) === tab) {
                            address.setText(url)
                            this@BrowserActivity.progress.visibility = View.VISIBLE
                            this@BrowserActivity.progress.progress = 8
                            refreshStatus()
                        }
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    this@BrowserActivity.progress.visibility = View.GONE
                    if (url != null && !tab.documentStartReady && blockerReady) injectPageRules(view, url)
                    refreshStatus()
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    if (tabs.getOrNull(activeTab) === tab) {
                        this@BrowserActivity.progress.progress = newProgress
                        this@BrowserActivity.progress.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
                    }
                }

                override fun onReceivedTitle(view: WebView?, pageTitle: String?) {
                    if (!pageTitle.isNullOrBlank()) tab.title = pageTitle
                    if (tabs.getOrNull(activeTab) === tab) tabsButton.text = "Tabs ${tabs.size}"
                }
            }
            setDownloadListener { url, _, _, _, _ ->
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Throwable) {
                    Toast.makeText(this@BrowserActivity, "No app can open this download.", Toast.LENGTH_SHORT).show()
                }
            }
        }.also { tab.webView = it }
    }

    private fun installPageRules(tab: BrowserTab, url: String) {
        val web = tab.webView ?: return
        tab.startScript?.remove()
        tab.startScript = null
        tab.documentStartReady = false
        if (!blockerReady) return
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
        val cssJson = JSONObject.quote(css)
        val scriptCode = if (scriptlets.isBlank()) "" else "try { $scriptlets } catch(e) {}"
        return """
            (function(){
              $scriptCode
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
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.hideSoftInputFromWindow(address.windowToken, 0)
        address.clearFocus()
        navigate(target)
    }

    private fun resolveAddress(raw: String): String {
        if (raw.startsWith("https://", true) || raw.startsWith("http://", true)) return raw
        if (!raw.contains(' ') && raw.contains('.') && !raw.startsWith(".")) return "https://$raw"
        return "https://www.google.com/search?q=${Uri.encode(raw)}"
    }

    private fun navigate(url: String) {
        if (!blockerReady) {
            pendingUrl = url
            status.text = "Waiting for Brave protection…"
            return
        }
        val tab = tabs.getOrNull(activeTab) ?: run { addTab(); tabs[activeTab] }
        val web = tab.webView ?: createWebView(tab)
        tab.previousUrl = tab.url
        tab.url = url
        tab.title = Uri.parse(url).host ?: url
        tab.blocked.set(0)
        pageArea.removeAllViews()
        pageArea.addView(web, FrameLayout.LayoutParams(-1, -1))
        address.setText(url)
        installPageRules(tab, url)
        progress.visibility = View.VISIBLE
        progress.progress = 0
        web.loadUrl(url)
        refreshStatus()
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

    private fun goForward() {
        tabs.getOrNull(activeTab)?.webView?.let { if (it.canGoForward()) it.goForward() }
    }

    private fun reload() {
        tabs.getOrNull(activeTab)?.webView?.reload() ?: showHome()
    }

    private fun toggleProtection() {
        blockerEnabled = !blockerEnabled
        shieldButton.text = if (blockerEnabled) "Shield · ON" else "Shield · OFF"
        refreshStatus()
    }

    private fun refreshStatus() {
        if (!::status.isInitialized) return
        val count = tabs.getOrNull(activeTab)?.blocked?.get() ?: 0
        status.text = when {
            !blockerReady -> "Loading Brave protection…"
            blockerEnabled -> "Brave protection on · $count blocked"
            else -> "Brave protection off · $count blocked"
        }
        if (::shieldButton.isInitialized) shieldButton.text = if (blockerEnabled) "Shield · ON" else "Shield · OFF"
    }

    private fun showProtectionDetails() {
        val count = tabs.getOrNull(activeTab)?.blocked?.get() ?: 0
        AlertDialog.Builder(this)
            .setTitle("Brave protection")
            .setMessage("${if (blockerEnabled) "Protection is on" else "Protection is off"} for this browser.\n\n$count requests blocked in this tab. The filter engine and bundled lists are from Brave's adblock-rust project.")
            .setPositiveButton(if (blockerEnabled) "Turn off" else "Turn on") { _, _ -> toggleProtection() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showTabs() {
        val labels = tabs.mapIndexed { index, tab ->
            val current = if (index == activeTab) "• " else "  "
            "$current${tab.title}\n${tab.url.ifBlank { "New tab" }}"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Tabs · ${tabs.size}")
            .setItems(labels) { _, index ->
                activeTab = index
                renderActiveTab()
            }
            .setPositiveButton("New tab") { _, _ -> addTab() }
            .setNegativeButton("Close current") { _, _ -> closeCurrentTab() }
            .show()
    }

    private fun closeCurrentTab() {
        if (tabs.size <= 1) {
            val tab = tabs[0]
            tab.webView?.let { pageArea.removeView(it); it.stopLoading(); it.destroy() }
            tabs[0] = BrowserTab()
            activeTab = 0
        } else {
            val removed = tabs.removeAt(activeTab)
            removed.startScript?.remove()
            removed.webView?.let { pageArea.removeView(it); it.stopLoading(); it.destroy() }
            activeTab = (activeTab - 1).coerceAtLeast(0)
        }
        renderActiveTab()
    }

    private fun showMenu() {
        val items = arrayOf("New tab", "Find in page", "Share page", "Clear browsing data", "Reload")
        AlertDialog.Builder(this)
            .setTitle("Menu")
            .setItems(items) { _, index ->
                when (index) {
                    0 -> addTab()
                    1 -> findInPage()
                    2 -> sharePage()
                    3 -> clearBrowsingData()
                    4 -> reload()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun findInPage() {
        val input = EditText(this).apply { hint = "Find on page"; setTextColor(fg); setHintTextColor(muted) }
        AlertDialog.Builder(this).setTitle("Find in page").setView(input)
            .setPositiveButton("Find") { _, _ -> tabs.getOrNull(activeTab)?.webView?.findAllAsync(input.text.toString()) }
            .setNegativeButton("Close", null).show()
    }

    private fun sharePage() {
        val url = tabs.getOrNull(activeTab)?.url.orEmpty()
        if (url.isBlank()) return
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"; putExtra(Intent.EXTRA_TEXT, url)
        }, "Share page"))
    }

    private fun clearBrowsingData() {
        AlertDialog.Builder(this).setTitle("Clear browsing data")
            .setMessage("Clear cached pages, cookies, and history stored by this browser?")
            .setPositiveButton("Clear") { _, _ ->
                tabs.forEach { it.webView?.clearHistory(); it.webView?.clearCache(true) }
                CookieManager.getInstance().removeAllCookies(null)
                CookieManager.getInstance().flush()
                Toast.makeText(this, "Browsing data cleared", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun showKeyboard() {
        address.post {
            address.requestFocus()
            (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.showSoftInput(address, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun textButton(label: String, color: Int, action: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 14f
        setTextColor(color)
        gravity = Gravity.CENTER
        setPadding(dp(10), dp(8), dp(10), dp(8))
        isClickable = true
        isFocusable = true
        setOnClickListener { action() }
    }

    private fun weightedButton() = LinearLayout.LayoutParams(0, dp(48), 1f)

    private fun rounded(color: Int, radius: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius.toFloat()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        val web = tabs.getOrNull(activeTab)?.webView
        if (web?.canGoBack() == true) web.goBack() else if (tabs.size > 1) closeCurrentTab() else showHome()
    }

    override fun onDestroy() {
        tabs.forEach { tab ->
            tab.startScript?.remove()
            tab.webView?.stopLoading()
            tab.webView?.destroy()
        }
        super.onDestroy()
    }
}
