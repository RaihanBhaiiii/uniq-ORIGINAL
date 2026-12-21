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
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.provider.MediaStore
import android.provider.DocumentsContract
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.SpannableString
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.Base64
import android.util.LruCache
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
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
import androidx.core.content.FileProvider
import androidx.webkit.ScriptHandler
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.uniqbrowser.sync.BrowserSyncManager
import com.uniqbrowser.sync.GitHubClient
import com.uniqbrowser.sync.ProfileStore
import com.uniqbrowser.sync.ReceivedTab
import com.uniqbrowser.sync.RemoteDevice
import com.uniqbrowser.anim.MotionKit
import com.uniqbrowser.anim.SplashScreen
import com.uniqbrowser.downloads.DownloadScheduler
import com.uniqbrowser.media.PictureInPictureHelper
import com.uniqbrowser.media.PlaybackControls
import com.uniqbrowser.media.PdfViewer
import com.uniqbrowser.media.QrShare
import com.uniqbrowser.media.ScreenshotHelper
import com.uniqbrowser.media.VoiceSearch
import com.uniqbrowser.privacy.BreachCheck
import com.uniqbrowser.privacy.HttpsOnly
import com.uniqbrowser.privacy.SitePrivacy
import com.uniqbrowser.privacy.TabLock
import com.uniqbrowser.stats.AdblockStats
import com.uniqbrowser.store.BookmarkStore
import com.uniqbrowser.store.HistoryStore
import com.uniqbrowser.store.TabSessionStore
import com.uniqbrowser.sync.SendHistory
import com.uniqbrowser.sync.SyncWorker
import com.uniqbrowser.ui.DynamicColor
import com.uniqbrowser.ui.ErrorStates
import com.uniqbrowser.ui.Haptics
import com.uniqbrowser.ui.UniqWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import android.view.ViewGroup
import androidx.dynamicanimation.animation.DynamicAnimation
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class BrowserActivity : Activity() {
    // Resolved per profile, so each profile has fully separate bookmarks, history, tabs,
    // logins and GitHub account.
    private val prefs by lazy { ProfileStore.prefs(this) }
    private val tabSessionStore by lazy { TabSessionStore(this) }
    private val historyStore: HistoryStore by lazy { HistoryStore(this) }
    private val bookmarkStore: BookmarkStore by lazy { BookmarkStore(this) }
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var mediaControlReceiver: PlaybackControls.MediaControlReceiver? = null
    private var pendingLockedTabUrl: String? = null
    private val tabUnlockedForSession = mutableSetOf<String>()
    private var launchIncognitoTab = false

    private var themeMode = THEME_SYSTEM
    private var blockerEnabled = true

    private val darkMode: Boolean
        get() = when (themeMode) {
            THEME_DARK -> true
            THEME_LIGHT -> false
            else -> (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        }

    private val bg: Int get() = DynamicColor.themeColors(prefs, darkMode).bg
    private val surface: Int get() = DynamicColor.themeColors(prefs, darkMode).surface
    private val raised: Int get() = DynamicColor.themeColors(prefs, darkMode).raised
    private val fg: Int get() = if (darkMode) Color.rgb(232, 236, 244) else Color.rgb(17, 24, 39)
    private val muted: Int get() = if (darkMode) Color.rgb(154, 164, 181) else Color.rgb(102, 112, 133)
    private val accent: Int get() = DynamicColor.accent(this, prefs, darkMode)
    // Text that sits on an accent-filled control.
    private val onAccent: Int get() = Color.WHITE
    private val omnibox: Int get() = if (darkMode) Color.rgb(26, 33, 48) else Color.rgb(237, 241, 248)
    private val divider: Int get() = if (darkMode) Color.rgb(35, 43, 58) else Color.rgb(227, 232, 240)
    private val scrim: Int get() = Color.argb(if (darkMode) 184 else 112, 4, 7, 14)
    private val incognitoPill: Int get() = if (darkMode) Color.rgb(34, 28, 52) else Color.rgb(48, 40, 74)
    private val incognitoHint: Int = Color.rgb(200, 192, 226)

    // New-tab page: layered canvas, frosted cards and tinted tiles.
    private val ntpBg: Int get() = if (darkMode) Color.rgb(10, 18, 32) else Color.rgb(238, 244, 255)
    private val ntpPill: Int get() = if (darkMode) Color.rgb(24, 33, 52) else Color.WHITE
    private val ntpCard: Int get() = if (darkMode) Color.rgb(20, 26, 36) else Color.WHITE
    private val ntpTile: Int get() = if (darkMode) Color.rgb(33, 42, 58) else Color.rgb(237, 241, 248)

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
        val scrollByUrl: MutableMap<String, Int> = HashMap(),
        var icon: Bitmap? = null,
        var thumbnail: Bitmap? = null,
        val incognito: Boolean = false,
        var group: String = "",
        var lastActive: Long = System.currentTimeMillis()
    )

    private data class HistoryEntry(val title: String, val url: String, val time: Long)

    private data class Shortcut(val label: String, val url: String)

    private data class DownloadInfo(
        val id: Long,
        val title: String,
        val status: Int,
        val progress: Int,
        val mimeType: String?,
        val localUri: Uri?,
        val kind: String = "system",
        val size: Long = -1L,
        val url: String = ""
    )

    private data class UserScript(
        val id: String,
        val name: String,
        val source: String,
        val matches: List<String>,
        val enabled: Boolean
    )

    // Bookmarks and reading-list items share the same shape and storage format. The
    // id/updatedAt/deleted fields let deletions travel to other devices as tombstones.
    private data class SavedPage(
        val title: String,
        val url: String,
        val time: Long,
        val id: String = "",
        val updatedAt: Long = 0L,
        val deleted: Boolean = false
    )

    private data class SavedLogin(
        val host: String,
        val username: String,
        val password: String,
        val time: Long
    )

    private data class SiteDecision(
        val origin: String,
        val kind: String,
        val allowed: Boolean,
        val time: Long
    )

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
    private var pageImmersive = false
    private var toolbarAnimating = false
    // Top controls, exactly as Chromium keeps them: the offset is 0 while the bar is fully
    // shown and -topBarHeight once it is gone.
    private var topControlsOffset = 0f
    // Padding of pageArea that stays fixed during a drag or a settle animation, so the
    // WebView is not re-laid-out on every frame (that was the shaking). It is changed only
    // when the bar reaches a resting state.
    private var controlsBasePadding = 0
    private var controlsScrollBeginOffset = 0f
    private var controlsScrollDelta = 0f
    // TopControlsState in Chromium: 0 = both (free to hide or show), 1 = shown (a scroll
    // that would hide it is refused), 2 = hidden (a scroll that would show it is refused).
    private var controlsPermittedState = 0
    private var controlsAnimation: ValueAnimator? = null
    // Bumped for every animation so a cancelled animator cannot write a stale offset.
    private var controlsAnimationId = 0
    private var scrollSequenceActive = false
    private val controlsHandler = Handler(Looper.getMainLooper())
    private val controlsScrollEnd = Runnable { endScrollSequence() }
    private var ignoreTopReset = false
    private var controlsTouchActive = false
    // True while a finger is on the toolbar itself: the bar must stay put.
    private var controlsTouchHold = false
    // Accumulates tiny scroll deltas so micro-jitter cannot trigger hide/show.
    private var pendingScrollAccum = 0f
    private var pendingScrollDir = 0
    private val scrollMicroThreshold by lazy { dp(6).toFloat() }
    private var controlsSuppressScrollUntil = 0L
    private var lastInnerScrollAt = 0L
    private var activeOverlay: View? = null
    private var forceUpdateOverlay: View? = null
    private var forceUpdateInfo: AppUpdateInfo? = null
    private var forceUpdateProgress: ProgressBar? = null
    private var forceUpdateStatus: TextView? = null
    private var forceUpdateButton: TextView? = null
    private var forceUpdateInProgress = false
    private var pendingUpdateInstallFile: File? = null
    private var waitingForInstallPermission = false
    private var forceUpdateBackCallback: android.window.OnBackInvokedCallback? = null
    private var findBar: LinearLayout? = null
    private var findField: EditText? = null

    private var refreshIndicator: View? = null
    private var pullTracking = false
    private var pullRevealOnly = false
    private var pullRefreshing = false
    private var pullStartY = 0f
    private var pullDistance = 0f
    private var pullStartX = 0f

    private var pendingDownload: Array<String?>? = null
    private var pendingBlobDownload: Array<String?>? = null
    private var pendingFileChooser: ValueCallback<Array<Uri>>? = null
    private val customDownloadsLock = Any()
    private var downloadLocationView: TextView? = null
    private var shortcuts = mutableListOf<Shortcut>()
    private val faviconCache = LruCache<String, Bitmap>(64)
    private var fullscreenHolder: FrameLayout? = null
    private var fullscreenCallback: WebChromeClient.CustomViewCallback? = null
    private var fullscreenOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    private var playbackActive = false

    // Reader mode, translation, downloads and the app lock keep their own lightweight
    // state so the browser itself stays the same screen it was.
    private var readerTheme = ReaderMode.THEME_LIGHT
    private var readerTextSize = 18
    private var readerOverlay: View? = null
    private val translationOfferedFor = mutableSetOf<String>()
    private var pendingTranslateTarget = "en"
    private var translateOfferBar: View? = null
    private val customDownloadQueue = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "uniq-folder-download").apply { isDaemon = true }
    }
    private var downloadSort = "newest"
    private var appLockEnabled = false
    private var lockPasswords = false
    private var appLocked = false
    private var authenticating = false
    private var lockOverlay: View? = null
    private var pendingUnlockAction: (() -> Unit)? = null

    private var userScripts = mutableListOf<UserScript>()
    private var pendingSitePermission: (() -> Unit)? = null
    private var loginPromptVisible = false
    private var sync: BrowserSyncManager? = null
    private var avatarButton: FrameLayout? = null
    private var accountPageView: View? = null
    private var avatarBitmap: Bitmap? = null
    private var syncStatusView: TextView? = null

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
    private var homeSpacer: View? = null
    private var newTabButton: View? = null
    private var moreButton: View? = null
    private var searchScrim: View? = null
    private var toolbarControlsAnimator: ValueAnimator? = null
    private var suggestList: LinearLayout? = null
    private lateinit var bottomBar: LinearLayout
    private var bottomTabsButton: TextView? = null
    private var bottomBackButton: FrameLayout? = null
    private var bottomForwardButton: FrameLayout? = null
    private var pageBottomPadding = 0
    private var homeClockView: TextView? = null
    private var homeClockRunnable: Runnable? = null
    private val homeClockHandler = Handler(Looper.getMainLooper())
    private val suggestRows = mutableListOf<LinearLayout>()
    private var trendHeader: TextView? = null
    private var trendList: LinearLayout? = null
    private val trendRows = mutableListOf<LinearLayout>()

    // WebView's stock UA carries legacy tokens ("Version/4.0", "; wv") and an old Chrome
    // number, which makes Google serve its ancient basic-HTML results page. Report a plain
    // modern mobile Chrome UA built from the real engine version instead.
    private val browserUserAgent: String by lazy {
        val real = try {
            WebSettings.getDefaultUserAgent(this)
        } catch (_: Throwable) {
            ""
        }
        val major = Regex("Chrome/(\\d+)").find(real)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        // Chrome 100+ is plenty for Google's modern results page, and Android 7 devices
        // (Chrome/WebView 119 is the last build for Nougat) keep their real version.
        if (major >= 100) {
            real.replace("; wv)", ")").replace("; wv;", ";").replace(" Version/4.0", "")
        } else {
            val android = Build.VERSION.RELEASE?.takeIf { it.isNotBlank() } ?: "14"
            val model = (Build.MODEL ?: "")
                .replace(';', ' ').replace(')', ' ').replace('(', ' ')
                .trim().ifEmpty { "K" }
            "Mozilla/5.0 (Linux; Android $android; $model) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/119.0.6045.193 Mobile Safari/537.36"
        }
    }

    // Desktop site mode reports a desktop Chrome UA and uses a wide viewport, so sites
    // serve their full layout instead of the mobile one.
    private val desktopUserAgent: String by lazy {
        val chrome = Regex("Chrome/(\\d+)").find(browserUserAgent)?.groupValues?.get(1) ?: "119"
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/$chrome.0.0.0 Safari/537.36"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ProfileStore.ensureDefault(this)
        loadPreferences()
        // v1.4: widget / app-shortcut launch modes (see UniqWidgetProvider).
        launchIncognitoTab = intent?.getStringExtra(UniqWidgetProvider.EXTRA_LAUNCH_MODE) == UniqWidgetProvider.MODE_INCOGNITO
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
        when (intent?.getStringExtra(UniqWidgetProvider.EXTRA_LAUNCH_MODE)) {
            UniqWidgetProvider.MODE_SEARCH -> address.post { address.requestFocus(); showKeyboard() }
            UniqWidgetProvider.MODE_VOICE -> address.post { startVoiceSearch() }
        }
        DownloadCenter.init(applicationContext)
        sync = BrowserSyncManager(applicationContext, prefs, createSyncListener())
        SyncWorker.enqueuePeriodic(applicationContext)
        mediaControlReceiver = PlaybackControls.register(
            this,
            onPlayPause = { wantPlaying ->
                tabs.getOrNull(activeTab)?.webView?.let { web ->
                    val js = if (wantPlaying) {
                        "document.querySelectorAll('video,audio').forEach(function(m){m.play().catch(function(){})})"
                    } else {
                        "document.querySelectorAll('video,audio').forEach(function(m){m.pause()})"
                    }
                    web.evaluateJavascript(js, null)
                    // If the page never reports back (no media element), update
                    // state after a short delay so the notification does not lie.
                    web.postDelayed({
                        if (playbackActive != wantPlaying) onPlaybackChanged(wantPlaying)
                    }, 600)
                }
            },
            onStop = {
                playbackActive = false
                try {
                    stopService(Intent(this, PlaybackService::class.java))
                } catch (_: Throwable) {
                }
            }
        )
        renderAvatar()
        sync?.avatarUrl()?.takeIf { it.isNotBlank() }?.let { loadAvatar(it) }
        val initialIntent = intent
        val initialData = initialIntent?.data
        val isOAuthCallback = isGitHubOAuthCallback(initialData)
        val startUrl = if (isOAuthCallback) null else initialData?.toString()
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
        if (!standaloneMode) restoreSession()
        if (startUrl.isNullOrBlank()) {
            if (tabs.isEmpty()) addTab(incognito = launchIncognitoTab) else renderActiveTab()
        } else {
            // A link opened from another app gets its own tab, so the pages that were
            // open before the process died are still waiting in the tab switcher.
            addTab()
            pendingUrl = startUrl
        }
        startBlocker()
        if (!standaloneMode) sync?.start()
        if (isOAuthCallback && initialIntent != null) handleGitHubOAuthCallback(initialIntent)
        checkForRequiredUpdate()
        maybeShowLockScreen()
    }

    private fun checkForRequiredUpdate() {
        val installedVersion = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "1.3.0"
        } catch (_: Throwable) {
            "1.3.0"
        }
        AppUpdate.check(installedVersion) { update ->
            if (update != null && !isFinishing && !isDestroyed && forceUpdateOverlay == null) {
                showForceUpdateScreen(update)
            }
        }
    }

    private fun showForceUpdateScreen(update: AppUpdateInfo) {
        forceUpdateInfo = update
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(bg)
            isClickable = true
            isFocusable = true
            isFocusableInTouchMode = true
            elevation = dp(24).toFloat()
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(24), dp(28), dp(24))
        }

        val appIcon = ImageView(this).apply {
            setImageDrawable(packageManager.getApplicationIcon(applicationInfo))
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Uniq app icon"
        }
        content.addView(appIcon, LinearLayout.LayoutParams(dp(72), dp(72)).apply {
            bottomMargin = dp(24)
        })

        content.addView(TextView(this).apply {
            text = "Update required"
            textSize = 25f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(fg)
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-1, -2))

        content.addView(TextView(this).apply {
            text = "Version ${update.latestVersion}"
            textSize = 14f
            setTextColor(muted)
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        val notes = TextView(this).apply {
            text = update.releaseNotes.ifBlank { "Install the latest version to continue using Uniq." }
            textSize = 16f
            setTextColor(fg)
            gravity = Gravity.CENTER
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        content.addView(ScrollView(this).apply {
            isFillViewport = false
            addView(notes)
        }, LinearLayout.LayoutParams(-1, 0, 1f).apply {
            topMargin = dp(22)
            bottomMargin = dp(20)
        })

        val status = TextView(this).apply {
            textSize = 14f
            setTextColor(muted)
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        forceUpdateStatus = status
        content.addView(status, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = dp(12)
        })

        val downloadProgress = ProgressBar(
            this,
            null,
            android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            progress = 0
            progressTintList = android.content.res.ColorStateList.valueOf(accent)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(surface)
            visibility = View.GONE
        }
        forceUpdateProgress = downloadProgress
        content.addView(downloadProgress, LinearLayout.LayoutParams(-1, dp(8)).apply {
            bottomMargin = dp(16)
        })

        val button = TextView(this).apply {
            text = "Update Now"
            textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            background = rounded(accent, dp(14))
            setOnClickListener { beginUpdateDownload() }
        }
        forceUpdateButton = button
        content.addView(button, LinearLayout.LayoutParams(-1, dp(54)))

        overlay.addView(content, FrameLayout.LayoutParams(-1, -1))
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        overlay.bringToFront()
        overlay.requestFocus()
        forceUpdateOverlay = overlay

        if (Build.VERSION.SDK_INT >= 33) {
            val callback = android.window.OnBackInvokedCallback { }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_OVERLAY,
                callback
            )
            forceUpdateBackCallback = callback
        }
    }

    private fun beginUpdateDownload() {
        if (forceUpdateInProgress) return
        val update = forceUpdateInfo ?: return
        pendingUpdateInstallFile?.takeIf { it.isFile && it.length() > 0L }?.let {
            installUpdateApk(it)
            return
        }

        forceUpdateInProgress = true
        forceUpdateButton?.isEnabled = false
        forceUpdateButton?.alpha = 0.7f
        forceUpdateButton?.text = "Downloading…"
        forceUpdateProgress?.apply {
            progress = 0
            isIndeterminate = false
            visibility = View.VISIBLE
        }
        forceUpdateStatus?.apply {
            text = "Starting download… 0%"
            setTextColor(muted)
            visibility = View.VISIBLE
        }

        AppUpdate.download(
            this,
            update,
            onProgress = { percent ->
                val bar = forceUpdateProgress ?: return@download
                if (percent == null) {
                    bar.isIndeterminate = true
                    forceUpdateStatus?.text = "Downloading update…"
                } else {
                    bar.isIndeterminate = false
                    bar.progress = percent
                    forceUpdateStatus?.text = "Downloading update… $percent%"
                }
            },
            onComplete = { file, error ->
                forceUpdateInProgress = false
                forceUpdateButton?.isEnabled = true
                forceUpdateButton?.alpha = 1f
                if (file != null) {
                    pendingUpdateInstallFile = file
                    forceUpdateStatus?.text = "Download complete. Opening installer…"
                    forceUpdateStatus?.setTextColor(muted)
                    forceUpdateButton?.text = "Update Now"
                    installUpdateApk(file)
                } else {
                    forceUpdateProgress?.visibility = View.GONE
                    forceUpdateStatus?.text = "Download failed: ${error ?: "Please try again."}"
                    forceUpdateStatus?.setTextColor(Color.rgb(190, 35, 35))
                    forceUpdateStatus?.visibility = View.VISIBLE
                    forceUpdateButton?.text = "Retry"
                }
            }
        )
    }

    private fun installUpdateApk(apkFile: File) {
        if (!apkFile.isFile || apkFile.length() == 0L) {
            pendingUpdateInstallFile = null
            forceUpdateStatus?.text = "The downloaded update is missing. Tap Retry to download it again."
            forceUpdateStatus?.setTextColor(Color.rgb(190, 35, 35))
            forceUpdateStatus?.visibility = View.VISIBLE
            forceUpdateButton?.text = "Retry"
            return
        }

        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            pendingUpdateInstallFile = apkFile
            waitingForInstallPermission = true
            forceUpdateStatus?.text = "Allow Uniq to install updates in Android settings, then return here."
            forceUpdateStatus?.setTextColor(muted)
            forceUpdateStatus?.visibility = View.VISIBLE
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (_: Throwable) {
                waitingForInstallPermission = false
                forceUpdateStatus?.text = "Allow Uniq to install unknown apps in Android settings, then tap Update Now."
            }
            return
        }

        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apkFile)
            val installerIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                clipData = android.content.ClipData.newUri(contentResolver, "Uniq update", uri)
            }
            startActivity(installerIntent)
        } catch (error: Throwable) {
            forceUpdateStatus?.text = "Could not open Android installer. Tap Retry to try again."
            forceUpdateStatus?.setTextColor(Color.rgb(190, 35, 35))
            forceUpdateStatus?.visibility = View.VISIBLE
            forceUpdateButton?.text = "Retry"
        }
    }

    private fun applySystemBars() {
        if (Build.VERSION.SDK_INT < 35) {
            window.statusBarColor = bg
            window.navigationBarColor = bg
        } else {
            // Android 15+ lays every window out behind the system bars and ignores the bar
            // colours, so the root insets itself instead (see buildBrowserUi).
            window.setDecorFitsSystemWindows(false)
        }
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
            background = toolbarBackground(false)
            elevation = dp(3).toFloat()
            clipToPadding = false
        }

        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(7), dp(6), dp(7))
        }
        toolbarRow = toolbar
        val home = iconButton(R.drawable.ic_home, "Home") { showHome() }
        homeButton = home
        toolbar.addView(home, LinearLayout.LayoutParams(dp(42), dp(44)))
        // Chrome's new-tab header has no omnibox: this spacer pushes the profile, tab
        // count and menu to the right while the address bar is hidden.
        val spacer = View(this).apply { visibility = View.GONE }
        homeSpacer = spacer
        toolbar.addView(spacer, LinearLayout.LayoutParams(0, 1, 1f))

        address = EditText(this).apply {
            hint = "Search or type URL"
            setHintTextColor(muted)
            setTextColor(fg)
            textSize = 15f
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setPadding(dp(18), 0, dp(14), 0)
            background = omniboxBackground(omnibox, accent, 23)
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0)
            compoundDrawablePadding = dp(8)
            compoundDrawables?.getOrNull(0)?.setTint(accent)
                                setSelectAllOnFocus(true)
                    setOnLongClickListener {
                        Haptics.longPress(address, prefs)
                        showAddressMenu()
                        true
                    }
                    setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE ||
                    event?.keyCode == KeyEvent.KEYCODE_ENTER
                ) {
                    openAddress()
                    true
                } else false
            }
        }
        toolbar.addView(address, LinearLayout.LayoutParams(0, dp(46), 1f).apply {
            leftMargin = dp(4)
            rightMargin = dp(4)
        })

        val newTab = iconButton(R.drawable.ic_add, "New tab", iconTint = accent, bgColor = DynamicColor.tint(accent, 0.14f)) { addTab() }
        newTabButton = newTab
        toolbar.addView(newTab, LinearLayout.LayoutParams(dp(44), dp(44)))

        tabsButton = TextView(this).apply {
            text = "1"
            textSize = 13f
            setTextColor(accent)
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = tabCountBox()
            isClickable = true
            isFocusable = true
            attachPressFeedback(this)
            setOnClickListener {
                Haptics.toggle(this@BrowserActivity, prefs)
                showTabSwitcher()
            }
        }
        toolbar.addView(tabsButton, LinearLayout.LayoutParams(dp(36), dp(29)).apply { rightMargin = dp(2) })

        val more = iconButton(R.drawable.ic_more_vert, "More options") { showSidebar() }
        moreButton = more
        toolbar.addView(more, LinearLayout.LayoutParams(dp(40), dp(44)))

        val avatar = FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            contentDescription = "Account"
            setOnClickListener { openAccountPage() }
        }
        avatarButton = avatar
        toolbar.addView(avatar, LinearLayout.LayoutParams(dp(40), dp(44)))
        // Toolbar order matches Chrome: home, [omnibox], profile, tab count, menu.
        toolbar.removeView(avatar)
        toolbar.addView(avatar, toolbar.indexOfChild(tabsButton))
        renderAvatar()
        topBar.addView(toolbar, LinearLayout.LayoutParams(-1, -2))

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = android.content.res.ColorStateList.valueOf(accent)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(surface)
            visibility = View.GONE
        }
        topBar.addView(progress, LinearLayout.LayoutParams(-1, dp(2)))

        content.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        suggestPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // Keep the popup content visually flat; the search surface behind it
            // already supplies the background color.
            setBackgroundColor(Color.TRANSPARENT)
            elevation = 0f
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

        // One-hand dock: the actions people use constantly, in a floating glass pill.
        buildBottomBar()
        root.addView(bottomBar, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(10)
        })
        if (standaloneMode || !prefs.getBoolean(KEY_BOTTOM_BAR, true)) bottomBar.visibility = View.GONE

        setContentView(root)

        // Edge to edge is forced from Android 15 on: the root takes the status bar, the
        // navigation bar and the keyboard as padding, which also keeps the address bar
        // above the keyboard the way adjustResize used to.
        if (Build.VERSION.SDK_INT >= 35) {
            root.setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.ime()
                )
                if (view.paddingTop != bars.top || view.paddingBottom != bars.bottom) {
                    view.setPadding(0, bars.top, 0, bars.bottom)
                }
                insets
            }
            root.requestApplyInsets()
        }

        // Keep the keyboard down on launch: the omnibox must not take focus until the
        // user taps the search bar.
        address.clearFocus()
        root.isFocusableInTouchMode = true
        root.requestFocus()
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(root.windowToken, 0)

        topBar.post {
            topBarHeight = topBar.height
            pageBottomPadding = if (::bottomBar.isInitialized && bottomBar.visibility == View.VISIBLE) dp(72) else 0
            settleChrome()
            (suggestPanel.layoutParams as? FrameLayout.LayoutParams)?.topMargin = topBarHeight
            suggestPanel.requestLayout()
            if (standaloneMode) {
                // Installed site: show the page only, with no browser chrome.
                topBar.visibility = View.GONE
                topBarHeight = 0
                controlsBasePadding = 0
                pageBottomPadding = 0
                if (::bottomBar.isInitialized) bottomBar.visibility = View.GONE
                pageArea.setPadding(0, 0, 0, 0)
                suggestPanel.visibility = View.GONE
            }
        }
        // The bar changes height on rotation, when the find row opens and when the progress
        // hairline appears. The page inset and the resting offset have to follow it, or the
        // page would sit under the bar (or leave a strip of background) after the change.
        topBar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (!::topBar.isInitialized) return@addOnLayoutChangeListener
            val height = topBar.height
            if (height > 0 && height != topBarHeight) {
                topBar.post {
                    if (!::topBar.isInitialized || toolbarAnimating) return@post
                    settleChrome()
                }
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
        thread(name = "brave-filter-init") {
            try {
                val rules = FilterUpdater.load(applicationContext, prefs)
                val ready = NativeAdBlocker.nativeInit(rules.text, rules.resources)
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
                    maybeCheckFilterUpdates()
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
        tabs[activeTab].lastActive = System.currentTimeMillis()
        renderActiveTab()
        if (incognito) {
            Toast.makeText(this, "Incognito tab — nothing is saved to history", Toast.LENGTH_SHORT).show()
        }
    }

    private fun renderActiveTab() {
        accountPageView = null
        hideFindBar()
        stopHomeClock()
        if (tabs.isEmpty()) {
            tabs.add(BrowserTab())
            activeTab = 0
        }
        val tab = tabs[activeTab]
        // v1.4: a locked tab shows the unlock prompt instead of its page.
        if (TabLock.isLocked(this, tab.url) && tab.url !in tabUnlockedForSession) {
            pendingLockedTabUrl = tab.url
            TabLock.promptUnlock(this, tab.url,
                onUnlocked = {
                    pendingLockedTabUrl = null
                    tabUnlockedForSession.add(tab.url)
                    renderActiveTab()
                },
                onDenied = {
                    pendingLockedTabUrl = null
                    showHome()
                })
            return
        }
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
            if (!standaloneMode) {
                pageArea.addView(buildHomePanel(), FrameLayout.LayoutParams(-1, -1))
                address.setText("")
                applyHomeChrome(true)
                revealChrome()
            }
        } else {
            detach(web)
            pageArea.addView(web, FrameLayout.LayoutParams(-1, -1))
            applyHomeChrome(false)
            syncAddress(tab.url)
            revealChrome()
        }
        updateTabsButton()
        trimBackgroundWebViews()
    }

    // Each live WebView is a renderer of its own, so only the tabs closest to the active
    // one stay in memory. The rest keep their address and scroll position and load again
    // when they are picked, the same way Chrome discards background tabs.
    private fun trimBackgroundWebViews() {
        val live = tabs.withIndex().filter { it.value.webView != null }
        if (live.size <= MAX_LIVE_TABS) return
        val keep = live.sortedByDescending { it.value.lastActive }
            .take(MAX_LIVE_TABS)
            .map { it.index }
            .toMutableSet()
        keep.add(activeTab)
        tabs.forEachIndexed { index, tab ->
            if (index in keep) return@forEachIndexed
            val web = tab.webView ?: return@forEachIndexed
            rememberScroll(tab, web.scrollY)
            tab.startScript?.remove()
            tab.startScript = null
            tab.documentStartReady = false
            detach(web)
            web.stopLoading()
            web.destroy()
            tab.webView = null
        }
    }

    private fun applyTabChrome(tab: BrowserTab) {
        if (!::address.isInitialized) return
        if (tab.incognito) {
            address.hint = "Incognito — search or type URL"
            address.setHintTextColor(incognitoHint)
            address.setTextColor(Color.WHITE)
            address.background = omniboxBackground(incognitoPill, DynamicColor.tint(accent, 0.6f), 23)
        } else {
            address.hint = "Search or type URL"
            address.setHintTextColor(muted)
            address.setTextColor(fg)
            address.background = omniboxBackground(omnibox, divider, 23)
        }
    }

    private fun updateTabsButton() {
        if (!::tabsButton.isInitialized) return
        tabsButton.text = tabs.size.toString()
        tabsButton.contentDescription = "Tabs, " + tabs.size + " open"
        updateBottomNav()
    }

    private fun buildHomePanel(): View {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            background = homeBackground()
            attachScrollHide(this)
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(6), dp(18), dp(28))
        }
        column.addView(buildHomeClock(), LinearLayout.LayoutParams(-1, -2))
        column.addView(buildWordmark(), LinearLayout.LayoutParams(-1, -2))
        column.addView(buildHomeSearchBar(), LinearLayout.LayoutParams(-1, dp(58)))
        // The new tab page is configurable: shortcuts, recents, news and downloads can
        // each be turned off from the New tab page settings.
        if (prefs.getBoolean(KEY_NTP_SHORTCUTS, true)) {
            column.addView(homeSectionTitle("Shortcuts"), LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(18)
            })
            column.addView(buildMostVisitedCard(), LinearLayout.LayoutParams(-1, -2))
        }
        if (prefs.getBoolean(KEY_NTP_RECENT, true)) {
            val recent = buildRecentCard()
            if (recent != null) {
                column.addView(homeSectionTitle("Recent"), LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = dp(16)
                })
                column.addView(recent, LinearLayout.LayoutParams(-1, -2))
            }
        }
        if (prefs.getBoolean(KEY_NTP_NEWS, true)) {
            column.addView(homeSectionTitle("Discover"), LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(16)
            })
            column.addView(buildDiscoverFeed(), LinearLayout.LayoutParams(-1, -2))
        }

        if (!blockerReady) {
            column.addView(buildBlockerNotice(), LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(16)
            })
        }

        if (prefs.getBoolean(KEY_NTP_DOWNLOADS, true)) {
            column.addView(homeSectionTitle("Downloads"), LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(16)
            })
            column.addView(buildHomeDownloadsCard(), LinearLayout.LayoutParams(-1, -2))
        }

        scroll.addView(column)
        startHomeClock()
        return scroll
    }

    // ---- Premium new-tab page ------------------------------------------------

    private fun buildHomeClock(): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(16), 0, 0)
        }
        val time = TextView(this).apply {
            text = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
            textSize = 42f
            setTextColor(fg)
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            includeFontPadding = false
            letterSpacing = 0.01f
        }
        homeClockView = time
        box.addView(time, LinearLayout.LayoutParams(-2, -2))
        box.addView(TextView(this).apply {
            text = SimpleDateFormat("EEEE, MMMM d", Locale.getDefault()).format(Date())
            textSize = 13f
            setTextColor(muted)
            gravity = Gravity.CENTER
            letterSpacing = 0.03f
            setPadding(0, dp(6), 0, 0)
        }, LinearLayout.LayoutParams(-2, -2))
        updateHomeClock()
        return box
    }

    private fun updateHomeClock() {
        val view = homeClockView ?: return
        if (!view.isAttachedToWindow) return
        view.text = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
    }

    private fun startHomeClock() {
        stopHomeClock()
        val runnable = object : Runnable {
            override fun run() {
                updateHomeClock()
                homeClockHandler.postDelayed(this, 15_000L)
            }
        }
        homeClockRunnable = runnable
        homeClockHandler.post(runnable)
    }

    private fun stopHomeClock() {
        homeClockRunnable?.let { homeClockHandler.removeCallbacks(it) }
        homeClockRunnable = null
    }

    private fun homeSectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 12f
        setTextColor(muted)
        letterSpacing = 0.09f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(dp(6), 0, 0, dp(8))
    }

    private fun homeBackground(): Drawable {
        val key = prefs.getString(KEY_NTP_WALLPAPER, "aurora") ?: "aurora"
        val colors = when (key) {
            "midnight" -> if (darkMode) intArrayOf(0xFF070B1A.toInt(), 0xFF0D1430.toInt(), 0xFF181038.toInt())
            else intArrayOf(0xFFEDF1FF.toInt(), 0xFFF3EEFF.toInt(), 0xFFEAF3FF.toInt())
            "ocean" -> if (darkMode) intArrayOf(0xFF04131E.toInt(), 0xFF072436.toInt(), 0xFF0A3146.toInt())
            else intArrayOf(0xFFE6F6FB.toInt(), 0xFFE4F0FB.toInt(), 0xFFEDF7FF.toInt())
            "sunset" -> if (darkMode) intArrayOf(0xFF1A1026.toInt(), 0xFF2A1428.toInt(), 0xFF170F1E.toInt())
            else intArrayOf(0xFFFFF1F2.toInt(), 0xFFFFEFF8.toInt(), 0xFFF1F0FF.toInt())
            else -> if (darkMode) intArrayOf(0xFF0A1220.toInt(), 0xFF0D1A2B.toInt(), 0xFF11162A.toInt())
            else intArrayOf(0xFFEAF2FF.toInt(), 0xFFF0F6FF.toInt(), 0xFFF7F2FF.toInt())
        }
        return GradientDrawable(GradientDrawable.Orientation.TL_BR, colors)
    }

    private fun buildRecentCard(): View? {
        val history = loadHistory()
        if (history.isEmpty()) return null
        val seen = mutableSetOf<String>()
        val entries = history.filter { seen.add(it.url.substringBefore('#')) }.take(5)
        if (entries.isEmpty()) return null
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = roundedStroke(ntpCard, dp(26), divider, dp(1))
            elevation = dp(1).toFloat()
        }
        entries.forEach { entry ->
            val host = try {
                Uri.parse(entry.url).host?.removePrefix("www.")
            } catch (_: Throwable) {
                null
            } ?: entry.url
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(9), dp(8), dp(9))
                isClickable = true
                isFocusable = true
                contentDescription = entry.title.ifBlank { host }
                attachPressFeedback(this)
                setOnClickListener {
                    Haptics.toggle(this@BrowserActivity, prefs)
                    navigate(entry.url)
                }
            }
            row.addView(TextView(this).apply {
                text = host.take(1).uppercase(Locale.ROOT)
                textSize = 14f
                setTextColor(onAccent)
                gravity = Gravity.CENTER
                typeface = Typeface.DEFAULT_BOLD
                background = circle(accent)
            }, LinearLayout.LayoutParams(dp(34), dp(34)).apply { rightMargin = dp(12) })
            val labels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            labels.addView(TextView(this).apply {
                text = entry.title.ifBlank { host }
                textSize = 14f
                setTextColor(fg)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(-1, -2))
            labels.addView(TextView(this).apply {
                text = host
                textSize = 11.5f
                setTextColor(muted)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
            }, LinearLayout.LayoutParams(-1, -2))
            row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(TextView(this).apply {
                text = relativeTime(entry.time)
                textSize = 11f
                setTextColor(muted)
                setPadding(dp(8), 0, 0, 0)
            })
            card.addView(row, LinearLayout.LayoutParams(-1, -2))
        }
        return card
    }

    private fun buildBlockerNotice(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = rounded(ntpCard, dp(24))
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
        return card
    }

    private fun buildHomeSearchBar(): View {
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = omniboxBackground(ntpPill, DynamicColor.tint(accent, 0.4f), 29)
            setPadding(dp(18), 0, dp(18), 0)
            elevation = dp(2).toFloat()
            isClickable = true
            isFocusable = true
            contentDescription = "Search or type a URL"
            attachPressFeedback(this)
            setOnClickListener {
                Haptics.toggle(this@BrowserActivity, prefs)
                openHomeSearch()
            }
        }
        pill.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_search)
            setColorFilter(accent)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { rightMargin = dp(12) })
        pill.addView(TextView(this).apply {
            text = "Search or type a URL"
            textSize = 16f
            setTextColor(muted)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, -2, 1f))
        return pill
    }

    private fun buildMostVisitedCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(14), dp(8), dp(8))
            background = roundedStroke(ntpCard, dp(26), divider, dp(1))
            elevation = dp(1).toFloat()
        }
        val strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(6), 0, dp(6), 0)
        }
        shortcuts.forEach { shortcut ->
            strip.addView(buildVisitedTile(shortcut), LinearLayout.LayoutParams(dp(78), -2))
        }
        strip.addView(buildVisitedAddTile(), LinearLayout.LayoutParams(dp(78), -2))
        val scroller = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
        }
        scroller.addView(strip)
        card.addView(scroller, LinearLayout.LayoutParams(-1, -2))
        return card
    }

    // ------------------------------------------------- reader mode and translation

    private fun enterReaderMode() {
        val web = tabs.getOrNull(activeTab)?.webView
        if (web == null) {
            Toast.makeText(this, "Open an article first", Toast.LENGTH_SHORT).show()
            return
        }
        web.evaluateJavascript(ReaderMode.EXTRACT_SCRIPT, null)
        Toast.makeText(this, "Preparing reader view\u2026", Toast.LENGTH_SHORT).show()
    }

    private fun showReaderOverlay(article: OfflineArticle) {
        // v1.4: keep the old overlay until the new one crossfades in (removed at the end).
        val oldReaderOverlay = readerOverlay
        readerOverlay = null
        val saved = ReaderMode.isSaved(prefs, article.url)
        val overlay = FrameLayout(this).apply { setBackgroundColor(readerBackground()) }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(14))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "Reader mode"
            textSize = 12f
            setTextColor(muted)
            letterSpacing = 0.06f
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(TextView(this).apply {
            text = "A-"
            textSize = 15f
            setTextColor(readerForeground())
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(6), dp(12), dp(6))
            isClickable = true
            setOnClickListener {
                readerTextSize = (readerTextSize - 2).coerceIn(12, 30)
                prefs.edit().putInt(ReaderMode.KEY_SIZE, readerTextSize).apply()
                showReaderOverlay(article)
            }
        })
        header.addView(TextView(this).apply {
            text = "A+"
            textSize = 15f
            setTextColor(readerForeground())
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(6), dp(12), dp(6))
            isClickable = true
            setOnClickListener {
                readerTextSize = (readerTextSize + 2).coerceIn(12, 30)
                prefs.edit().putInt(ReaderMode.KEY_SIZE, readerTextSize).apply()
                showReaderOverlay(article)
            }
        })
        header.addView(TextView(this).apply {
            text = when (readerTheme) {
                ReaderMode.THEME_SEPIA -> "Sepia"
                ReaderMode.THEME_DARK -> "Dark"
                else -> "Light"
            }
            textSize = 12f
            setTextColor(accent)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(6), dp(12), dp(6))
            isClickable = true
            setOnClickListener {
                readerTheme = when (readerTheme) {
                    ReaderMode.THEME_LIGHT -> ReaderMode.THEME_SEPIA
                    ReaderMode.THEME_SEPIA -> ReaderMode.THEME_DARK
                    else -> ReaderMode.THEME_LIGHT
                }
                prefs.edit().putInt(ReaderMode.KEY_THEME, readerTheme).apply()
                showReaderOverlay(article)
            }
        })
        header.addView(glyphButton("\u2715") {
            readerOverlay?.let { if (it.parent != null) root.removeView(it) }
            readerOverlay = null
        }, LinearLayout.LayoutParams(dp(40), dp(40)))
        column.addView(header, LinearLayout.LayoutParams(-1, -2))

        val scroll = ScrollView(this).apply { setBackgroundColor(readerBackground()) }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, dp(30))
        }
        body.addView(TextView(this).apply {
            text = article.title
            textSize = (readerTextSize + 7).toFloat()
            setTextColor(readerForeground())
            typeface = Typeface.create("serif", Typeface.BOLD)
            setLineSpacing(dp(4).toFloat(), 1f)
        }, LinearLayout.LayoutParams(-1, -2))
        body.addView(TextView(this).apply {
            text = listOf(article.site, "${article.minutes} min read")
                .filter { it.isNotBlank() }
                .joinToString(" \u00b7 ")
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(8), 0, dp(16))
        }, LinearLayout.LayoutParams(-1, -2))
        article.text.split(Regex("\n{2,}"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .forEach { paragraph ->
                body.addView(TextView(this).apply {
                    text = paragraph
                    textSize = readerTextSize.toFloat()
                    setTextColor(readerForeground())
                    // v1.4: reader font + line spacing from the user's choice.
                    // The title keeps its serif-bold style; only paragraphs change.
                    DynamicColor.applyToReaderText(this, prefs)
                    setPadding(0, 0, 0, dp(14))
                }, LinearLayout.LayoutParams(-1, -2))
            }
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(10))
        }
        footer.addView(TextView(this).apply {
            text = if (saved) "Remove offline copy" else "Save for offline reading"
            textSize = 13f
            setTextColor(accent)
            typeface = Typeface.DEFAULT_BOLD
            isClickable = true
            setOnClickListener {
                if (ReaderMode.isSaved(prefs, article.url)) {
                    ReaderMode.remove(prefs, article.url)
                    Toast.makeText(this@BrowserActivity, "Offline copy removed", Toast.LENGTH_SHORT).show()
                } else {
                    ReaderMode.save(prefs, article)
                    Toast.makeText(this@BrowserActivity, "Saved for offline reading", Toast.LENGTH_SHORT).show()
                }
                showReaderOverlay(article)
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (article.url.startsWith("http")) {
            footer.addView(TextView(this).apply {
                text = "Open original"
                textSize = 13f
                setTextColor(accent)
                setPadding(dp(12), dp(4), dp(4), dp(4))
                isClickable = true
                setOnClickListener {
                    readerOverlay?.let { if (it.parent != null) root.removeView(it) }
                    readerOverlay = null
                    navigate(article.url)
                }
            })
        }
        body.addView(footer, LinearLayout.LayoutParams(-1, -2))
        scroll.addView(body)
        column.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        overlay.addView(column, FrameLayout.LayoutParams(-1, -1))
        readerOverlay = overlay
        if (MotionKit.animationsEnabled(this, prefs)) {
            MotionKit.crossfadeReader(oldReaderOverlay, overlay, root)
        } else {
            oldReaderOverlay?.let { if (it.parent != null) root.removeView(it) }
            root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        }
    }

    private fun readerBackground(): Int = when (readerTheme) {
        ReaderMode.THEME_SEPIA -> Color.rgb(250, 240, 219)
        ReaderMode.THEME_DARK -> Color.rgb(24, 25, 27)
        else -> if (darkMode) Color.rgb(18, 19, 22) else Color.WHITE
    }

    private fun readerForeground(): Int = when (readerTheme) {
        ReaderMode.THEME_SEPIA -> Color.rgb(58, 47, 32)
        ReaderMode.THEME_DARK -> Color.rgb(226, 228, 232)
        else -> if (darkMode) Color.rgb(224, 226, 230) else Color.rgb(28, 30, 34)
    }

    private fun showOfflineArticlesPanel() {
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
            text = "Offline reading"
            textSize = 20f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(glyphButton("\u2715") { hideOverlay(overlay) }, LinearLayout.LayoutParams(dp(40), dp(40)))
        panel.addView(header, LinearLayout.LayoutParams(-1, -2))
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val entries = ReaderMode.load(prefs)
        if (entries.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "Open an article, choose Reader mode, and save it to read without a connection."
                textSize = 14f
                setTextColor(muted)
                setPadding(dp(4), dp(12), dp(4), 0)
            })
        }
        entries.forEach { article ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = rounded(surface, dp(14))
                isClickable = true
                setOnClickListener {
                    hideOverlay(overlay)
                    showReaderOverlay(article)
                }
                setOnLongClickListener {
                    AlertDialog.Builder(this@BrowserActivity)
                        .setTitle("Remove offline copy?")
                        .setPositiveButton("Remove") { _, _ ->
                            ReaderMode.remove(prefs, article.url)
                            hideOverlay(overlay)
                            showOfflineArticlesPanel()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                    true
                }
            }
            row.addView(TextView(this).apply {
                text = article.title
                textSize = 15f
                setTextColor(fg)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            })
            row.addView(TextView(this).apply {
                text = listOf(article.site, "${article.minutes} min read")
                    .filter { it.isNotBlank() }
                    .joinToString(" \u00b7 ")
                textSize = 12f
                setTextColor(muted)
                setPadding(0, dp(3), 0, 0)
            })
            list.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
        val scroll = ScrollView(this).apply { setBackgroundColor(bg) }
        scroll.addView(list)
        panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        overlay.addView(panel, FrameLayout.LayoutParams(-1, -1))
        showOverlay(overlay)
    }

    private fun offerTranslation(web: WebView?) {
        if (web == null) {
            Toast.makeText(this, "Open a page first", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = PageTranslation.languages.map { it.label }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Translate page")
            .setMessage(
                "The visible text of this page is sent to Google Translate, an external service, " +
                    "to translate it. No other data leaves the device."
            )
            .setItems(labels) { _, which ->
                val language = PageTranslation.languages[which]
                pendingTranslateTarget = language.code
                web.evaluateJavascript(PageTranslation.COLLECT_SCRIPT, null)
                Toast.makeText(
                    this,
                    "Translating to ${language.label}\u2026",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun translateCollected(texts: List<String>) {
        val target = pendingTranslateTarget
        thread(name = "uniq-translate") {
            val translated = try {
                PageTranslation.translate(texts, target)
            } catch (_: Throwable) {
                texts
            }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                val web = tabs.getOrNull(activeTab)?.webView
                if (web == null) {
                    Toast.makeText(this, "Could not translate this page", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                web.evaluateJavascript(PageTranslation.replaceScript(translated), null)
                Toast.makeText(
                    this,
                    "Translated to ${PageTranslation.label(target)} by Google Translate",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun maybeOfferTranslation(tab: BrowserTab, web: WebView?, url: String) {
        if (web == null || url.isBlank()) return
        if (!prefs.getBoolean(KEY_TRANSLATE_PROMPTS, true)) return
        val key = url.substringBefore('#')
        if (translationOfferedFor.contains(key)) return
        web.evaluateJavascript(
            "(function(){try{return (document.documentElement.lang || '').toString().slice(0, 8);}catch(e){return '';}})()"
        ) { value ->
            if (tabs.getOrNull(activeTab) !== tab) return@evaluateJavascript
            val language = value?.trim()?.trim('"')?.lowercase(Locale.ROOT)
                ?.substringBefore('-')?.substringBefore('_').orEmpty()
            val device = Locale.getDefault().language.lowercase(Locale.ROOT)
            if (language.isBlank() || language.length > 3 || language == device) return@evaluateJavascript
            translationOfferedFor.add(key)
            showTranslateOffer(tab, language)
        }
    }

    private fun showTranslateOffer(tab: BrowserTab, language: String) {
        translateOfferBar?.let { if (it.parent != null) root.removeView(it) }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(6), dp(10))
            background = rounded(surface, dp(16))
            elevation = dp(6).toFloat()
        }
        bar.addView(TextView(this).apply {
            text = "Translate this page from ${PageTranslation.label(language)}?"
            textSize = 13f
            setTextColor(fg)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        bar.addView(TextView(this).apply {
            text = "Translate"
            textSize = 13f
            setTextColor(accent)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(6), dp(8), dp(6))
            isClickable = true
            setOnClickListener {
                translateOfferBar?.let { if (it.parent != null) root.removeView(it) }
                translateOfferBar = null
                offerTranslation(tabs.getOrNull(activeTab)?.webView)
            }
        })
        bar.addView(TextView(this).apply {
            text = "No"
            textSize = 13f
            setTextColor(muted)
            setPadding(dp(6), dp(6), dp(10), dp(6))
            isClickable = true
            setOnClickListener {
                translateOfferBar?.let { if (it.parent != null) root.removeView(it) }
                translateOfferBar = null
            }
        })
        translateOfferBar = bar
        root.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
            leftMargin = dp(12)
            rightMargin = dp(12)
            bottomMargin = dp(16)
        })
        bar.postDelayed({
            if (translateOfferBar === bar) {
                if (bar.parent != null) root.removeView(bar)
                translateOfferBar = null
            }
        }, 12000)
    }

    // ------------------------------------------------------------ downloads

    private fun pauseOrResumeDownload(entry: DownloadInfo) {
        if (entry.kind == "public") {
            if (entry.status == DownloadManager.STATUS_PAUSED ||
                entry.status == DownloadManager.STATUS_FAILED
            ) {
                DownloadCenter.resume(this, entry.id)
            } else {
                DownloadCenter.pause(this, entry.id)
            }
            Toast.makeText(this, "Download updated", Toast.LENGTH_SHORT).show()
            return
        }
        if (entry.id < 0L) {
            Toast.makeText(
                this,
                "Folder downloads cannot be paused; download it again from the site",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        Toast.makeText(
            this,
            "Downloads started by an older version of Uniq cannot be paused",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun shareDownload(entry: DownloadInfo) {
        val intent: Intent? = if (entry.kind == "public") {
            DownloadCenter.shareIntent(this, entry.id)
        } else {
            val uri = entry.localUri
            if (uri != null) {
                Intent(Intent.ACTION_SEND).apply {
                    type = resolveDownloadMime(entry)
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            } else null
        }
        if (intent == null) {
            Toast.makeText(this, "This file is not ready to share", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startActivity(Intent.createChooser(intent, "Share download"))
        } catch (_: Throwable) {
            Toast.makeText(this, "No app can share this file", Toast.LENGTH_SHORT).show()
        }
    }

    // ------------------------------------------------- new tab, address bar, lock

    private fun showNewTabPanel() {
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
            text = "New tab page"
            textSize = 20f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(glyphButton("\u2715") { hideOverlay(overlay) }, LinearLayout.LayoutParams(dp(40), dp(40)))
        panel.addView(header, LinearLayout.LayoutParams(-1, -2))

        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(switchRow(
            "Shortcuts",
            "Show your pinned sites on the new tab page",
            prefs.getBoolean(KEY_NTP_SHORTCUTS, true)
        ) { checked ->
            prefs.edit().putBoolean(KEY_NTP_SHORTCUTS, checked).apply()
            sync?.markSettingsChanged()
            rebuildHome()
        })
        body.addView(switchRow(
            "Recent sites",
            "Show pages you visited recently",
            prefs.getBoolean(KEY_NTP_RECENT, true)
        ) { checked ->
            prefs.edit().putBoolean(KEY_NTP_RECENT, checked).apply()
            rebuildHome()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        body.addView(switchRow(
            "News and stories",
            "Show the discover feed under your shortcuts",
            prefs.getBoolean(KEY_NTP_NEWS, true)
        ) { checked ->
            prefs.edit().putBoolean(KEY_NTP_NEWS, checked).apply()
            sync?.markSettingsChanged()
            rebuildHome()
        })
        body.addView(switchRow(
            "Trending searches",
            "Fill an empty address bar with trending searches",
            prefs.getBoolean(KEY_NTP_TRENDING, true)
        ) { checked ->
            prefs.edit().putBoolean(KEY_NTP_TRENDING, checked).apply()
            sync?.markSettingsChanged()
        })
        body.addView(switchRow(
            "Downloads card",
            "Show the downloads card on the new tab page",
            prefs.getBoolean(KEY_NTP_DOWNLOADS, true)
        ) { checked ->
            prefs.edit().putBoolean(KEY_NTP_DOWNLOADS, checked).apply()
            rebuildHome()
        })
        val scroll = ScrollView(this).apply { setBackgroundColor(bg) }
        scroll.addView(body)
        panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        overlay.addView(panel, FrameLayout.LayoutParams(-1, -1))
        showOverlay(overlay)
    }

    private fun showAddressBarPanel() {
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
            text = "Address bar"
            textSize = 20f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(glyphButton("\u2715") { hideOverlay(overlay) }, LinearLayout.LayoutParams(dp(40), dp(40)))
        panel.addView(header, LinearLayout.LayoutParams(-1, -2))
        panel.addView(TextView(this).apply {
            text = "Suggestions combine your bookmarks, history and open tabs with the search engine's own completions."
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(2), 0, dp(8))
        })
        panel.addView(switchRow(
            "Search engine suggestions",
            "Send what you type to ${searchEngine.name} for completions",
            prefs.getBoolean(KEY_REMOTE_SUGGESTIONS, true)
        ) { checked ->
            prefs.edit().putBoolean(KEY_REMOTE_SUGGESTIONS, checked).apply()
            sync?.markSettingsChanged()
        })
        panel.addView(switchRow(
            "Suggest pages from this device",
            "Match bookmarks, history and open tabs",
            prefs.getBoolean(KEY_LOCAL_SUGGESTIONS, true)
        ) { checked ->
            prefs.edit().putBoolean(KEY_LOCAL_SUGGESTIONS, checked).apply()
            sync?.markSettingsChanged()
        })
        panel.addView(switchRow(
            "Offer to translate pages",
            "Ask before translating a page written in another language",
            prefs.getBoolean(KEY_TRANSLATE_PROMPTS, true)
        ) { checked ->
            prefs.edit().putBoolean(KEY_TRANSLATE_PROMPTS, checked).apply()
        })
        panel.addView(settingsRow("Clear recent searches", "${loadRecentSearches().size} remembered") {
            prefs.edit().remove(KEY_RECENT_SEARCHES).apply()
            Toast.makeText(this, "Recent searches cleared", Toast.LENGTH_SHORT).show()
            hideOverlay(overlay)
            showAddressBarPanel()
        })
        overlay.addView(panel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        showOverlay(overlay)
    }

    private fun showAppLockPanel() {
        appLockEnabled = prefs.getBoolean(AppLock.KEY_APP_LOCK, false)
        lockPasswords = prefs.getBoolean(AppLock.KEY_LOCK_PASSWORDS, false)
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
            text = "App lock"
            textSize = 20f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(glyphButton("\u2715") { hideOverlay(overlay) }, LinearLayout.LayoutParams(dp(40), dp(40)))
        panel.addView(header, LinearLayout.LayoutParams(-1, -2))
        panel.addView(TextView(this).apply {
            text = if (AppLock.isDeviceSecure(this@BrowserActivity)) {
                "Uniq asks for your fingerprint, face, PIN, pattern or password. It never stores a copy of it."
            } else {
                "Add a screen lock in Android settings to protect Uniq with a fingerprint or PIN."
            }
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(2), 0, dp(8))
        })
        panel.addView(switchRow(
            "Lock Uniq",
            "Ask for the device lock every time Uniq opens",
            appLockEnabled,
            AppLock.isDeviceSecure(this)
        ) { checked ->
            appLockEnabled = checked
            prefs.edit().putBoolean(AppLock.KEY_APP_LOCK, checked).apply()
            if (checked) appLocked = false
            Toast.makeText(this, if (checked) "App lock on" else "App lock off", Toast.LENGTH_SHORT).show()
        })
        panel.addView(switchRow(
            "Lock saved passwords",
            "Require the device lock before the password list opens",
            lockPasswords,
            AppLock.isDeviceSecure(this)
        ) { checked ->
            lockPasswords = checked
            prefs.edit().putBoolean(AppLock.KEY_LOCK_PASSWORDS, checked).apply()
        })
        panel.addView(sectionLabel("PROFILES"))
        val lockedIds = AppLock.lockedProfiles(this).toMutableSet()
        val profiles = ProfileStore.profiles(this)
        if (profiles.isEmpty()) {
            panel.addView(TextView(this).apply {
                text = "No profiles on this device yet."
                textSize = 13f
                setTextColor(muted)
                setPadding(dp(4), dp(8), dp(4), 0)
            })
        }
        profiles.forEach { profile ->
            panel.addView(switchRow(
                profile.displayName,
                if (profile.id == ProfileStore.activeId(this)) "Active profile"
                else "Require the device lock to open",
                lockedIds.contains(profile.id),
                AppLock.isDeviceSecure(this)
            ) { checked ->
                if (checked) lockedIds.add(profile.id) else lockedIds.remove(profile.id)
                AppLock.setLockedProfiles(this, lockedIds)
            })
        }
        val scroll = ScrollView(this).apply { setBackgroundColor(bg) }
        scroll.addView(panel)
        overlay.addView(scroll, FrameLayout.LayoutParams(-1, -1))
        showOverlay(overlay)
    }

    private fun showLockScreen() {
        if (lockOverlay != null || !AppLock.isDeviceSecure(this)) return
        val cover = FrameLayout(this).apply {
            setBackgroundColor(bg)
            isClickable = true
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(28), dp(28), dp(28))
        }
        column.addView(TextView(this).apply {
            text = "Uniq is locked"
            textSize = 20f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        column.addView(TextView(this).apply {
            text = "Unlock with your fingerprint, face, PIN, pattern or password."
            textSize = 13f
            setTextColor(muted)
            setPadding(0, dp(8), 0, dp(20))
        })
        column.addView(actionButton("Unlock") { requestUnlockNow(null) }, LinearLayout.LayoutParams(-2, -2))
        cover.addView(column, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        lockOverlay = cover
        root.addView(cover, FrameLayout.LayoutParams(-1, -1))
    }

    private fun hideLockScreen() {
        lockOverlay?.let { cover -> if (cover.parent != null) root.removeView(cover) }
        lockOverlay = null
    }

    private fun maybeShowLockScreen() {
        if (standaloneMode) return
        appLockEnabled = prefs.getBoolean(AppLock.KEY_APP_LOCK, false)
        lockPasswords = prefs.getBoolean(AppLock.KEY_LOCK_PASSWORDS, false)
        val profileLocked = AppLock.lockedProfiles(this).contains(ProfileStore.activeId(this))
        if ((appLockEnabled || profileLocked) && AppLock.isDeviceSecure(this)) {
            appLocked = true
            showLockScreen()
        }
    }

    private fun requestUnlockNow(action: (() -> Unit)?) {
        pendingUnlockAction = action
        authenticating = true
        if (!AppLock.requestUnlock(this, REQ_UNLOCK)) {
            authenticating = false
            pendingUnlockAction = null
        }
    }

    private fun buildVisitedTile(shortcut: Shortcut): View {
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isClickable = true
            isFocusable = true
            contentDescription = shortcut.label
            attachPressFeedback(this)
            setOnClickListener {
                Haptics.toggle(this@BrowserActivity, prefs)
                navigate(shortcut.url)
            }
            setOnLongClickListener {
                Haptics.longPress(this, prefs)
                showShortcutOptions(shortcut)
                true
            }
        }
        val frame = FrameLayout(this).apply {
            background = roundedStroke(ntpTint(), dp(18), divider, dp(1))
            clipToOutline = true
        }
        val icon = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(13), dp(13), dp(13), dp(13))
        }
        val cached = faviconCache.get(shortcut.url)
        if (cached != null) icon.setImageBitmap(cached) else loadShortcutIcon(shortcut, icon)
        frame.addView(icon, FrameLayout.LayoutParams(-1, -1))
        tile.addView(frame, LinearLayout.LayoutParams(dp(58), dp(58)))
        tile.addView(TextView(this).apply {
            text = shortcut.label
            textSize = 12f
            setTextColor(fg)
            gravity = Gravity.CENTER
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(2), dp(8), dp(2), 0)
        }, LinearLayout.LayoutParams(-1, -2))
        return tile
    }

    private fun buildVisitedAddTile(): View {
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isClickable = true
            isFocusable = true
            contentDescription = "Add a shortcut"
            attachPressFeedback(this)
            setOnClickListener {
                Haptics.toggle(this@BrowserActivity, prefs)
                showShortcutEditor(null)
            }
        }
        val frame = FrameLayout(this).apply { background = roundedStroke(ntpTint(), dp(18), divider, dp(1)) }
        frame.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_add)
            setColorFilter(muted)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }, FrameLayout.LayoutParams(-1, -1))
        tile.addView(frame, LinearLayout.LayoutParams(dp(58), dp(58)))
        tile.addView(TextView(this).apply {
            text = "Add"
            textSize = 12f
            setTextColor(muted)
            gravity = Gravity.CENTER
            setSingleLine(true)
            setPadding(dp(2), dp(8), dp(2), 0)
        }, LinearLayout.LayoutParams(-1, -2))
        return tile
    }

    private fun ntpTint(): Int = if (darkMode) Color.rgb(60, 64, 67) else Color.rgb(240, 243, 248)

    private fun buildDiscoverFeed(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(2), dp(18), dp(2))
            background = rounded(ntpCard, dp(26))
            visibility = View.GONE
        }
        val holder = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        card.addView(holder, LinearLayout.LayoutParams(-1, -2))

        fun show(stories: List<FeedStory>) {
            if (stories.isEmpty()) return
            holder.removeAllViews()
            stories.take(8).forEach { story ->
                holder.addView(buildStoryRow(story), LinearLayout.LayoutParams(-1, -2))
            }
            card.visibility = View.VISIBLE
        }

        val cached = HomeFeed.cachedStories()
        if (cached.isNotEmpty()) show(cached)
        HomeFeed.load { stories ->
            runOnUiThread {
                if (card.isAttachedToWindow) show(stories)
            }
        }
        return card
    }

    private fun buildStoryRow(story: FeedStory): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(16), 0, 0)
            isClickable = true
            setOnClickListener { navigate(story.url) }
        }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        top.addView(TextView(this).apply {
            text = story.title
            textSize = 18f
            setTextColor(fg)
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(dp(2).toFloat(), 1f)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        val image = story.image
        if (!image.isNullOrBlank()) {
            val thumb = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = rounded(ntpTint(), dp(14))
                clipToOutline = true
            }
            top.addView(thumb, LinearLayout.LayoutParams(dp(104), dp(78)).apply {
                leftMargin = dp(14)
            })
            HomeFeed.loadImage(image) { bitmap ->
                if (bitmap == null) return@loadImage
                runOnUiThread {
                    if (thumb.isAttachedToWindow) thumb.setImageBitmap(bitmap)
                }
            }
        }
        row.addView(top, LinearLayout.LayoutParams(-1, -2))

        val meta = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, 0)
        }
        meta.addView(TextView(this).apply {
            text = story.source.take(1).uppercase(Locale.ROOT)
            textSize = 12f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            background = circle(sourceColor(story.source))
        }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { rightMargin = dp(8) })
        meta.addView(TextView(this).apply {
            text = listOf(story.source, story.age)
                .filter { it.isNotBlank() }
                .joinToString(" \u00b7 ")
            textSize = 12f
            setTextColor(muted)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, -2, 1f))
        meta.addView(tappableIcon(R.drawable.ic_share, dp(20), muted) {
            shareStory(story)
        }, LinearLayout.LayoutParams(dp(38), dp(38)))
        meta.addView(tappableIcon(R.drawable.ic_more_vert, dp(20), muted) {
            showStoryMenu(story)
        }, LinearLayout.LayoutParams(dp(38), dp(38)))
        row.addView(meta, LinearLayout.LayoutParams(-1, -2))
        row.addView(View(this).apply { setBackgroundColor(divider) },
            LinearLayout.LayoutParams(-1, 1).apply { topMargin = dp(16) })
        return row
    }

    private fun sourceColor(name: String): Int {
        val palette = intArrayOf(
            Color.rgb(26, 115, 232), Color.rgb(217, 48, 37), Color.rgb(24, 128, 56),
            Color.rgb(227, 116, 0), Color.rgb(147, 52, 230), Color.rgb(0, 123, 131)
        )
        return palette[(name.hashCode() and 0x7FFFFFFF) % palette.size]
    }

    private fun shareStory(story: FeedStory) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "${story.title}\n${story.url}")
        }
        try {
            startActivity(Intent.createChooser(intent, "Share story"))
        } catch (_: Throwable) {
            copyToClipboard("Story link", story.url)
        }
    }

    private fun showStoryMenu(story: FeedStory) {
        AlertDialog.Builder(this)
            .setItems(arrayOf("Open in new tab", "Copy link", "Share")) { _, which ->
                when (which) {
                    0 -> openInNewTab(story.url)
                    1 -> copyToClipboard("Link", story.url)
                    else -> shareStory(story)
                }
            }
            .show()
    }

    private fun tappableIcon(icon: Int, size: Int, tint: Int, action: () -> Unit): FrameLayout {
        val frame = FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            setOnClickListener { action() }
        }
        frame.addView(ImageView(this).apply {
            setImageResource(icon)
            setColorFilter(tint)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }, FrameLayout.LayoutParams(size, size, Gravity.CENTER))
        return frame
    }

    private fun openHomeSearch() {
        // The omnibox is ready to type into on the same frame as the tap; no entrance
        // animation to sit through first.
        applyHomeChrome(false)
        if (::address.isInitialized) {
            address.animate().cancel()
            address.alpha = 1f
            address.translationY = 0f
            address.scaleX = 1f
        }
        address.requestFocus()
        showKeyboard()
    }

    private fun applyHomeChrome(home: Boolean) {
        if (!::address.isInitialized) return
        if (home && address.hasFocus()) {
            address.clearFocus()
            hideKeyboard()
        }
        address.visibility = if (home) View.GONE else View.VISIBLE
        // The new-tab (+) button belongs to open pages and the account avatar belongs to
        // the home page. Neither follows the reader onto the other screen.
        newTabButton?.visibility = if (home) View.GONE else View.VISIBLE
        setAvatarVisible(home)
        homeSpacer?.visibility = if (home) View.VISIBLE else View.GONE
        // The new-tab canvas runs edge to edge, status bar and toolbar included.
        val chrome = if (home) ntpBg else bg
        topBar.background = toolbarBackground(home)
        window.statusBarColor = chrome
        if (::root.isInitialized) root.setBackgroundColor(chrome)
        if (::contentArea.isInitialized) contentArea.setBackgroundColor(chrome)
        updateBottomNav()
        topBar.post {
            if (!::topBar.isInitialized) return@post
            topBarHeight = topBar.height
            // Settle the chrome only while no slide is running, otherwise this pending
            // layout would fight the scroll animation.
            if (!toolbarAnimating) settleChrome()
        }
    }

    private fun createWebView(tab: BrowserTab): WebView {
        return WebView(this).apply {
            if (darkMode) setBackgroundColor(Color.rgb(24, 25, 27)) else setBackgroundColor(Color.WHITE)
            applyDarkMode(settings)
            settings.javaScriptEnabled = true
            applyDesktopSiteMode(this)
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.javaScriptCanOpenWindowsAutomatically = false
            // A popup or target=_blank link becomes a real Uniq tab instead of replacing
            // the page the reader is on.
            settings.setSupportMultipleWindows(true)
            settings.mediaPlaybackRequiresUserGesture = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            if (tab.incognito) settings.cacheMode = WebSettings.LOAD_NO_CACHE
            if (Build.VERSION.SDK_INT >= 26) settings.safeBrowsingEnabled = true
            settings.setGeolocationEnabled(true)
            enableBackForwardCache(this)
            addJavascriptInterface(PlaybackBridge(), "UniqPlayback")
            addJavascriptInterface(ChromeBridge(), "UniqChrome")
            addJavascriptInterface(PasswordBridge(), "UniqPasswords")
            addJavascriptInterface(DownloadBridge(), "UniqDownload")
            addJavascriptInterface(ReaderBridge(), "UniqReader")
            addJavascriptInterface(TranslateBridge(), "UniqTranslate")
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
            SitePrivacy.applyToWebView(this@BrowserActivity, this, Uri.parse(tab.url).host, browserUserAgent)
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
                    AdblockStats.recordBlocked(applicationContext, requestUrl)
                    return WebResourceResponse(
                        "text/plain", "UTF-8",                         403, "Blocked",
                        mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(ByteArray(0))
                    )
                }

                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest): Boolean {
                    val target = request.url.toString()
                    if (request.isForMainFrame) {
                        // A Play Store page belongs in the Play Store app, the way Chrome
                        // hands it over, not inside the browser.
                        val store = storeIntent(target)
                        if (store != null && openExternally(store)) {
                            view?.stopLoading()
                            return true
                        }
                    }
                    if (target.startsWith("http://") || target.startsWith("https://")) {
                        if (request.isForMainFrame) {
                            rememberScroll(tab, view?.scrollY ?: 0)
                            tab.previousUrl = tab.url
                            val upgraded = HttpsOnly.upgradeUrl(this@BrowserActivity, target)
                            if (upgraded != target) {
                                view?.loadUrl(upgraded)
                                return true
                            }
                            tab.url = target
                        }
                        return false
                    }
                    if (openExternally(Intent(Intent.ACTION_VIEW, request.url))) return true
                    // No Play Store app installed: keep the reader on the web listing.
                    if (target.startsWith("market://")) {
                        val id = request.url.getQueryParameter("id")
                        if (!id.isNullOrBlank()) {
                            view?.loadUrl("https://play.google.com/store/apps/details?id=$id")
                        }
                    }
                    return true
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                        tab.url = url
                        tab.title = Uri.parse(url).host ?: url
                        if (tabs.getOrNull(activeTab) === tab) {
                            syncAddress(url)
                            // A new document is a fresh page, so the bar comes back even
                            // when the previous page had it scrolled away or a full-window
                            // screen (account, fullscreen video) had cleared it.
                            pageImmersive = false
                            // The new document starts at scroll offset 0; that reset is not
                            // an upward scroll gesture and must not be read as one.
                            ignoreTopReset = true
                            revealChrome()
                            this@BrowserActivity.progress.visibility = View.VISIBLE
                            this@BrowserActivity.progress.progress = 8
                            installPageRules(tab, url)
                            view?.let { SitePrivacy.applyToWebView(this@BrowserActivity, it, Uri.parse(url).host, browserUserAgent) }
                        }
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (tabs.getOrNull(activeTab) === tab) {
                        this@BrowserActivity.progress.visibility = View.GONE
                        hideRefreshIndicator()
                        updateBottomNav()
                    }
                    // Coming back to a page that had to be loaded again: put the reader where
                    // they left it instead of at the top of the site.
                    val savedScroll = url?.let { tab.scrollByUrl.remove(it) }
                    if (view != null && savedScroll != null && savedScroll > 0) {
                        view.post { view.scrollTo(0, savedScroll) }
                    }
                    if (url != null) injectPageRules(view, url)
                    if (url != null && !tab.incognito) recordHistory(url, tab.title)
                    if (url != null && tabs.getOrNull(activeTab) === tab) maybeOfferTranslation(tab, view, url)
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: android.webkit.WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    val mainFrame = request?.isForMainFrame == true
                    if (mainFrame && tabs.getOrNull(activeTab) === tab && pullRefreshing) {
                        hideRefreshIndicator()
                    }
                    if (!mainFrame || error == null) return
                    // A cancelled load reports an unknown error and keeps its page.
                    if (error.errorCode == WebViewClient.ERROR_UNKNOWN) return
                    if (tabs.getOrNull(activeTab) !== tab) return
                    showLoadError(
                        tab,
                        request?.url?.toString() ?: tab.url,
                        error.description?.toString().orEmpty()
                    )
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    val callback = filePathCallback ?: return false
                    pendingFileChooser?.onReceiveValue(null)
                    pendingFileChooser = callback
                    val intent = try {
                        fileChooserParams?.createIntent()
                    } catch (_: Throwable) {
                        null
                    }
                    if (intent == null) {
                        pendingFileChooser = null
                        callback.onReceiveValue(null)
                        return false
                    }
                    return try {
                        startActivityForResult(intent, REQ_FILE_CHOOSER)
                        true
                    } catch (_: Throwable) {
                        pendingFileChooser = null
                        callback.onReceiveValue(null)
                        false
                    }
                }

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

                override fun onReceivedIcon(view: WebView?, icon: Bitmap?) {
                    if (icon != null) tab.icon = icon
                }

                // Popups and target=_blank links open as their own tab. A hidden WebView
                // receives the window request, hands over its first URL, and is discarded.
                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean {
                    val message = resultMsg ?: return false
                    val transport = message.obj as? WebView.WebViewTransport ?: return false
                    val probe = WebView(this@BrowserActivity)
                    probe.settings.javaScriptEnabled = false
                    var handled = false
                    val deliver: (String) -> Unit = { target ->
                        if (!handled) {
                            handled = true
                            probe.stopLoading()
                            probe.post { probe.destroy() }
                            openInNewTab(target)
                        }
                    }
                    probe.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            inner: WebView?,
                            request: WebResourceRequest
                        ): Boolean {
                            deliver(request.url.toString())
                            return true
                        }

                        override fun onPageStarted(inner: WebView?, url: String?, favicon: Bitmap?) {
                            if (!url.isNullOrBlank() && url != "about:blank") deliver(url)
                        }
                    }
                    transport.webView = probe
                    message.sendToTarget()
                    // A popup that never navigates must not keep its probe WebView alive.
                    Handler(Looper.getMainLooper()).postDelayed({
                        if (!handled) {
                            handled = true
                            probe.stopLoading()
                            probe.destroy()
                        }
                    }, POPUP_PROBE_TIMEOUT_MS)
                    return true
                }

                override fun onPermissionRequest(request: PermissionRequest?) {
                    if (request == null) return
                    handleSitePermissionRequest(tab, request)
                }

                override fun onGeolocationPermissionsShowPrompt(
                    origin: String?,
                    callback: GeolocationPermissions.Callback?
                ) {
                    if (origin == null || callback == null) {
                        callback?.invoke(origin, false, false)
                        return
                    }
                    handleGeolocationRequest(origin, callback)
                }

                override fun onShowCustomView(view: View, callback: WebChromeClient.CustomViewCallback?) {
                    enterFullscreen(view, callback)
                }

                override fun onHideCustomView() {
                    cleanupFullscreen()
                }
            }
            setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
                if (url.startsWith("blob:") || url.startsWith("data:")) {
                    // WebView cannot hand blob/data URLs to DownloadManager; fetch them in
                    // page JS and send the bytes to native instead.
                    fetchBlobForDownload(url, mimeType)
                } else {
                    startDownload(url, userAgent, contentDisposition, mimeType)
                }
            }
        }.also { tab.webView = it }
    }

    // WebView only keeps pages alive for Back when the app asks for it; without this, going
    // back to the page a link came from loads that whole site again. Reflection is used because
    // the API is still marked experimental in androidx.webkit: an older WebView simply skips it.
    private fun enableBackForwardCache(web: WebView) {
        try {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.BACK_FORWARD_CACHE)) return
            WebSettingsCompat::class.java.getMethod(
                "setBackForwardCacheEnabled",
                WebSettings::class.java,
                Boolean::class.javaPrimitiveType!!
            ).invoke(null, web.settings, true)
        } catch (_: Throwable) {
        }
    }

    // Remembers where each page was scrolled to. A page that could not stay in the
    // back-forward cache is loaded again, and this returns the user to the same spot.
    private fun rememberScroll(tab: BrowserTab, scrollY: Int) {
        if (tab.url.isBlank()) return
        if (scrollY > 0) tab.scrollByUrl[tab.url] = scrollY else tab.scrollByUrl.remove(tab.url)
    }

    // FORCE_DARK is deprecated and current WebViews ignore it, so pages stayed bright in
    // dark mode. Algorithmic darkening is the supported replacement; the flag remains as
    // the fallback for engines that predate it.
    private fun applyDarkMode(settings: WebSettings) {
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, darkMode)
                return
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK)) {
                WebSettingsCompat.setForceDark(
                    settings,
                    if (darkMode) WebSettingsCompat.FORCE_DARK_ON else WebSettingsCompat.FORCE_DARK_OFF
                )
            }
        } catch (_: Throwable) {
        }
    }

    private fun applyDesktopSiteMode(web: WebView) {
        val settings = web.settings
        settings.setSupportZoom(true)
        settings.displayZoomControls = false
        if (desktopSite) {
            settings.userAgentString = desktopUserAgent
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.builtInZoomControls = true
        } else {
            settings.userAgentString = browserUserAgent
            settings.useWideViewPort = false
            settings.loadWithOverviewMode = false
            settings.builtInZoomControls = false
        }
    }

    private fun setDesktopSite(enabled: Boolean) {
        desktopSite = enabled
        prefs.edit().putBoolean(KEY_DESKTOP, enabled).apply()
        tabs.forEach { tab -> tab.webView?.let { applyDesktopSiteMode(it) } }
        tabs.getOrNull(activeTab)?.takeIf { it.url.isNotBlank() }?.webView?.reload()
        Toast.makeText(
            this,
            if (enabled) "Desktop site on" else "Desktop site off",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun saveBlobDownload(base64: String, mime: String?, name: String?) {
        if (Build.VERSION.SDK_INT < 29 && downloadTreeUri() == null &&
            checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            // Ask for the permission and keep the data until the answer arrives.
            pendingBlobDownload = arrayOf(base64, mime, name)
            requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_DOWNLOAD)
            return
        }
        try {
            val bytes = Base64.decode(base64.substringAfter(",", base64), Base64.DEFAULT)
            val resolvedMime = mime?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
            val safeName = (name?.trim().orEmpty().ifBlank { "download" })
                .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            val mimeExt = MimeTypeMap.getSingleton().getExtensionFromMimeType(resolvedMime.substringBefore(';').trim())
            val fileName = when {
                safeName.contains('.') -> safeName
                !mimeExt.isNullOrBlank() -> "$safeName.$mimeExt"
                else -> "$safeName.bin"
            }
            val selectedFolder = downloadTreeUri()
            if (selectedFolder != null) {
                val id = -System.nanoTime().coerceAtLeast(1L)
                updateCustomDownload(DownloadInfo(id, fileName, DownloadManager.STATUS_RUNNING, 0, resolvedMime, null))
                Toast.makeText(this, "Download started", Toast.LENGTH_SHORT).show()
                customDownloadQueue.execute {
                    try {
                        val parent = DocumentsContract.buildDocumentUriUsingTree(
                            selectedFolder,
                            DocumentsContract.getTreeDocumentId(selectedFolder)
                        )
                        val createdUri = DocumentsContract.createDocument(contentResolver, parent, resolvedMime, fileName)
                            ?: error("Could not create a file")
                        contentResolver.openOutputStream(createdUri, "w")?.use { it.write(bytes) }
                            ?: error("Could not write")
                        updateCustomDownload(DownloadInfo(id, fileName, DownloadManager.STATUS_SUCCESSFUL, 100, resolvedMime, createdUri))
                    } catch (_: Throwable) {
                        updateCustomDownload(DownloadInfo(id, fileName, DownloadManager.STATUS_FAILED, 0, resolvedMime, null))
                        runOnUiThread { Toast.makeText(this@BrowserActivity, "Could not save download", Toast.LENGTH_LONG).show() }
                    }
                }
                return
            }
            // Android 9 and older have no MediaStore.Downloads collection, so write the
            // file to the public Downloads folder directly (the permission is granted).
            if (Build.VERSION.SDK_INT < 29) {
                val dir = android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_DOWNLOADS
                )
                if (!dir.exists()) dir.mkdirs()
                val base = fileName.substringBeforeLast('.', fileName)
                val ext = fileName.substringAfterLast('.', "")
                val suffix = if (ext.isEmpty()) "" else ".$ext"
                var target = java.io.File(dir, fileName)
                var copy = 1
                while (target.exists()) {
                    target = java.io.File(dir, "$base ($copy)$suffix")
                    copy++
                }
                target.outputStream().use { it.write(bytes) }
                Toast.makeText(this, "Download saved", Toast.LENGTH_SHORT).show()
                return
            }
            // Default public Downloads folder via MediaStore.
            val values = android.content.ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, resolvedMime)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = contentResolver.insert(collection, values) ?: error("Could not create")
            contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            Toast.makeText(this, "Download saved", Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
            Toast.makeText(this, "Could not save download", Toast.LENGTH_SHORT).show()
        }
    }

    private fun fetchBlobForDownload(url: String, mimeType: String?) {
        val tab = tabs.getOrNull(activeTab) ?: return
        val web = tab.webView ?: return
        // A blob URL carries no file name, so use the page title instead of "download".
        val fallbackName = tab.title.trim().ifBlank { "download" }
        val script = """
            (function(){
              try {
                var u = ${org.json.JSONObject.quote(url)};
                fetch(u).then(function(r){ return r.blob(); }).then(function(b){
                  var reader = new FileReader();
                  reader.onloadend = function(){
                    var base64 = (reader.result || '').toString().split(',')[1] || '';
                    if (window.UniqChrome && window.UniqChrome.downloadBlob) {
                      window.UniqChrome.downloadBlob(base64, b.type || ${org.json.JSONObject.quote(mimeType ?: "")}, ${org.json.JSONObject.quote(fallbackName)});
                    }
                  };
                  reader.readAsDataURL(b);
                }).catch(function(e){});
              } catch(e) {}
            })();
        """.trimIndent()
        web.evaluateJavascript(script, null)
    }

    private fun fixDownloadExtension(name: String, url: String, contentDisposition: String?, mimeType: String?): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext.isNotEmpty() && ext != "bin") return name
        val urlExt = url.substringBefore('?').substringAfterLast('.', "").lowercase()
        if (urlExt.length in 1..8 && urlExt.all { it.isLetterOrDigit() }) {
            val base = name.substringBeforeLast('.', name)
            return "$base.$urlExt"
        }
        val cd = contentDisposition.orEmpty()
        val cdMatch = Regex("filename\\*?=(?:UTF-8'')?\"?([^\";]+)", RegexOption.IGNORE_CASE).find(cd)
        val cdName = cdMatch?.groupValues?.get(1)?.trim()?.trim('"')
        val cdExt = cdName?.substringAfterLast('.', "")?.lowercase().orEmpty()
        if (cdExt.length in 1..8 && cdExt.all { it.isLetterOrDigit() }) {
            val base = name.substringBeforeLast('.', name)
            return "$base.$cdExt"
        }
        val mimeExt = mimeType?.substringBefore(';')?.trim()
            ?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
        if (!mimeExt.isNullOrBlank()) {
            val base = name.substringBeforeLast('.', name)
            return "$base.$mimeExt"
        }
        if (url.contains("aurora", true) || name.contains("aurora", true)) {
            val base = name.substringBeforeLast('.', name)
            return "$base.apk"
        }
        return name
    }

    private fun startDownload(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        preferredName: String? = null
    ) {
        if (url.startsWith("blob:") || url.startsWith("data:")) {
            fetchBlobForDownload(url, mimeType)
            return
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            Toast.makeText(this, "This link can't be downloaded", Toast.LENGTH_SHORT).show()
            return
        }
        if (url.substringBefore('?').endsWith(".user.js", ignoreCase = true)) {
            confirmUserScriptInstall(url)
            return
        }
        if (downloadTreeUri() == null && Build.VERSION.SDK_INT < 29 &&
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
        if (!DownloadScheduler.shouldStartNow(this)) {
            Toast.makeText(this, "Wi-Fi-only downloads are on — connect to Wi-Fi to download", Toast.LENGTH_LONG).show()
            return
        }
        val selectedFolder = downloadTreeUri()
        if (selectedFolder != null) {
            enqueueInSelectedFolder(selectedFolder, url, userAgent, contentDisposition, mimeType, preferredName)
            return
        }
        try {
            val guessed = fixDownloadExtension(URLUtil.guessFileName(url, contentDisposition, mimeType), url, contentDisposition, mimeType)
            val preferred = preferredName?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            val name = fixDownloadExtension(
                when {
                    preferred == null -> guessed
                    preferred.contains('.') -> preferred
                    else -> preferred + "." + guessed.substringAfterLast('.', "bin")
                },
                url, contentDisposition, mimeType
            )
            // Saved through MediaStore into the public Downloads folder: the file belongs to
            // the device, not to Uniq, so uninstalling the app no longer removes it.
            DownloadCenter.enqueue(
                this,
                url,
                name,
                mimeType?.takeIf { it.isNotBlank() },
                userAgent,
                CookieManager.getInstance().getCookie(url)
            )
            Toast.makeText(this, "Download queued", Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
            Toast.makeText(this, "Could not start the download", Toast.LENGTH_SHORT).show()
        }
    }

    private fun downloadTreeUri(): Uri? = prefs.getString(KEY_DOWNLOAD_FOLDER_URI, null)
        ?.takeIf { it.isNotBlank() }
        ?.let { Uri.parse(it) }

    private fun showDownloadLocationOptions() {
        AlertDialog.Builder(this)
            .setTitle("Download location")
            .setItems(arrayOf("Default Downloads folder", "Choose a folder or SD card")) { _, which ->
                if (which == 0) {
                    val oldFolder = downloadTreeUri()
                    prefs.edit().remove(KEY_DOWNLOAD_FOLDER_URI).apply()
                    if (oldFolder != null) {
                        try {
                            contentResolver.releasePersistableUriPermission(
                                oldFolder,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                            )
                        } catch (_: Throwable) {
                        }
                    }
                    downloadLocationView?.text = downloadLocationLabel()
                    Toast.makeText(this, "Downloads will use the default folder", Toast.LENGTH_SHORT).show()
                } else {
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                        addFlags(
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                                Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
                        )
                    }
                    try {
                        startActivityForResult(intent, REQ_DOWNLOAD_FOLDER)
                    } catch (_: Throwable) {
                        Toast.makeText(this, "Folder selection is unavailable on this device", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun enqueueInSelectedFolder(
        treeUri: Uri,
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        preferredName: String?
    ) {
        val id = -System.nanoTime().coerceAtLeast(1L)
        updateCustomDownload(DownloadInfo(id, preferredName ?: "Downloading file", DownloadManager.STATUS_RUNNING, 0, mimeType, null))
        Toast.makeText(this, "Download started in selected folder", Toast.LENGTH_SHORT).show()
        customDownloadQueue.execute {
            var connection: HttpURLConnection? = null
            var documentUri: Uri? = null
            var displayName = preferredName ?: "Download"
            try {
                val activeConnection = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 30000
                    instanceFollowRedirects = true
                    requestMethod = "GET"
                    userAgent?.takeIf { it.isNotBlank() }?.let { setRequestProperty("User-Agent", it) }
                    CookieManager.getInstance().getCookie(url)?.let { setRequestProperty("Cookie", it) }
                }
                connection = activeConnection
                val response = activeConnection.responseCode
                if (response !in 200..299) error("Server returned HTTP $response")
                val resolvedMime = mimeType?.takeIf { it.isNotBlank() }
                    ?: activeConnection.contentType?.substringBefore(';')?.takeIf { it.isNotBlank() }
                    ?: "application/octet-stream"
                val guessed = fixDownloadExtension(
                    URLUtil.guessFileName(
                        url,
                        contentDisposition ?: activeConnection.getHeaderField("Content-Disposition"),
                        resolvedMime
                    ),
                    url,
                    contentDisposition ?: activeConnection.getHeaderField("Content-Disposition"),
                    resolvedMime
                )
                val preferred = preferredName?.trim()?.takeIf { it.isNotEmpty() }
                    ?.replace(Regex("[\\\\/:*?\"<>|]"), "_")
                val name = fixDownloadExtension(
                    when {
                        preferred == null -> guessed
                        preferred.contains('.') -> preferred
                        else -> "$preferred.${guessed.substringAfterLast('.', "bin")}"
                    },
                    url,
                    contentDisposition ?: activeConnection.getHeaderField("Content-Disposition"),
                    resolvedMime
                )
                displayName = name
                val parent = DocumentsContract.buildDocumentUriUsingTree(
                    treeUri,
                    DocumentsContract.getTreeDocumentId(treeUri)
                )
                val createdUri = DocumentsContract.createDocument(contentResolver, parent, resolvedMime, name)
                    ?: error("Could not create a file in the selected folder")
                documentUri = createdUri
                updateCustomDownload(DownloadInfo(id, name, DownloadManager.STATUS_RUNNING, 0, resolvedMime, createdUri))

                val total = activeConnection.contentLengthLong
                var lastProgress = -1
                contentResolver.openOutputStream(createdUri, "w")?.use { output ->
                    activeConnection.inputStream.use { input ->
                        val buffer = ByteArray(64 * 1024)
                        var copied = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            copied += count
                            if (total > 0L) {
                                val progress = ((copied * 100L) / total).toInt().coerceIn(0, 100)
                                if (progress >= lastProgress + 5) {
                                    lastProgress = progress
                                    updateCustomDownload(DownloadInfo(id, name, DownloadManager.STATUS_RUNNING, progress, resolvedMime, createdUri))
                                }
                            }
                        }
                        output.flush()
                    }
                } ?: error("Could not write to the selected folder")
                updateCustomDownload(DownloadInfo(id, name, DownloadManager.STATUS_SUCCESSFUL, 100, resolvedMime, createdUri))
            } catch (_: Throwable) {
                documentUri?.let { try { DocumentsContract.deleteDocument(contentResolver, it) } catch (_: Throwable) {} }
                updateCustomDownload(DownloadInfo(id, displayName, DownloadManager.STATUS_FAILED, 0, mimeType, null))
                runOnUiThread {
                    Toast.makeText(this, "Could not save in the selected folder", Toast.LENGTH_LONG).show()
                }
            } finally {
                connection?.disconnect()
            }
        }
    }

    private fun loadCustomDownloads(): List<DownloadInfo> = synchronized(customDownloadsLock) {
        val result = mutableListOf<DownloadInfo>()
        try {
            val array = JSONArray(prefs.getString(KEY_CUSTOM_DOWNLOADS, "[]"))
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                result.add(
                    DownloadInfo(
                        id = item.optLong("id"),
                        title = item.optString("title", "File"),
                        status = item.optInt("status", DownloadManager.STATUS_FAILED),
                        progress = item.optInt("progress", 0),
                        mimeType = item.optString("mime").takeIf { it.isNotBlank() },
                        localUri = item.optString("uri").takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
                    )
                )
            }
        } catch (_: Throwable) {
        }
        result
    }

    private fun updateCustomDownload(entry: DownloadInfo) = synchronized(customDownloadsLock) {
        val entries = loadCustomDownloads().filterNot { it.id == entry.id }.toMutableList()
        entries.add(0, entry)
        val array = JSONArray()
        entries.take(50).forEach { item ->
            array.put(JSONObject().apply {
                put("id", item.id)
                put("title", item.title)
                put("status", item.status)
                put("progress", item.progress)
                put("mime", item.mimeType ?: "")
                put("uri", item.localUri?.toString() ?: "")
            })
        }
        prefs.edit().putString(KEY_CUSTOM_DOWNLOADS, array.toString()).apply()
    }

    private fun forgetCustomDownload(id: Long) = synchronized(customDownloadsLock) {
        val array = JSONArray()
        loadCustomDownloads().filterNot { it.id == id }.forEach { item ->
            array.put(JSONObject().apply {
                put("id", item.id)
                put("title", item.title)
                put("status", item.status)
                put("progress", item.progress)
                put("mime", item.mimeType ?: "")
                put("uri", item.localUri?.toString() ?: "")
            })
        }
        prefs.edit().putString(KEY_CUSTOM_DOWNLOADS, array.toString()).apply()
    }

    @Deprecated("Deprecated in Android; retained for the platform document-tree picker result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_UNLOCK) {
            authenticating = false
            if (resultCode == RESULT_OK) {
                appLocked = false
                hideLockScreen()
                val action = pendingUnlockAction
                pendingUnlockAction = null
                action?.invoke()
            } else if (appLocked) {
                showLockScreen()
            }
            return
        }
        if (requestCode == REQ_FILE_CHOOSER) {
            val callback = pendingFileChooser
            pendingFileChooser = null
            val results = if (resultCode == RESULT_OK) {
                try {
                    WebChromeClient.FileChooserParams.parseResult(resultCode, data)
                } catch (_: Throwable) {
                    null
                }
            } else {
                null
            }
            callback?.onReceiveValue(results)
            return
        }
        if (requestCode == TabLock.REQ_TAB_UNLOCK) {
            val url = pendingLockedTabUrl
            pendingLockedTabUrl = null
            if (resultCode == RESULT_OK && url != null) {
                tabUnlockedForSession.add(url)
                val index = tabs.indexOfFirst { it.url == url }
                if (index >= 0) {
                    activeTab = index
                    tabs[index].lastActive = System.currentTimeMillis()
                    activeOverlay?.let { hideOverlay(it) }
                    renderActiveTab()
                }
            }
            return
        }
        if (requestCode != REQ_DOWNLOAD_FOLDER || resultCode != RESULT_OK) return
        val selected = data?.data ?: return
        val accessFlags = data.flags and
            (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        try {
            contentResolver.takePersistableUriPermission(selected, accessFlags)
        } catch (_: Throwable) {
            Toast.makeText(this, "Could not keep access to that folder", Toast.LENGTH_LONG).show()
            return
        }
        val previous = downloadTreeUri()
        prefs.edit().putString(KEY_DOWNLOAD_FOLDER_URI, selected.toString()).apply()
        if (previous != null && previous != selected) {
            try {
                contentResolver.releasePersistableUriPermission(
                    previous,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: Throwable) {
            }
        }
        downloadLocationView?.text = downloadLocationLabel()
        Toast.makeText(this, "Download folder updated", Toast.LENGTH_SHORT).show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_VOICE) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startVoiceSearch()
            return
        }
        if (requestCode == REQ_SITE_PERMISSION) {
            val action = pendingSitePermission
            pendingSitePermission = null
            action?.invoke()
            return
        }
        if (requestCode != REQ_DOWNLOAD) return
        val blob = pendingBlobDownload
        pendingBlobDownload = null
        val data = pendingDownload
        pendingDownload = null
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            if (blob != null) {
                saveBlobDownload(blob[0].orEmpty(), blob[1], blob[2])
            }
            if (data != null) {
                enqueueDownload(data[0].orEmpty(), data[1], data[2], data[3], data.getOrNull(4))
            }
        } else {
            Toast.makeText(this, "Storage permission is needed to save downloads", Toast.LENGTH_SHORT).show()
        }
    }

    private fun handlePullToRefresh(view: WebView, event: MotionEvent) {
        val indicator = refreshIndicator ?: return
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pullTracking = !pullRefreshing && view.scrollY <= 0 && !view.canScrollVertically(-1)
                pullStartX = event.x
                pullStartY = event.y
                pullDistance = 0f
                pullRevealOnly = toolbarHidden
            }
            MotionEvent.ACTION_MOVE -> {
                if (!pullTracking) return
                val now = android.os.SystemClock.uptimeMillis()
                if (view.scrollY > 0 || view.canScrollVertically(-1) || now - lastInnerScrollAt < 250L) {
                    pullTracking = false
                    pullDistance = 0f
                    hideRefreshIndicator()
                    return
                }
                val dy = event.y - pullStartY
                val dx = kotlin.math.abs(event.x - pullStartX)
                if (dy < -dp(8) || (pullDistance == 0f && dx > dp(20) && dx > dy * 1.2f)) {
                    pullTracking = false
                    pullDistance = 0f
                    hideRefreshIndicator()
                    return
                }
                pullDistance = dy.coerceAtLeast(0f)
                if (pullRevealOnly && pullDistance > dp(24)) {
                    pageImmersive = false
                    showToolbar()
                    return
                }
                if (!pullRevealOnly && pullDistance > dp(24)) {
                    // The indicator starts under the bar's visible bottom edge.
                    val base = topBarHeight.toFloat() + topControlsOffset
                    MotionKit.elasticPull(indicator, pullDistance - dp(18), base, dp(70).toFloat())
                }
            }
            MotionEvent.ACTION_UP -> {
                val wasTracking = pullTracking
                val shouldReload = wasTracking && pullDistance > dp(110) && !pullRevealOnly
                pullTracking = false
                pullDistance = 0f
                if (shouldReload) {
                    pullRefreshing = true
                    view.reload()
                    Toast.makeText(this, "Reloading", Toast.LENGTH_SHORT).show()
                } else if (wasTracking) {
                    hideRefreshIndicator()
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                val wasTracking = pullTracking
                pullTracking = false
                pullDistance = 0f
                if (wasTracking && !pullRefreshing) hideRefreshIndicator()
            }
        }
    }

    private fun hideRefreshIndicator() {
        val indicator = refreshIndicator ?: return
        pullRefreshing = false
        if (MotionKit.animationsEnabled(this, prefs)) {
            MotionKit.springBackIndicator(indicator, hide = true)
        } else {
            indicator.visibility = View.GONE
            indicator.translationY = 0f
            indicator.alpha = 1f
        }
    }

    private fun installPageRules(tab: BrowserTab, url: String) {
        val web = tab.webView ?: return
        tab.startScript?.remove()
        tab.startScript = null
        tab.documentStartReady = false
        val script = buildPageScript(url)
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

    private fun buildPageScript(url: String): String {
        val adblock = if (blockerReady && blockerEnabled) buildInjectionScript(url) else ""
        return PLAYBACK_SCRIPT + "\n" + CHROME_SCRIPT + "\n" + CONTEXT_SCRIPT + "\n" +
            userscriptBundle(url) + "\n" + passwordScript(url) + "\n" + adblock
    }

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
            var pageScroller = function(target){
              var root = document.scrollingElement || document.documentElement;
              return target === root || target === document.body ||
                target === document.documentElement;
            };
            var report = function(event){
              try {
                var target = event && event.target;
                if (!target || target === document || target === window) return;
                // The page's own scroll reaches the app through the WebView already; only
                // inner scrollers (carousels, chat panes, card lists) are reported here.
                if (pageScroller(target)) return;
                if (typeof target.scrollTop !== 'number') return;
                var previous = prev.get(target);
                if (previous === undefined) { prev.set(target, target.scrollTop); return; }
                var delta = target.scrollTop - previous;
                prev.set(target, target.scrollTop);
                if (delta !== 0) bridge.onScrollDelta(delta);
              } catch(e) {}
            };
            window.addEventListener('scroll', report, true);
            document.addEventListener('scroll', report, true);
            // Intercept blob:/data: downloads and links with a download attribute, since
            // WebView cannot hand those URLs to DownloadManager.
            document.addEventListener('click', function(e){
              try {
                var a = e.target && e.target.closest ? e.target.closest('a') : null;
                if (!a) return;
                var href = a.getAttribute('href') || a.href || '';
                var isBlob = href.indexOf('blob:') === 0 || href.indexOf('data:') === 0;
                var hasDownload = a.hasAttribute('download');
                if (!isBlob) {
                  if (!hasDownload) return;
                  // A plain http(s) link is left to the app's download listener: a
                  // cross-origin fetch here would fail without CORS headers and the
                  // tap would do nothing at all.
                  var sameOrigin = false;
                  try { sameOrigin = new URL(href, location.href).origin === location.origin; }
                  catch (err) { sameOrigin = false; }
                  if (!sameOrigin) return;
                }
                e.preventDefault();
                e.stopPropagation();
                fetch(href).then(function(r){ return r.blob(); }).then(function(b){
                  var reader = new FileReader();
                  reader.onloadend = function(){
                    var base64 = (reader.result || '').toString().split(',')[1] || '';
                    var name = a.getAttribute('download') || '';
                    if (!name) {
                      try {
                        name = decodeURIComponent((new URL(a.href)).pathname.split('/').pop() || '');
                      } catch (err) { name = ''; }
                    }
                    if (!name) name = 'download';
                    if (window.UniqChrome && window.UniqChrome.downloadBlob) {
                      window.UniqChrome.downloadBlob(base64, b.type || '', name);
                    }
                  };
                  reader.readAsDataURL(b);
                }).catch(function(){});
              } catch(err) {}
            }, true);
            setInterval(check, 700);
            check();
          } catch(e) {}
        })();
    """.trimIndent()

    // Long-press on a page reports the link and/or image under the finger, so the app can
    // offer the Chrome-style "open in new tab / copy / download" menu.
    private val CONTEXT_SCRIPT = """
        (function(){
          try {
            if (window.__uniqContextMenu) return;
            window.__uniqContextMenu = true;
            var timer = null;
            var startX = 0, startY = 0, pointX = 0, pointY = 0, moved = false;
            var clearTimer = function(){ if (timer) { clearTimeout(timer); timer = null; } };
            var report = function(){
              try {
                var element = document.elementFromPoint(pointX, pointY);
                if (!element || !element.closest) return;
                var link = element.closest('a[href]');
                var image = element.closest('img');
                var linkUrl = link ? link.href : '';
                var linkText = link ? (link.textContent || '').trim().slice(0, 140) : '';
                var imageUrl = image ? (image.currentSrc || image.src || '') : '';
                if (!linkUrl && !imageUrl) return;
                var bridge = window.UniqChrome;
                if (bridge && bridge.contextMenu) bridge.contextMenu(linkUrl, linkText, imageUrl);
              } catch(e) {}
            };
            document.addEventListener('touchstart', function(event){
              if (!event.touches || event.touches.length !== 1) { clearTimer(); return; }
              var touch = event.touches[0];
              startX = touch.clientX; startY = touch.clientY;
              pointX = startX; pointY = startY; moved = false;
              clearTimer();
              timer = setTimeout(function(){ timer = null; if (!moved) report(); }, 520);
            }, { passive: true, capture: true });
            document.addEventListener('touchmove', function(event){
              if (!event.touches || !event.touches.length) return;
              pointX = event.touches[0].clientX; pointY = event.touches[0].clientY;
              if (Math.abs(pointX - startX) > 12 || Math.abs(pointY - startY) > 12) moved = true;
            }, { passive: true, capture: true });
            ['touchend','touchcancel','scroll'].forEach(function(name){
              document.addEventListener(name, function(){
                if (name === 'scroll') moved = true;
                clearTimer();
              }, { passive: true, capture: true });
            });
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

    private fun injectPageRules(view: WebView?, url: String) {
        if (view == null) return
        view.evaluateJavascript(buildPageScript(url), null)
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

    private data class SuggestItem(
        val label: String,
        val detail: String?,
        val url: String?,
        val action: String = ""
    )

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
            showTrendingSearches()
            return
        }
        hideTrendingSearches()
        val token = ++suggestToken
        val task = Runnable { fetchSuggestions(query, token) }
        suggestRunnable = task
        suggestHandler.postDelayed(task, 120)
    }

    private fun recentSuggestions(): List<SuggestItem> {
        val recent = loadRecentSearches().take(5).map { SuggestItem(it, null, null) }
        if (recent.isEmpty()) return recent
        return recent + SuggestItem(
            "Clear recent searches",
            "Remove these suggestions",
            null,
            "clear"
        )
    }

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
            val asUrl = if (UrlTools.looksLikeUrl(query)) UrlTools.normalizeUrl(query) else null
            // Bookmarks, history and open tabs are searched together; the search engine's
            // completions are only fetched when the reader leaves that switch on.
            val local = mutableListOf<SuggestItem>()
            if (prefs.getBoolean(KEY_LOCAL_SUGGESTIONS, true)) {
                local.addAll(historySuggestions(query, 3))
                local.addAll(bookmarkSuggestions(query, 2))
                local.addAll(openTabSuggestions(query, 2))
            }
            val remote = if (prefs.getBoolean(KEY_REMOTE_SUGGESTIONS, true)) {
                try {
                    querySuggestions(query)
                } catch (_: Throwable) {
                    emptyList()
                }
            } else {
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
                renderSuggestions(items.take(8), query)
            }
        }
    }

    private fun bookmarkSuggestions(query: String, limit: Int): List<SuggestItem> {
        val needle = query.lowercase(Locale.ROOT)
        return liveSavedPages(KEY_BOOKMARKS).asSequence()
            .filter {
                it.url.lowercase(Locale.ROOT).contains(needle) ||
                    it.title.lowercase(Locale.ROOT).contains(needle)
            }
            .take(limit)
            .map {
                SuggestItem(
                    it.title.ifBlank { displayUrl(it.url) },
                    "Bookmark \u00b7 ${displayUrl(it.url)}",
                    it.url
                )
            }
            .toList()
    }

    private fun openTabSuggestions(query: String, limit: Int): List<SuggestItem> {
        val needle = query.lowercase(Locale.ROOT)
        return tabs.asSequence()
            .filter { !it.incognito && it.url.isNotBlank() }
            .filter {
                it.url.lowercase(Locale.ROOT).contains(needle) ||
                    it.title.lowercase(Locale.ROOT).contains(needle)
            }
            .take(limit)
            .map {
                SuggestItem(
                    it.title.ifBlank { displayUrl(it.url) },
                    "Open tab \u00b7 ${displayUrl(it.url)}",
                    it.url
                )
            }
            .toList()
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
            setRequestProperty("User-Agent", browserUserAgent)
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
            suggestList?.visibility = View.GONE
            updateSuggestPanelVisibility()
            return
        }
        val list = ensureSuggestList()
        list.visibility = View.VISIBLE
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
            val target = item.url
            row.setOnClickListener {
                when {
                    item.action == "clear" -> {
                        prefs.edit().remove(KEY_RECENT_SEARCHES).apply()
                        updateSuggestions(address.text.toString())
                    }
                    target != null -> {
                        address.clearFocus()
                        navigate(target)
                    }
                    else -> pickSuggestion(item.label)
                }
            }
            row.visibility = View.VISIBLE
        }
        for (index in items.size until suggestRows.size) {
            suggestRows[index].visibility = View.GONE
        }
        updateSuggestPanelVisibility()
    }

    // The panel stays up while either the suggestion list or the trending list has rows.
    private fun updateSuggestPanelVisibility() {
        if (!::suggestPanel.isInitialized) return
        val anyVisible = suggestList?.visibility == View.VISIBLE ||
            trendList?.visibility == View.VISIBLE
        if (!anyVisible) {
            suggestPanel.visibility = View.GONE
            return
        }
        if (suggestPanel.visibility != View.VISIBLE) {
            suggestPanel.visibility = View.VISIBLE
            suggestPanel.alpha = 1f
        }
    }

    private fun ensureSuggestList(): LinearLayout {
        suggestList?.let { return it }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        suggestPanel.addView(list, LinearLayout.LayoutParams(-1, -2))
        suggestList = list
        return list
    }

    // Chrome fills the empty omnibox with what people are searching right now.
    private fun showTrendingSearches() {
        if (!::suggestPanel.isInitialized) return
        if (!prefs.getBoolean(KEY_NTP_TRENDING, true)) {
            hideTrendingSearches()
            return
        }
        val list = ensureTrendList()
        val header = trendHeader ?: return
        fun fill(items: List<String>) {
            if (items.isEmpty() || !searchMode || !address.hasFocus()) {
                hideTrendingSearches()
                return
            }
            while (trendRows.size < items.size) {
                val row = buildSuggestionRow()
                trendRows.add(row)
                list.addView(row, LinearLayout.LayoutParams(-1, -2))
            }
            items.forEachIndexed { index, title ->
                val row = trendRows[index]
                (row.getChildAt(0) as TextView).text = title
                (row.getChildAt(1) as TextView).visibility = View.GONE
                row.setOnClickListener { pickSuggestion(title) }
                row.visibility = View.VISIBLE
            }
            for (index in items.size until trendRows.size) {
                trendRows[index].visibility = View.GONE
            }
            header.visibility = View.VISIBLE
            list.visibility = View.VISIBLE
            updateSuggestPanelVisibility()
        }
        val cached = HomeFeed.cachedTrends()
        if (cached.isNotEmpty()) fill(cached)
        HomeFeed.loadTrends { items -> runOnUiThread { fill(items) } }
    }

    private fun hideTrendingSearches() {
        trendHeader?.visibility = View.GONE
        trendList?.visibility = View.GONE
    }

    private fun ensureTrendList(): LinearLayout {
        trendList?.let { return it }
        val header = TextView(this).apply {
            text = "Trending searches"
            textSize = 12f
            setTextColor(muted)
            setPadding(dp(18), dp(14), dp(18), dp(6))
            visibility = View.GONE
        }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        suggestPanel.addView(header, LinearLayout.LayoutParams(-1, -2))
        suggestPanel.addView(list, LinearLayout.LayoutParams(-1, -2))
        trendHeader = header
        trendList = list
        return list
    }

    private fun buildSuggestionRow(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(9), dp(18), dp(9))
            isClickable = true
            isFocusable = false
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
        hideTrendingSearches()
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
        // The one-hand dock steps aside while the keyboard and suggestions are up.
        if (::bottomBar.isInitialized) bottomBar.visibility = View.GONE
        // v1.4: grow the address bar slightly as search mode opens. The
        // collapse on exit is intentionally skipped: exitSearchMode resets
        // the address alpha/scale itself, and a second animation would fight it.
        if (MotionKit.animationsEnabled(this, prefs)) {
            MotionKit.expandAddressBar(address)
        }
        val url = tabs.getOrNull(activeTab)?.url.orEmpty()
        syncingAddress = true
        if (url.isNotBlank()) address.setText(url)
        syncingAddress = false
        address.selectAll()
        setToolbarControlsVisible(false)
        // The search surface is only the omnibox and its suggestions: no new-tab button
        // and no account avatar.
        newTabButton?.visibility = View.GONE
        hideAvatarNow()
        val scrim = ensureSearchScrim()
        // Opaque and the same colour as the toolbar, so neither the page nor the home
        // screen shows through the search and the bar joins the surface seamlessly.
        scrim.setBackgroundColor(bg)
        scrim.alpha = 1f
        scrim.visibility = View.VISIBLE
        renderSuggestions(recentSuggestions(), "")
        if (url.isBlank()) showTrendingSearches() else hideTrendingSearches()
        showKeyboard()
    }

    private fun exitSearchMode() {
        hideSuggestions()
        // Closing the search bar closes the keyboard with it.
        hideKeyboard()
        if (!searchMode) return
        searchMode = false
        if (::address.isInitialized) {
            address.animate().cancel()
            address.alpha = 1f
            address.translationY = 0f
            address.scaleX = 1f
        }
        setToolbarControlsVisible(true)
        if (::bottomBar.isInitialized && !standaloneMode && prefs.getBoolean(KEY_BOTTOM_BAR, true)) {
            bottomBar.visibility = View.VISIBLE
        }
        searchScrim?.let { scrim ->
            scrim.animate().cancel()
            scrim.alpha = 0f
            if (!searchMode) scrim.visibility = View.GONE
        }
        val tab = tabs.getOrNull(activeTab) ?: return
        applyTabChrome(tab)
        syncAddress(tab.url)
        applyHomeChrome(tab.url.isBlank())
    }

    // The account avatar belongs to the home page only. Hiding it fully (width and alpha,
    // not just GONE) keeps a running toolbar animation or a search-bar round trip from
    // leaving it behind once the reader is on a page.
    private fun setAvatarVisible(visible: Boolean) {
        val avatar = avatarButton ?: return
        val params = avatar.layoutParams as? LinearLayout.LayoutParams
        if (visible) {
            params?.let {
                it.width = dp(40)
                avatar.layoutParams = it
            }
            avatar.alpha = 1f
            avatar.visibility = View.VISIBLE
            avatar.isClickable = true
        } else {
            toolbarControlsAnimator?.cancel()
            hideAvatarNow()
        }
    }

    // Collapses the avatar without touching the running animator, so it is safe to call
    // from that animator's own end listener.
    private fun hideAvatarNow() {
        val avatar = avatarButton ?: return
        (avatar.layoutParams as? LinearLayout.LayoutParams)?.let {
            it.width = 0
            avatar.layoutParams = it
        }
        avatar.alpha = 0f
        avatar.visibility = View.GONE
        avatar.isClickable = false
    }

    // One animator drives every control so the bar expands/collapses in a single pass.
    // No layout transitions here: they re-animate the whole row on each visibility change.
    private fun setToolbarControlsVisible(visible: Boolean) {
        if (!::toolbarRow.isInitialized) return
        // Only reveal the controls that belong to the current screen, so the animation
        // never brings back a button the page hides.
        val onHome = tabs.getOrNull(activeTab)?.url?.isBlank() == true
        val controls = listOfNotNull(
            homeButton,
            newTabButton?.takeIf { !onHome },
            tabsButton,
            moreButton,
            avatarButton?.takeIf { onHome }
        )
        if (controls.isEmpty()) return
        val bases = controls.map { view ->
            val width = when (view) {
                homeButton -> dp(42)
                newTabButton -> dp(44)
                tabsButton -> dp(36)
                moreButton -> dp(40)
                avatarButton -> dp(40)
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
                    // The avatar follows the current screen, never the animation.
                    if (!onHome) hideAvatarNow()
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
        val externalUri = externalAddressUri(raw)
        if (externalUri != null) {
            hideKeyboard()
            address.clearFocus()
            if (!openExternally(Intent(Intent.ACTION_VIEW, externalUri))) {
                Toast.makeText(this, "No app can open this link", Toast.LENGTH_SHORT).show()
            }
            return
        }
        val target = resolveAddress(raw)
        // Only typed queries are remembered for the empty-state list, never page URLs.
        if (!UrlTools.looksLikeUrl(raw)) recordSearch(raw)
        hideKeyboard()
        address.clearFocus()
        navigate(target)
    }

    private fun externalAddressUri(raw: String): Uri? {
        val scheme = raw.substringBefore(':', "")
        if (!Regex("^[A-Za-z][A-Za-z0-9+.-]*$").matches(scheme) || scheme.contains('.')) return null
        val normalizedScheme = scheme.lowercase(Locale.ROOT)
        if (normalizedScheme in setOf("http", "https", "javascript", "data", "file", "content", "about", "blob")) {
            return null
        }
        return try {
            Uri.parse(raw).takeIf { it.scheme.equals(normalizedScheme, ignoreCase = true) }
        } catch (_: Throwable) {
            null
        }
    }

    // Address parsing lives in UrlTools so it can be unit tested without Android.
    private fun resolveAddress(raw: String): String =
        if (UrlTools.looksLikeUrl(raw)) UrlTools.normalizeUrl(raw)
        else searchEngine.query + Uri.encode(raw)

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
        accountPageView = null
        if (!blockerReady) {
            pendingUrl = url
            return
        }
        val tab = tabs.getOrNull(activeTab) ?: run { addTab(); tabs[activeTab] }
        applyTabChrome(tab)
        val web = tab.webView ?: createWebView(tab)
        // v1.4: HTTPS-only mode upgrades http:// navigations (local and
        // private hosts are exempt — see privacy.HttpsOnly).
        val finalUrl = HttpsOnly.upgradeUrl(this, url)
        tab.previousUrl = tab.url
        tab.url = finalUrl
        tab.title = Uri.parse(finalUrl).host ?: finalUrl
        tab.lastActive = System.currentTimeMillis()
        pageArea.removeAllViews()
        detach(web)
        pageArea.addView(web, FrameLayout.LayoutParams(-1, -1))
        applyHomeChrome(false)
        syncAddress(finalUrl)
        address.clearFocus()
        installPageRules(tab, finalUrl)
        revealChrome()
        progress.visibility = View.VISIBLE
        progress.progress = 0
        web.loadUrl(finalUrl)
        updateTabsButton()
        trimBackgroundWebViews()
    }

    private fun showHome() {
        hideSuggestions()
        val tab = tabs.getOrNull(activeTab) ?: return
        tab.startScript?.remove()
        tab.startScript = null
        tab.documentStartReady = false
        tab.webView?.stopLoading()
        tab.url = ""
        renderActiveTab()
    }

    // Chrome-style find in page: a strip under the toolbar that searches the text of the
    // current page as it is typed, with the match count and next/previous.
    private fun showFindBar() {
        val web = tabs.getOrNull(activeTab)?.webView ?: return
        if (findBar != null) {
            findField?.requestFocus()
            return
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(surface)
            setPadding(dp(10), dp(4), dp(4), dp(4))
        }
        val status = TextView(this).apply {
            textSize = 11f
            setTextColor(muted)
            setPadding(dp(8), 0, dp(8), 0)
            visibility = View.GONE
        }
        val field = EditText(this).apply {
            hint = "Find in page"
            setHintTextColor(muted)
            setTextColor(fg)
            textSize = 14f
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(dp(14), 0, dp(14), 0)
            background = rounded(omnibox, dp(20))
        }
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(text: Editable?) {
                val query = text?.toString().orEmpty()
                if (query.isEmpty()) {
                    web.clearMatches()
                    status.visibility = View.GONE
                } else {
                    web.findAllAsync(query)
                }
            }
        })
        field.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_GO || event?.keyCode == KeyEvent.KEYCODE_ENTER) {
                web.findNext(true)
                true
            } else false
        }
        web.setFindListener { ordinal, matches, done ->
            if (findBar === bar && done) {
                status.visibility = View.VISIBLE
                status.text = if (matches > 0) "$ordinal / $matches" else "No matches"
            }
        }
        bar.addView(field, LinearLayout.LayoutParams(0, dp(36), 1f))
        bar.addView(status, LinearLayout.LayoutParams(-2, -2))
        bar.addView(glyphButton("\u2039") { web.findNext(false) }.apply { textSize = 20f },
            LinearLayout.LayoutParams(dp(34), dp(36)))
        bar.addView(glyphButton("\u203a") { web.findNext(true) }.apply { textSize = 20f },
            LinearLayout.LayoutParams(dp(34), dp(36)))
        bar.addView(glyphButton("\u2715") { hideFindBar() }.apply { textSize = 18f },
            LinearLayout.LayoutParams(dp(36), dp(36)))
        topBar.addView(bar, LinearLayout.LayoutParams(-1, -2))
        findBar = bar
        findField = field
        refreshTopBarHeight()
        field.requestFocus()
    }

    private fun hideFindBar() {
        val bar = findBar ?: return
        findBar = null
        findField = null
        tabs.getOrNull(activeTab)?.webView?.let { web ->
            web.setFindListener(null)
            web.clearMatches()
        }
        try {
            topBar.removeView(bar)
        } catch (_: Throwable) {
        }
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(bar.windowToken, 0)
        refreshTopBarHeight()
    }

    // The toolbar grew or shrank by a strip, so the page padding has to follow it.
    private fun refreshTopBarHeight() {
        if (!::topBar.isInitialized) return
        topBar.post {
            if (!::topBar.isInitialized) return@post
            topBarHeight = topBar.height
            // The find row lives in the bar, so the bar must be on screen to use it.
            if (findBar != null) toolbarHidden = false
            settleChrome()
        }
    }

    // A failed load used to leave a white page with no explanation; this is the browser's
    // own offline/error page, with the address and a retry.
    private fun showLoadError(tab: BrowserTab, failingUrl: String, detail: String) {
        if (tab.url.isBlank()) return
        progress.visibility = View.GONE
        hideRefreshIndicator()
        val isOffline = try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            @Suppress("DEPRECATION")
            cm?.activeNetworkInfo?.isConnected != true
        } catch (_: Throwable) { false }
        val kind = ErrorStates.classify(detail, isOffline)
        val page = ErrorStates.buildLoadError(
            this, kind, failingUrl, detail,
            ErrorStates.Colors(bg, fg, muted, accent)
        ) {
            tab.url = failingUrl
            renderActiveTab()
            tabs.getOrNull(activeTab)?.webView?.loadUrl(failingUrl)
        }
        pageArea.removeAllViews()
        pageArea.addView(page, FrameLayout.LayoutParams(-1, -1))
        revealChrome()
    }

    private fun goBack() {
        val tab = tabs.getOrNull(activeTab) ?: return showHome()
        val web = tab.webView ?: return showHome()
        if (!web.canGoBack()) return showHome()
        rememberScroll(tab, web.scrollY)
        web.goBack()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                controlsTouchActive = true
                controlsHandler.removeCallbacks(controlsScrollEnd)
                // A press that lands on the toolbar pins it open until the finger lifts.
                val barTouched = if (::topBar.isInitialized && topBar.visibility == View.VISIBLE) {
                    val loc = IntArray(2)
                    topBar.getLocationOnScreen(loc)
                    ev.rawY >= loc[1] && ev.rawY <= loc[1] + topBar.height &&
                        ev.rawY >= 0f
                } else false
                if (barTouched) {
                    controlsTouchHold = true
                    pendingScrollAccum = 0f
                    pendingScrollDir = 0
                    if (topControlsOffset != 0f) {
                        updateTopControlsState(permitted = 0, shown = true, animate = true)
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                controlsTouchActive = false
                controlsTouchHold = false
                if (scrollSequenceActive) scheduleScrollEnd()
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    // ---- Chrome's auto-hiding top bar ----------------------------------------
    //
    // This is a port of Chromium's own top-controls algorithm, the one Chrome for Android
    // uses to hide and show its toolbar: cc/input/top_controls_manager.cc (Copyright 2013
    // The Chromium Authors, BSD-style licence). The scroll distance of one gesture is
    // accumulated, the bar follows it one pixel per pixel inside [0, height], and when the
    // gesture ends the bar settles by threshold and by scroll direction, eased over
    // Chromium's kShowHideMaxDurationMs (200 ms) with its ease curve.
    //
    // One part has to differ. Chromium consumes the scroll while the bar moves, so the page
    // stays still. A WebView cannot give a scroll delta back, so the page does scroll, and
    // this app keeps the page's top inset equal to the bar's visible height instead
    // (Chromium's ContentTopOffset). The page's top edge then stays glued to the bar's
    // bottom edge, its bottom edge stays on the screen, and nothing moves twice.

    // kShowHideMaxDurationMs in top_controls_manager.cc.
    private val topControlsMaxDurationMs = 200L
    // The show/hide thresholds Chromium hands to the manager.
    private val controlsShowThreshold = 0.3f
    private val controlsHideThreshold = 0.3f

    private val controlsHeight: Float
        get() = topBarHeight.toFloat()

    private fun attachScrollHide(view: View) {
        view.setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
            if (topBarHeight == 0 || !::topBar.isInitialized) return@setOnScrollChangeListener
            if (ignoreTopReset) {
                // The first scroll report after a document starts is the page setting its
                // own offset (a restored position, a jump to an anchor), never a gesture:
                // it must not count towards hiding or revealing the bar.
                ignoreTopReset = false
                return@setOnScrollChangeListener
            }
            val delta = scrollY - oldScrollY
            if (delta != 0) onPageScroll(delta.toFloat(), atTop = scrollY <= 0)
        }
    }

    // Every scroll path ends here, from the WebView's own scrolling and from the nested
    // scrollers reported by CHROME_SCRIPT. [delta] is Chromium's pending_delta in device
    // pixels: positive when the content moved up, negative when it moved down.
    private fun onPageScroll(delta: Float, atTop: Boolean) {
        if (topBarHeight == 0 || !::topBar.isInitialized) return
        if (fullscreenHolder != null || pageImmersive) return
        if (controlsTouchHold) return
        if (!prefs.getBoolean(KEY_AUTO_HIDE, true)) {
            if (toolbarHidden || topControlsOffset != 0f) {
                updateTopControlsState(permitted = 0, shown = true, animate = true)
            }
            return
        }
        if (android.os.SystemClock.uptimeMillis() < controlsSuppressScrollUntil) return
        if (toolbarAnimating && !controlsTouchActive) return
        if (!::address.isInitialized) return
        // Screens that own the bar keep it out of the scroll path: the keyboard is up, a
        // panel is open, the find row is showing or the account page replaced the browser.
        if (address.hasFocus() || activeOverlay != null || accountPageView != null) return
        if (findBar != null) return
        if (atTop) {
            pendingScrollAccum = 0f
            pendingScrollDir = 0
            // The page has nowhere to scroll up to, so the bar is shown and stays shown.
            updateTopControlsState(permitted = 1, shown = true, animate = true)
            return
        }
        // Away from the top the bar is free again, so scrolling can hide it.
        controlsPermittedState = 0
        // Tiny opposing jitters must not start a hide/show animation. Wait until the
        // gesture has moved in one direction past a small threshold.
        val dir = if (delta > 0f) 1 else -1
        if (dir != pendingScrollDir) {
            pendingScrollDir = dir
            pendingScrollAccum = 0f
        }
        pendingScrollAccum += kotlin.math.abs(delta)
        if (!scrollSequenceActive && pendingScrollAccum < scrollMicroThreshold) return
        beginScrollSequence()
        scrollBy(delta)
        scheduleScrollEnd()
    }

    private fun beginScrollSequence() {
        if (scrollSequenceActive) return
        scrollSequenceActive = true
        scrollBegin()
    }

    // A real gesture ends on a finger lift, a fling ends when the scroll events go quiet.
    // Waiting for the quiet covers both, so the bar always settles.
    private fun scheduleScrollEnd() {
        controlsHandler.removeCallbacks(controlsScrollEnd)
        if (!controlsTouchActive) {
            controlsHandler.postDelayed(controlsScrollEnd, 130L)
        }
    }

    private fun endScrollSequence() {
        if (!scrollSequenceActive || controlsTouchActive || controlsTouchHold) return
        scrollSequenceActive = false
        pendingScrollAccum = 0f
        pendingScrollDir = 0
        scrollEnd()
    }

    // ScrollBegin() in top_controls_manager.cc.
    private fun scrollBegin() {
        resetTopControlsAnimation()
        controlsScrollDelta = 0f
        controlsScrollBeginOffset = topControlsOffset
        // Freeze the page padding for this gesture so the WebView is not re-laid-out.
        controlsBasePadding = pageArea.paddingTop
    }

    // ScrollBy() in top_controls_manager.cc.
    private fun scrollBy(pendingDelta: Float) {
        if (controlsHeight <= 0f) return
        // A permitted state blocks the scroll that would go against it.
        if (controlsPermittedState == 1 && pendingDelta > 0f) return
        if (controlsPermittedState == 2 && pendingDelta < 0f) return
        controlsScrollDelta += pendingDelta
        setControlsTopOffset(controlsScrollBeginOffset - controlsScrollDelta)
        // If the bar is fully visible, the current position becomes the new baseline even
        // if the gesture did not end.
        if (topControlsOffset == 0f) {
            controlsScrollDelta = 0f
            controlsScrollBeginOffset = 0f
        }
        resetTopControlsAnimation()
    }

    // ScrollEnd() -> StartAnimationIfNecessary() in top_controls_manager.cc.
    private fun scrollEnd() = startAnimationIfNecessary()

    private fun startAnimationIfNecessary() {
        val height = controlsHeight
        if (height <= 0f) return
        if (topControlsOffset == 0f || topControlsOffset == -height) return
        // top_controls_show_height_ / top_controls_hide_height_ in the same file.
        val showHeight = height * controlsHideThreshold
        val hideHeight = height * (1f - controlsShowThreshold)
        val show = when {
            // Showing so much that the hide threshold will not trigger: show.
            topControlsOffset >= -showHeight -> true
            // Showing so little that the show threshold will not trigger: hide.
            topControlsOffset <= -hideHeight -> false
            // Either is possible, so the direction of the whole gesture decides.
            else -> controlsScrollDelta <= 0f
        }
        setupAnimation(show)
    }

    // SetControlsTopOffset() in top_controls_manager.cc: clamp first, then apply.
    private fun setControlsTopOffset(offset: Float) {
        val height = controlsHeight
        if (height <= 0f) return
        val clamped = offset.coerceIn(-height, 0f)
        if (clamped == topControlsOffset) return
        applyTopControlsOffset(clamped)
    }

    // The only place that writes the bar's translation or the page's top inset, so the two
    // can never disagree.
    private fun applyPageAreaPadding(topPadding: Int) {
        if (!::pageArea.isInitialized) return
        if (pageArea.paddingTop != topPadding || pageArea.paddingBottom != pageBottomPadding) {
            controlsSuppressScrollUntil = android.os.SystemClock.uptimeMillis() + 100L
            pageArea.setPadding(0, topPadding, 0, pageBottomPadding)
        }
    }

    private fun applyTopControlsOffset(offset: Float) {
        if (!::topBar.isInitialized || !::pageArea.isInitialized) return
        val height = controlsHeight
        if (height <= 0f) return
        topControlsOffset = offset
        if (standaloneMode || fullscreenHolder != null) return
        topBar.translationY = offset
        val page = pageArea.getChildAt(0)
        // Keep the page's top edge glued to the bar's visible bottom edge, but move it
        // by translation instead of re-laying-out the WebView on every frame: the padding
        // (controlsBasePadding) stays fixed for the whole gesture or animation.
        if (page != null) page.translationY = height + offset - controlsBasePadding
        toolbarHidden = offset <= -height + 0.5f
    }

    // SetupAnimation() in top_controls_manager.cc: one eased slide of a fixed maximum
    // duration, from wherever the bar is to the end of its travel.
    private fun setupAnimation(show: Boolean) {
        val height = controlsHeight
        if (height <= 0f) return
        val target = if (show) 0f else -height
        if (target == topControlsOffset) return
        resetTopControlsAnimation()
        // Freeze the padding for the whole slide; it is reconciled once at the end.
        controlsBasePadding = pageArea.paddingTop
        if (!MotionKit.animationsEnabled(this, prefs)) {
            controlsBasePadding = if (show) topBarHeight else 0
            applyPageAreaPadding(controlsBasePadding)
            topControlsOffset = target
            topBar.translationY = target
            val page = pageArea.getChildAt(0)
            if (page != null) page.translationY = 0f
            toolbarHidden = !show
            return
        }
        val id = controlsAnimationId
        val from = topControlsOffset
        toolbarAnimating = true
        val animator = ValueAnimator.ofFloat(from, target).apply {
            duration = topControlsMaxDurationMs
            // EaseTimingFunction in Chromium is cubic-bezier(0.25, 0.1, 0.25, 1).
            interpolator = android.view.animation.PathInterpolator(0.25f, 0.1f, 0.25f, 1f)
            addUpdateListener { animation ->
                if (id != controlsAnimationId) return@addUpdateListener
                setControlsTopOffset(animation.animatedValue as Float)
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (id != controlsAnimationId) return
                    controlsAnimation = null
                    toolbarAnimating = false
                    // Reconcile to the resting representation: padding carries the position,
                    // translations go back to zero, with no per-frame re-layout.
                    controlsBasePadding = if (target == 0f) topBarHeight else 0
                    applyPageAreaPadding(controlsBasePadding)
                    topControlsOffset = target
                    topBar.translationY = target
                    val page = pageArea.getChildAt(0)
                    if (page != null) page.translationY = 0f
                }
            })
        }
        controlsAnimation = animator
        animator.start()
    }

    // ResetAnimations() in top_controls_manager.cc.
    private fun resetTopControlsAnimation() {
        controlsAnimationId++
        controlsAnimation?.cancel()
        controlsAnimation = null
        toolbarAnimating = false
    }

    // UpdateTopControlsState() in top_controls_manager.cc: the permitted state plus the
    // wanted position, for example a new page (free, shown) or a page top (shown only).
    private fun updateTopControlsState(permitted: Int, shown: Boolean, animate: Boolean) {
        controlsPermittedState = permitted
        val height = controlsHeight
        if (height <= 0f || !::topBar.isInitialized) return
        val target = if (shown) 0f else -height
        if (target == topControlsOffset) return
        if (animate) setupAnimation(shown) else {
            resetTopControlsAnimation()
            controlsBasePadding = if (shown) topBarHeight else 0
            applyPageAreaPadding(controlsBasePadding)
            topControlsOffset = target
            topBar.translationY = target
            val page = pageArea.getChildAt(0)
            if (page != null) page.translationY = 0f
            toolbarHidden = !shown
        }
    }

    private fun showToolbar() {
        if (!::topBar.isInitialized || topBarHeight == 0) return
        updateTopControlsState(permitted = 0, shown = true, animate = true)
    }

    private fun hideToolbar() {
        if (!::topBar.isInitialized || topBarHeight == 0) return
        if (::address.isInitialized && address.hasFocus()) return
        updateTopControlsState(permitted = 2, shown = false, animate = true)
    }

    // Puts the browser chrome back on screen after a scroll, a new page, an incoming tab
    // or a full-window screen (account page, fullscreen video) left it out of sight.
    // Standalone installs and fullscreen video own their chrome and are left alone.
    private fun revealChrome() {
        if (!::topBar.isInitialized || standaloneMode || fullscreenHolder != null) return
        pageImmersive = false
        if (topBar.visibility != View.VISIBLE) {
            topBar.visibility = View.VISIBLE
            topBar.alpha = 1f
        }
        showToolbar()
    }

    private fun applyToolbarDelta(delta: Double) {
        if (delta == 0.0) return
        lastInnerScrollAt = android.os.SystemClock.uptimeMillis()
        if (pullTracking) {
            pullTracking = false
            pullDistance = 0f
            hideRefreshIndicator()
        }
        // The page script measures CSS pixels; the bar moves in device pixels.
        onPageScroll((delta * resources.displayMetrics.density).toFloat(), atTop = false)
    }

    private fun setPageImmersive(active: Boolean) {
        if (pageImmersive == active) return
        pageImmersive = active
        if (active) hideToolbar() else showToolbar()
    }

    // Resting state for the current [toolbarHidden] value, used after a layout change, a
    // tab switch or a screen swap so the offset and the page inset always agree.
    private fun settleChrome() {
        if (!::topBar.isInitialized || standaloneMode) return
        resetTopControlsAnimation()
        scrollSequenceActive = false
        controlsScrollDelta = 0f
        pendingScrollAccum = 0f
        pendingScrollDir = 0
        if (topBarHeight <= 0) return
        controlsBasePadding = if (toolbarHidden) 0 else topBarHeight
        applyPageAreaPadding(controlsBasePadding)
        applyTopControlsOffset(if (toolbarHidden) -controlsHeight else 0f)
        controlsScrollBeginOffset = topControlsOffset
    }

    // Every panel eases in: the scrim fades and the card rises a few dp into place. The
    // WebView underneath is untouched, so this cannot disturb page scrolling.
    private fun showOverlay(overlay: View) {
        activeOverlay?.let { previous ->
            if (previous !== overlay) {
                previous.animate().cancel()
                try {
                    root.removeView(previous)
                } catch (_: Throwable) {
                }
            }
        }
        activeOverlay = overlay
        overlay.isClickable = true
        val panel = (overlay as? ViewGroup)?.getChildAt(0)
        val animate = MotionKit.animationsEnabled(this, prefs)
        overlay.alpha = if (animate) 0f else 1f
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        if (!animate) return
        if (panel != null) panel.translationY = dp(18).toFloat()
        overlay.animate()
            .alpha(1f)
            .setDuration(180L)
            .setInterpolator(DecelerateInterpolator(1.6f))
            .withEndAction { overlay.alpha = 1f }
            .start()
        panel?.animate()
            ?.translationY(0f)
            ?.setDuration(220L)
            ?.setInterpolator(DecelerateInterpolator(1.5f))
            ?.start()
    }

    private fun hideOverlay(overlay: View) {
        if (activeOverlay === overlay) activeOverlay = null
        // Swallow taps on the fading panel so a second tap cannot reach the page behind
        // it, but do not run the close action again.
        overlay.setOnClickListener(null)
        overlay.isClickable = true
        val animate = MotionKit.animationsEnabled(this, prefs) && overlay.isAttachedToWindow
        if (!animate) {
            try {
                root.removeView(overlay)
            } catch (_: Throwable) {
            }
            return
        }
        overlay.animate().cancel()
        val panel = (overlay as? ViewGroup)?.getChildAt(0)
        panel?.animate()?.cancel()
        overlay.animate()
            .alpha(0f)
            .setDuration(140L)
            .setInterpolator(android.view.animation.AccelerateInterpolator(1.4f))
            .withEndAction {
                try {
                    root.removeView(overlay)
                } catch (_: Throwable) {
                }
            }
            .start()
        panel?.animate()
            ?.translationY(dp(14).toFloat())
            ?.setDuration(140L)
            ?.start()
    }

    private fun captureWebView(web: WebView): Bitmap? {
        return try {
            val w = web.width.takeIf { it > 0 } ?: return null
            val h = web.height.takeIf { it > 0 } ?: return null
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            web.draw(canvas)
            // Keep the page's shape: a fixed 400x240 stretch makes every card look wrong.
            val targetH = (400f * h / w).toInt().coerceIn(1, 1200)
            val scaled = Bitmap.createScaledBitmap(bmp, 400, targetH, true)
            if (scaled !== bmp) bmp.recycle()
            scaled
        } catch (_: Throwable) {
            null
        }
    }

    private fun showTabSwitcher() {
        val overlay = FrameLayout(this).apply { setBackgroundColor(scrim) }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(bg, dp(28))
            clipToOutline = true
            elevation = dp(18).toFloat()
            setPadding(dp(16), dp(8), dp(16), dp(16))
        }
        overlay.setOnClickListener { hideOverlay(overlay) }
        panel.addView(sheetHandle(), LinearLayout.LayoutParams(-1, -2))

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "Tabs"
            textSize = 22f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(TextView(this).apply {
            text = "+ New tab"
            textSize = 13f
            setTextColor(onAccent)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = rounded(accent, dp(18))
            isClickable = true
            isFocusable = true
            attachPressFeedback(this)
            setOnClickListener {
                Haptics.toggle(this@BrowserActivity, prefs)
                hideOverlay(overlay)
                addTab()
            }
        }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })
        header.addView(glyphButton("\u2715") { hideOverlay(overlay) }, LinearLayout.LayoutParams(dp(40), dp(40)))
        panel.addView(header, LinearLayout.LayoutParams(-1, -2))
        val search = EditText(this).apply {
            hint = "Search tabs"
            setHintTextColor(muted)
            setTextColor(fg)
            textSize = 14f
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(dp(14), dp(9), dp(14), dp(9))
            background = rounded(surface, dp(20))
        }
        panel.addView(search, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })

        var groupFilter = ""
        val groupRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, dp(2))
        }
        panel.addView(
            android.widget.HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                addView(groupRow)
            },
            LinearLayout.LayoutParams(-1, -2)
        )

        val countLabel = TextView(this).apply {
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(8), 0, dp(8))
        }
        val countRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        countRow.addView(countLabel, LinearLayout.LayoutParams(0, -2, 1f))
        countRow.addView(TextView(this).apply {
            text = "Close all"
            textSize = 12f
            setTextColor(accent)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(6), dp(4), dp(6))
            isClickable = true
            setOnClickListener {
                closeAllTabs()
                hideOverlay(overlay)
                showTabSwitcher()
            }
        }, LinearLayout.LayoutParams(-2, -2))
        panel.addView(countRow, LinearLayout.LayoutParams(-1, -2))

        val cleanupRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, dp(6))
        }
        fun cleanupAction(label: String, action: () -> Unit) {
            cleanupRow.addView(TextView(this).apply {
                text = label
                textSize = 12f
                setTextColor(accent)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = rounded(surface, dp(16))
                isClickable = true
                setOnClickListener { action() }
            }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
        }
        cleanupAction("Close duplicates") {
            closeDuplicateTabs()
            hideOverlay(overlay)
            if (tabs.isNotEmpty()) showTabSwitcher()
        }
        cleanupAction("Recently closed") {
            hideOverlay(overlay)
            showRecentlyClosedPanel()
        }
        cleanupAction("Save group") {
            val groupName = if (groupFilter.isNotBlank()) groupFilter
            else tabs.getOrNull(activeTab)?.group.orEmpty()
            if (groupName.isBlank()) {
                Toast.makeText(this, "Put a tab in a group first", Toast.LENGTH_SHORT).show()
            } else {
                saveGroupForLater(groupName)
                hideOverlay(overlay)
                showTabSwitcher()
            }
        }
        panel.addView(android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(cleanupRow)
        }, LinearLayout.LayoutParams(-1, -2))

        // Chrome shows two cards per line. Build the rows by hand: a weight in a
        // GridLayout row spec made the cards collapse into a thin unreadable strip,
        // so each row is a plain LinearLayout that splits the width into two halves.
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, dp(10))
        }

        fun afterClose() {
            hideOverlay(overlay)
            if (tabs.isNotEmpty()) showTabSwitcher()
        }
        var renderList: () -> Unit = {}

        fun refreshGroupChips() {
            groupRow.removeAllViews()
            val names = tabs.map { it.group }.filter { it.isNotBlank() }.distinct()
            (listOf("") + names).forEach { name ->
                val selected = groupFilter == name
                groupRow.addView(TextView(this).apply {
                    text = if (name.isEmpty()) "All tabs" else name
                    textSize = 12f
                    setTextColor(if (selected) Color.WHITE else fg)
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                    background = rounded(if (selected) accent else surface, dp(16))
                    isClickable = true
                    setOnClickListener {
                        groupFilter = name
                        refreshGroupChips()
                        renderList()
                    }
                }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
            }
        }

        renderList = {
            list.removeAllViews()
            val needle = search.text.toString().trim().lowercase(Locale.ROOT)
            val now = System.currentTimeMillis()
            val visible = tabs.withIndex().filter { entry ->
                val tab = entry.value
                (groupFilter.isEmpty() || tab.group == groupFilter) &&
                    (needle.isEmpty() ||
                        tab.title.lowercase(Locale.ROOT).contains(needle) ||
                        tab.url.lowercase(Locale.ROOT).contains(needle))
            }
            countLabel.text = if (visible.size == tabs.size) "${tabs.size} open"
            else "${visible.size} of ${tabs.size} shown"
            // Card width on screen decides the thumbnail height, so every card
            // keeps the same shape on any screen size.
            val cardWidth = ((resources.displayMetrics.widthPixels - dp(40)) / 2)
                .coerceAtLeast(dp(120))
            val thumbHeight = (cardWidth * 1.15f).toInt()
            var currentRow: LinearLayout? = null
            visible.forEachIndexed { position, entry ->
                val index = entry.index
                val tab = entry.value
                val inactive = tab.url.isNotBlank() && now - tab.lastActive > INACTIVE_TAB_MS
                val title = tab.title.ifBlank {
                    if (tab.incognito) "New incognito tab" else "New tab"
                }
                val active = index == activeTab
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.TOP
                    background = roundedStroke(
                        if (active) raised else surface,
                        dp(20),
                        if (active) accent else divider,
                        dp(if (active) 2 else 1)
                    )
                    clipToOutline = true
                    elevation = dp(if (active) 6 else 2).toFloat()
                    setPadding(dp(6), dp(6), dp(6), 0)
                    isClickable = true
                    attachPressFeedback(this)
                    setOnClickListener {
                        val target = tabs[index]
                        pendingLockedTabUrl = target.url
                        TabLock.promptUnlock(this@BrowserActivity, target.url,
                            onUnlocked = {
                                pendingLockedTabUrl = null
                                if (TabLock.isLocked(this@BrowserActivity, target.url)) {
                                    tabUnlockedForSession.add(target.url)
                                }
                                activeTab = index
                                tabs[index].lastActive = System.currentTimeMillis()
                                hideOverlay(overlay)
                                renderActiveTab()
                            },
                            onDenied = { pendingLockedTabUrl = null })
                    }
                    setOnLongClickListener {
                        showTabGroupEditor(index)
                        true
                    }
                }

                // Big page picture at the top of the card, like Chrome.
                val shotWrap = FrameLayout(this).apply {
                    background = rounded(if (darkMode) Color.rgb(28, 35, 50) else Color.rgb(237, 241, 248), dp(15))
                    clipToOutline = true
                }
                val thumb = tab.thumbnail
                if (thumb != null) {
                    shotWrap.addView(ImageView(this).apply {
                        setImageBitmap(thumb)
                        scaleType = ImageView.ScaleType.CENTER_CROP
                    }, FrameLayout.LayoutParams(-1, thumbHeight))
                } else {
                    shotWrap.addView(TextView(this).apply {
                        text = title.trim().take(1).uppercase(Locale.ROOT)
                        textSize = 32f
                        setTextColor(muted)
                        gravity = Gravity.CENTER
                    }, FrameLayout.LayoutParams(-1, thumbHeight))
                }
                card.addView(shotWrap, LinearLayout.LayoutParams(-1, thumbHeight))

                // Title strip under the picture: favicon, truncated title, close.
                val titleRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(4), dp(8), dp(2), dp(8))
                }
                tab.icon?.let { icon ->
                    titleRow.addView(ImageView(this).apply {
                        setImageBitmap(icon)
                        scaleType = ImageView.ScaleType.FIT_CENTER
                    }, LinearLayout.LayoutParams(dp(16), dp(16)).apply { rightMargin = dp(7) })
                }
                if (tab.incognito) {
                    titleRow.addView(TextView(this).apply {
                        text = "Private"
                        textSize = 9.5f
                        setTextColor(incognitoHint)
                        typeface = Typeface.DEFAULT_BOLD
                        background = rounded(incognitoPill, dp(8))
                        setPadding(dp(6), dp(2), dp(6), dp(2))
                    }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })
                }
                titleRow.addView(TextView(this).apply {
                    text = title +
                        (if (tab.group.isNotBlank()) "  ·  " + tab.group else "") +
                        (if (inactive) "  ·  Inactive" else "")
                    textSize = 12.5f
                    setTextColor(if (active) accent else if (inactive) muted else fg)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(0, -2, 1f))
                titleRow.addView(TextView(this).apply {
                    text = "\u2715"
                    textSize = 15f
                    setTextColor(muted)
                    gravity = Gravity.CENTER
                    isClickable = true
                    setOnClickListener {
                        if (MotionKit.animationsEnabled(this@BrowserActivity, prefs)) {
                            card.animate().cancel()
                            card.animate()
                                .alpha(0f).scaleX(0.8f).scaleY(0.8f)
                                .setDuration(150L)
                                .setInterpolator(android.view.animation.AccelerateInterpolator(1.5f))
                                .withEndAction {
                                    closeTab(index)
                                    afterClose()
                                }
                                .start()
                        } else {
                            closeTab(index)
                            afterClose()
                        }
                    }
                }, LinearLayout.LayoutParams(dp(30), dp(30)))
                card.addView(titleRow, LinearLayout.LayoutParams(-1, -2))

                if (MotionKit.animationsEnabled(this, prefs)) {
                    if (!inactive) MotionKit.animateTabCardEntrance(card, position % 8)
                    MotionKit.attachSwipeToClose(card, onClose = {
                        closeTab(index)
                        afterClose()
                    })
                }

                // Two cards per line; a new row starts on every even position.
                if (position % 2 == 0) {
                    val newRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    list.addView(newRow, LinearLayout.LayoutParams(-1, -2).apply {
                        setMargins(dp(12), dp(4), dp(12), dp(4))
                    })
                    currentRow = newRow
                }
                currentRow?.addView(card, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (position % 2 == 0) rightMargin = dp(4) else leftMargin = dp(4)
                })
            }
            // An odd last card keeps its half width instead of stretching full width.
            if (visible.size % 2 == 1) {
                currentRow?.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            }
            if (visible.isEmpty()) {
                list.addView(TextView(this).apply {
                    text = if (tabs.isEmpty()) "No tabs" else "No tab matches that"
                    textSize = 14f
                    setTextColor(muted)
                    setPadding(dp(4), dp(8), dp(4), 0)
                })
            }
        }

        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(text: Editable?) {
                renderList()
            }
        })

        // Capture before the cards are built: the active tab always gets a fresh
        // preview, background tabs keep the last one they had while they were visible.
        tabs.forEachIndexed { index, t ->
            val web = t.webView ?: return@forEachIndexed
            if (t.thumbnail == null || index == activeTab) {
                captureWebView(web)?.let { shot -> t.thumbnail = shot }
            }
        }
        refreshGroupChips()
        renderList()

        // Chrome-style cleanup: tabs untouched for a day can be closed in one tap.
        val inactiveCount = tabs.count {
            it.url.isNotBlank() && System.currentTimeMillis() - it.lastActive > INACTIVE_TAB_MS
        }
        if (inactiveCount > 0) {
            panel.addView(TextView(this).apply {
                text = "Close $inactiveCount inactive tab" + (if (inactiveCount == 1) "" else "s")
                textSize = 13f
                setTextColor(accent)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(4), 0, 0, dp(8))
                isClickable = true
                setOnClickListener {
                    val cutoff = System.currentTimeMillis() - INACTIVE_TAB_MS
                    for (index in tabs.indices.reversed()) {
                        if (index == activeTab) continue
                        val candidate = tabs[index]
                        if (candidate.url.isNotBlank() && candidate.lastActive < cutoff) {
                            closeTab(index)
                        }
                    }
                    hideOverlay(overlay)
                    showTabSwitcher()
                }
            }, LinearLayout.LayoutParams(-1, -2))
        }

        val scroll = ScrollView(this).apply { setBackgroundColor(Color.TRANSPARENT) }
        scroll.addView(list)
        panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        overlay.addView(panel, FrameLayout.LayoutParams(-1, -1).apply { topMargin = dp(18) })
        showOverlay(overlay)
    }

    private fun showTabGroupEditor(index: Int) {
        val tab = tabs.getOrNull(index) ?: return
        val names = tabs.map { it.group }.filter { it.isNotBlank() }.distinct().toMutableList()
        if (tab.group.isNotBlank() && !names.contains(tab.group)) names.add(0, tab.group)
        val options = ArrayList<String>(names)
        options.add("New group…")
        options.add("Remove from group")
        val labels = options.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Tab group")
            .setItems(labels) { _, which ->
                when (labels[which]) {
                    "New group…" -> promptNewTabGroup(index)
                    "Remove from group" -> {
                        tabs.getOrNull(index)?.group = ""
                        saveSession()
                        showTabSwitcher()
                    }
                    else -> {
                        tabs.getOrNull(index)?.group = labels[which]
                        saveSession()
                        showTabSwitcher()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptNewTabGroup(index: Int) {
        val input = EditText(this).apply {
            hint = "Group name"
            setHintTextColor(muted)
            setTextColor(fg)
            setSingleLine(true)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        AlertDialog.Builder(this)
            .setTitle("New tab group")
            .setView(input)
            .setPositiveButton("Create") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    tabs.getOrNull(index)?.group = name
                    saveSession()
                }
                showTabSwitcher()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun closeTab(index: Int) {
        Haptics.tabClose(tabsButton, prefs)
        val closedTab = tabs.getOrNull(index)
        tabs.getOrNull(index)?.let { rememberClosedTab(it) }
        if (tabs.size <= 1) {
            val tab = tabs[0]
            tab.startScript?.remove()
            tab.webView?.let { detach(it); it.stopLoading(); it.destroy() }
            tabs[0] = BrowserTab()
            activeTab = 0
        } else {
            val removed = tabs.removeAt(index)
            removed.startScript?.remove()
            removed.webView?.let { detach(it); it.stopLoading(); it.destroy() }
            // Closing a tab to the left of the active one must keep the same page active.
            if (index < activeTab) activeTab--
            activeTab = activeTab.coerceAtMost(tabs.lastIndex)
        }
        if (closedTab != null) clearOnExitForClosed(listOf(closedTab))
        renderActiveTab()
    }

    // v1.4: clear cookies for clear-on-exit hosts once their last tab closes.
    private fun clearOnExitForClosed(closed: List<BrowserTab>) {
        val listed = closed.mapNotNull { tab ->
            try { Uri.parse(tab.url).host } catch (_: Throwable) { null }
        }.filter { SitePrivacy.isClearOnExit(this, it) }
        if (listed.isEmpty()) return
        val stillOpen = tabs.any { tab ->
            val host = try { Uri.parse(tab.url).host } catch (_: Throwable) { null }
            host != null && SitePrivacy.isClearOnExit(this, host)
        }
        if (stillOpen) return
        SitePrivacy.clearSiteDataOnTabClose(this, null, listed.first(), false)
    }

    // Chrome's "close all tabs": everything shuts down and one fresh tab is left behind.
    private fun closeAllTabs() {
        val closedTabs = tabs.toList()
        tabs.forEach { tab -> rememberClosedTab(tab) }
        tabs.forEach { tab ->
            tab.startScript?.remove()
            tab.startScript = null
            tab.webView?.let { web ->
                detach(web)
                web.stopLoading()
                web.destroy()
            }
            tab.webView = null
        }
        tabs.clear()
        tabs.add(BrowserTab())
        activeTab = 0
        clearOnExitForClosed(closedTabs)
        renderActiveTab()
    }

    // -------------------------------------------------------- tab cleanup

    private data class ClosedTab(val title: String, val url: String, val time: Long)
    private data class SavedTabGroup(val name: String, val tabs: List<Shortcut>, val time: Long)

    private fun rememberClosedTab(tab: BrowserTab) {
        if (tab.incognito || tab.url.isBlank()) return
        tabSessionStore.addClosed(
            TabSessionStore.ClosedTab(
                title = tab.title.ifBlank { displayUrl(tab.url) },
                url = tab.url,
                time = System.currentTimeMillis()
            )
        )
    }

    private fun loadClosedTabs(): List<ClosedTab> =
        tabSessionStore.loadClosed().map {
            ClosedTab(title = it.title, url = it.url, time = it.time)
        }

    private fun closeDuplicateTabs() {
        val activeKey = tabs.getOrNull(activeTab)?.url.orEmpty()
            .trim().trimEnd('/').lowercase(Locale.ROOT)
        val keep = mutableSetOf<String>()
        if (activeKey.isNotEmpty()) keep.add(activeKey)
        val duplicates = mutableListOf<Int>()
        tabs.forEachIndexed { index, tab ->
            if (index == activeTab) return@forEachIndexed
            val key = tab.url.trim().trimEnd('/').lowercase(Locale.ROOT)
            if (key.isEmpty()) return@forEachIndexed
            if (!keep.add(key)) duplicates.add(index)
        }
        duplicates.sortedDescending().forEach { closeTab(it) }
        Toast.makeText(
            this,
            when {
                duplicates.isEmpty() -> "No duplicate tabs"
                duplicates.size == 1 -> "Closed 1 duplicate tab"
                else -> "Closed ${duplicates.size} duplicate tabs"
            },
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun showRecentlyClosedPanel() {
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
            text = "Recently closed"
            textSize = 20f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(glyphButton("\u2715") { hideOverlay(overlay) }, LinearLayout.LayoutParams(dp(40), dp(40)))
        panel.addView(header, LinearLayout.LayoutParams(-1, -2))
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val entries = loadClosedTabs()
        if (entries.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "Tabs you close appear here, ready to open again."
                textSize = 14f
                setTextColor(muted)
                setPadding(dp(4), dp(12), dp(4), 0)
            })
        }
        entries.forEach { entry ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = rounded(surface, dp(14))
                isClickable = true
                setOnClickListener {
                    hideOverlay(overlay)
                    openInNewTab(entry.url)
                }
            }
            row.addView(TextView(this).apply {
                text = entry.title
                textSize = 15f
                setTextColor(fg)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            })
            row.addView(TextView(this).apply {
                text = displayUrl(entry.url)
                textSize = 12f
                setTextColor(muted)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(3), 0, 0)
            })
            list.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
        if (entries.isNotEmpty()) {
            list.addView(TextView(this).apply {
                text = "Restore all"
                textSize = 13f
                setTextColor(accent)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(4), dp(10), 0, dp(6))
                isClickable = true
                setOnClickListener {
                    hideOverlay(overlay)
                    entries.take(10).forEach { openInNewTab(it.url) }
                }
            })
            list.addView(TextView(this).apply {
                text = "Clear list"
                textSize = 13f
                setTextColor(muted)
                setPadding(dp(4), dp(6), 0, dp(6))
                isClickable = true
                setOnClickListener {
                    tabSessionStore.clearClosed()
                    hideOverlay(overlay)
                    showRecentlyClosedPanel()
                }
            })
        }
        val scroll = ScrollView(this).apply { setBackgroundColor(bg) }
        scroll.addView(list)
        panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        overlay.addView(panel, FrameLayout.LayoutParams(-1, -1))
        showOverlay(overlay)
    }

    private fun loadSavedGroups(): List<SavedTabGroup> =
        tabSessionStore.loadGroups().map { group ->
            SavedTabGroup(
                name = group.name,
                tabs = group.tabs.map { Shortcut(it.title, it.url) },
                time = group.time
            )
        }

    private fun saveSavedGroups(groups: List<SavedTabGroup>) {
        tabSessionStore.saveGroups(
            groups.map { group ->
                TabSessionStore.SavedGroup(
                    name = group.name,
                    tabs = group.tabs.map {
                        TabSessionStore.SessionTab(title = it.label, url = it.url)
                    },
                    time = group.time
                )
            }
        )
    }

    private fun saveGroupForLater(name: String) {
        val members = tabs.filter { it.group == name && it.url.isNotBlank() && !it.incognito }
        if (members.isEmpty()) {
            Toast.makeText(this, "That group has no pages to save", Toast.LENGTH_SHORT).show()
            return
        }
        val groups = loadSavedGroups().filterNot { it.name == name }.toMutableList()
        groups.add(
            0,
            SavedTabGroup(
                name = name,
                tabs = members.map { tab ->
                    Shortcut(tab.title.ifBlank { displayUrl(tab.url) }, tab.url)
                },
                time = System.currentTimeMillis()
            )
        )
        saveSavedGroups(groups)
        Toast.makeText(this, "Saved group \"$name\"", Toast.LENGTH_SHORT).show()
    }

    private fun openSavedGroup(group: SavedTabGroup) {
        if (group.tabs.isEmpty()) return
        group.tabs.forEach { shortcut ->
            addTab()
            tabs[activeTab].group = group.name
            navigate(shortcut.url)
        }
    }

    private fun showSavedGroupsPanel() {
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
            text = "Saved tab groups"
            textSize = 20f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(glyphButton("\u2715") { hideOverlay(overlay) }, LinearLayout.LayoutParams(dp(40), dp(40)))
        panel.addView(header, LinearLayout.LayoutParams(-1, -2))
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val groups = loadSavedGroups()
        if (groups.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "Save a tab group from the tab switcher and open it again later."
                textSize = 14f
                setTextColor(muted)
                setPadding(dp(4), dp(12), dp(4), 0)
            })
        }
        groups.forEach { group ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = rounded(surface, dp(14))
                isClickable = true
                setOnClickListener {
                    hideOverlay(overlay)
                    openSavedGroup(group)
                }
                setOnLongClickListener {
                    AlertDialog.Builder(this@BrowserActivity)
                        .setTitle("Remove \"${group.name}\"?")
                        .setPositiveButton("Remove") { _, _ ->
                            saveSavedGroups(loadSavedGroups().filterNot { it.name == group.name })
                            hideOverlay(overlay)
                            showSavedGroupsPanel()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                    true
                }
            }
            row.addView(TextView(this).apply {
                text = group.name
                textSize = 15f
                setTextColor(fg)
                typeface = Typeface.DEFAULT_BOLD
            })
            row.addView(TextView(this).apply {
                text = "${group.tabs.size} tab${if (group.tabs.size == 1) "" else "s"} \u00b7 Tap to open"
                textSize = 12f
                setTextColor(muted)
                setPadding(0, dp(3), 0, 0)
            })
            list.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
        val scroll = ScrollView(this).apply { setBackgroundColor(bg) }
        scroll.addView(list)
        panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        overlay.addView(panel, FrameLayout.LayoutParams(-1, -1))
        showOverlay(overlay)
    }

    private fun showSidebar() {
        val overlay = FrameLayout(this).apply { setBackgroundColor(scrim) }
        val panelWidth = minOf(dp(302), (resources.displayMetrics.widthPixels * 0.86f).toInt())
        // A small floating card, the way Chrome's menu sits over the page instead of
        // taking the whole side of the screen.
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(12), dp(12), dp(12), dp(10))
            background = rounded(bg, dp(28))
            clipToOutline = true
            elevation = dp(14).toFloat()
        }
        overlay.setOnClickListener { dismissSidebar(overlay, panel) }

        val tab = tabs.getOrNull(activeTab)
        val web = tab?.webView
        val currentPageUrl = tab?.url.orEmpty()

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun addMenuAction(icon: Int, enabled: Boolean, action: () -> Unit) {
            val slot = FrameLayout(this)
            slot.addView(
                circleAction(icon, enabled, action),
                FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER)
            )
            actions.addView(slot, LinearLayout.LayoutParams(0, dp(44), 1f))
        }
        addMenuAction(R.drawable.ic_arrow_back, web?.canGoBack() == true) {
            dismissSidebar(overlay, panel)
            goBack()
        }
        addMenuAction(R.drawable.ic_arrow_forward, web?.canGoForward() == true) {
            if (web != null && web.canGoForward()) web.goForward()
        }
        addMenuAction(
            if (pageSaved(KEY_BOOKMARKS, currentPageUrl)) R.drawable.ic_star_filled
            else R.drawable.ic_star,
            currentPageUrl.startsWith("http")
        ) {
            toggleSavedPage(KEY_BOOKMARKS, "bookmarks")
            dismissSidebar(overlay, panel)
        }
        addMenuAction(R.drawable.ic_download, true) {
            dismissSidebar(overlay, panel)
            showDownloadsPanel()
        }
        addMenuAction(R.drawable.ic_refresh, web != null) {
            web?.reload()
            dismissSidebar(overlay, panel)
        }
        panel.addView(actions, LinearLayout.LayoutParams(-1, -2))

        // Account at the top of the menu.
        val manager = sync
        val signedIn = manager != null && manager.isSignedIn()
        val accountRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = rounded(surface, dp(18))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                dismissSidebar(overlay, panel)
                openAccountPage()
            }
        }
        accountRow.addView(
            buildAvatarView(dp(34)),
            LinearLayout.LayoutParams(dp(34), dp(34)).apply { rightMargin = dp(10) }
        )
        val accountLabels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        accountLabels.addView(TextView(this).apply {
            text = if (signedIn && manager != null) {
                manager.accountName().ifBlank { manager.accountLogin() }
            } else "Guest"
            textSize = 15f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(-1, -2))
        accountLabels.addView(TextView(this).apply {
            text = if (signedIn && manager != null) "@" + manager.accountLogin()
            else "Tap to sign in"
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(2), 0, 0)
        }, LinearLayout.LayoutParams(-1, -2))
        accountRow.addView(accountLabels, LinearLayout.LayoutParams(0, -2, 1f))
        accountRow.addView(TextView(this).apply {
            text = "\u203a"
            textSize = 20f
            setTextColor(muted)
        })
        panel.addView(accountRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, dp(6))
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
            text = if (blockerReady) "Ads and trackers are blocked" else "Not ready"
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
                sync?.markSettingsChanged()
                Toast.makeText(
                    this@BrowserActivity,
                    if (checked) "Ad blocking on" else "Ad blocking off",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        toggleRow.addView(blockerSwitch)
        body.addView(toggleRow, LinearLayout.LayoutParams(-1, -2))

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

        body.addView(settingsRow("New tab", "Open a fresh tab") {
            dismissSidebar(overlay, panel)
            addTab()
        })

        body.addView(settingsRow("New incognito tab", "Nothing is saved to history") {
            dismissSidebar(overlay, panel)
            addTab(incognito = true)
        })

        body.addView(settingsRow("Find in page", "Search the text on this page") {
            dismissSidebar(overlay, panel)
            showFindBar()
        })

        body.addView(settingsRow("Reader mode", "Read this page without clutter") {
            dismissSidebar(overlay, panel)
            enterReaderMode()
        })

        body.addView(settingsRow(
            "Userscripts",
            if (userScripts.isEmpty()) "Add your own page scripts"
            else "${userScripts.count { it.enabled }} of ${userScripts.size} active"
        ) {
            dismissSidebar(overlay, panel)
            showUserScriptsPanel()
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

        val bookmarkCount = liveSavedPages(KEY_BOOKMARKS).size
        body.addView(settingsRow(
            "Bookmarks",
            if (bookmarkCount == 0) "No bookmarks yet"
            else "$bookmarkCount saved"
        ) {
            dismissSidebar(overlay, panel)
            showSavedPanel(
                KEY_BOOKMARKS,
                "Bookmarks",
                "Tap the star in the menu to bookmark a page."
            )
        })


        body.addView(settingsRow("Settings", "Appearance, privacy, sync and more") {
            dismissSidebar(overlay, panel)
            showSettingsPanel()
        })

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(bg)
        }
        scroll.addView(body)
        panel.addView(scroll, LinearLayout.LayoutParams(-1, -2))

        overlay.addView(
            panel,
            FrameLayout.LayoutParams(panelWidth, -2, Gravity.END or Gravity.TOP).apply {
                topMargin = dp(54)
                rightMargin = dp(8)
                bottomMargin = dp(20)
            }
        )
        // The card is parked on the menu button itself, not at a fixed offset below the
        // toolbar, so its top-right corner sits where the button is.
        showOverlay(overlay)
        // Only the position is adjusted once the card has been measured, so the menu
        // opens under the toolbar button in the same frame it is tapped.
        overlay.post { anchorSidebarToMenu(overlay, panel) }
    }

    // Chrome-style Settings: everything that is not a daily page action lives
    // here, so the menu stays minimal. Opened from the Settings row in showSidebar().
    private fun showSettingsPanel() {
        val overlay = FrameLayout(this).apply { setBackgroundColor(scrim) }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(bg, dp(28))
            clipToOutline = true
            elevation = dp(18).toFloat()
            setPadding(dp(16), dp(8), dp(16), dp(16))
        }
        overlay.setOnClickListener { hideOverlay(overlay) }
        panel.addView(sheetHandle(), LinearLayout.LayoutParams(-1, -2))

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
        header.addView(glyphButton("\u2715") { hideOverlay(overlay) }, LinearLayout.LayoutParams(dp(40), dp(40)))
        panel.addView(header, LinearLayout.LayoutParams(-1, -2))

        // Account lives at the top of Settings.
        val manager = sync
        val signedIn = manager != null && manager.isSignedIn()
        val accountRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = rounded(surface, dp(18))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                hideOverlay(overlay)
                openAccountPage()
            }
        }
        accountRow.addView(
            buildAvatarView(dp(34)),
            LinearLayout.LayoutParams(dp(34), dp(34)).apply { rightMargin = dp(10) }
        )
        val accountLabels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        accountLabels.addView(TextView(this).apply {
            text = if (signedIn && manager != null) {
                manager.accountName().ifBlank { manager.accountLogin() }
            } else "Guest"
            textSize = 15f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(-1, -2))
        accountLabels.addView(TextView(this).apply {
            text = if (signedIn && manager != null) "@" + manager.accountLogin()
            else "Tap to sign in"
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(2), 0, 0)
        }, LinearLayout.LayoutParams(-1, -2))
        accountRow.addView(accountLabels, LinearLayout.LayoutParams(0, -2, 1f))
        accountRow.addView(TextView(this).apply {
            text = "\u203a"
            textSize = 20f
            setTextColor(muted)
        })
        panel.addView(accountRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }

        // The one Sync entry: everything about sync — on/off, categories, Sync now,
        // last synced, devices — lives on the Sync screen this opens.
        body.addView(sectionLabel("GENERAL"))
        body.addView(settingsRow(
            "Sync",
            if (signedIn && manager != null) {
                manager.stateText() + " \u00b7 Last synced " + manager.lastSyncedLabel()
            } else {
                "Bookmarks, history, tabs and passwords across your devices"
            }
        ) {
            hideOverlay(overlay)
            showManageSyncPanel()
        }, LinearLayout.LayoutParams(-1, -2))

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
            text = if (blockerReady) "Ads and trackers are blocked" else "Not ready"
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
                sync?.markSettingsChanged()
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
                hideOverlay(overlay)
                startBlocker()
            })
        }

        body.addView(sectionLabel("APPEARANCE"))
        val engineRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isClickable = true
            isFocusable = true
            background = rounded(surface, dp(16))
            attachPressFeedback(this)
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
                    sync?.markSettingsChanged()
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
            isFocusable = true
            background = rounded(surface, dp(16))
            attachPressFeedback(this)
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
                    sync?.markSettingsChanged()
                    dialog.dismiss()
                    themeValue.text = themeName(which)
                    recreate()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        body.addView(themeRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

        val accentRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isClickable = true
            isFocusable = true
            background = rounded(surface, dp(16))
            attachPressFeedback(this)
        }
        accentRow.addView(TextView(this).apply {
            text = "Accent color"
            textSize = 15f
            setTextColor(fg)
        })
        val accentPreset = DynamicColor.accentPreset(prefs)
        val accentValue = TextView(this).apply {
            text = accentPreset.label
            textSize = 12f
            setTextColor(accent)
            setPadding(0, dp(3), 0, 0)
        }
        accentRow.addView(accentValue)
        accentRow.setOnClickListener {
            val names = DynamicColor.ACCENT_PRESETS.map { it.label }.toTypedArray()
            val checked = DynamicColor.ACCENT_PRESETS
                .indexOfFirst { it.key == DynamicColor.accentPreset(prefs).key }.coerceAtLeast(0)
            AlertDialog.Builder(this)
                .setTitle("Accent color")
                .setSingleChoiceItems(names, checked) { dialog, which ->
                    DynamicColor.saveAccentPreset(prefs, DynamicColor.ACCENT_PRESETS[which].key)
                    dialog.dismiss()
                    recreate()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        body.addView(accentRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

        val wallpaperKeys = arrayOf("aurora", "ocean", "sunset", "midnight")
        val wallpaperNames = arrayOf("Aurora", "Ocean", "Sunset", "Midnight")
        val wallpaperRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isClickable = true
            isFocusable = true
            background = rounded(surface, dp(16))
            attachPressFeedback(this)
        }
        wallpaperRow.addView(TextView(this).apply {
            text = "Home wallpaper"
            textSize = 15f
            setTextColor(fg)
        })
        val wallpaperCurrent = prefs.getString(KEY_NTP_WALLPAPER, "aurora") ?: "aurora"
        wallpaperRow.addView(TextView(this).apply {
            text = wallpaperNames[wallpaperKeys.indexOf(wallpaperCurrent).coerceAtLeast(0)]
            textSize = 12f
            setTextColor(accent)
            setPadding(0, dp(3), 0, 0)
        })
        wallpaperRow.setOnClickListener {
            val current = prefs.getString(KEY_NTP_WALLPAPER, "aurora") ?: "aurora"
            val checked = wallpaperKeys.indexOf(current).coerceAtLeast(0)
            AlertDialog.Builder(this)
                .setTitle("Home wallpaper")
                .setSingleChoiceItems(wallpaperNames, checked) { dialog, which ->
                    prefs.edit().putString(KEY_NTP_WALLPAPER, wallpaperKeys[which]).apply()
                    dialog.dismiss()
                    rebuildHome()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        body.addView(wallpaperRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

        body.addView(switchRow(
            "Auto-hide toolbar",
            "Hide the toolbar while you scroll down",
            prefs.getBoolean(KEY_AUTO_HIDE, true)
        ) { value ->
            prefs.edit().putBoolean(KEY_AUTO_HIDE, value).apply()
            if (!value) showToolbar()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        body.addView(switchRow(
            "Bottom navigation",
            "One-hand dock: back, forward, home, tabs and menu",
            prefs.getBoolean(KEY_BOTTOM_BAR, true)
        ) { value ->
            prefs.edit().putBoolean(KEY_BOTTOM_BAR, value).apply()
            applyBottomBarPreference()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })

        body.addView(sectionLabel("MOTION & MORE"))
        body.addView(switchRow(
            "Animations",
            "Springy toolbar, panels and tab cards",
            prefs.getBoolean(MotionKit.KEY_ANIMATIONS_ENABLED, true)
        ) { value ->
            prefs.edit().putBoolean(MotionKit.KEY_ANIMATIONS_ENABLED, value).apply()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        body.addView(switchRow(
            "Reduce motion",
            "Turns animations off",
            prefs.getBoolean(MotionKit.KEY_REDUCE_MOTION, false)
        ) { value ->
            prefs.edit().putBoolean(MotionKit.KEY_REDUCE_MOTION, value).apply()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        body.addView(switchRow(
            "Dynamic color",
            "Accent follows your wallpaper",
            prefs.getBoolean(DynamicColor.KEY_DYNAMIC_COLOR, false)
        ) { value ->
            prefs.edit().putBoolean(DynamicColor.KEY_DYNAMIC_COLOR, value).apply()
            recreate()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        body.addView(switchRow(
            "AMOLED black",
            "Pure black background in dark mode",
            prefs.getBoolean(DynamicColor.KEY_AMOLED_THEME, false)
        ) { value ->
            prefs.edit().putBoolean(DynamicColor.KEY_AMOLED_THEME, value).apply()
            recreate()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        body.addView(switchRow(
            "Haptics",
            "Small vibrations for taps and tab closes",
            prefs.getBoolean(Haptics.KEY_HAPTICS_ENABLED, true)
        ) { value ->
            prefs.edit().putBoolean(Haptics.KEY_HAPTICS_ENABLED, value).apply()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        body.addView(switchRow(
            "Splash screen",
            "Show the Uniq mark when the app starts",
            prefs.getBoolean(SplashScreen.KEY_SHOW_SPLASH, true)
        ) { value ->
            prefs.edit().putBoolean(SplashScreen.KEY_SHOW_SPLASH, value).apply()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        body.addView(switchRow(
            "HTTPS-only mode",
            "Upgrades pages to HTTPS where possible",
            HttpsOnly.isEnabled(this)
        ) { value ->
            HttpsOnly.setEnabled(this, value)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        body.addView(switchRow(
            "Wi-Fi-only downloads",
            "Downloads wait for Wi-Fi when on",
            DownloadScheduler.isWifiOnly(this)
        ) { value ->
            DownloadScheduler.setWifiOnly(this, value)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        body.addView(settingsRow(
            "Reader font",
            when (DynamicColor.readerFont(prefs)) {
                DynamicColor.ReaderFont.SERIF -> "Serif"
                DynamicColor.ReaderFont.SANS -> "Sans"
                DynamicColor.ReaderFont.MONO -> "Mono"
            }
        ) {
            val names = arrayOf("Serif", "Sans", "Mono")
            val fonts = arrayOf(
                DynamicColor.ReaderFont.SERIF,
                DynamicColor.ReaderFont.SANS,
                DynamicColor.ReaderFont.MONO
            )
            val checked = fonts.indexOf(DynamicColor.readerFont(prefs)).coerceAtLeast(0)
            AlertDialog.Builder(this)
                .setTitle("Reader font")
                .setSingleChoiceItems(names, checked) { dialog, which ->
                    DynamicColor.saveReaderFont(prefs, fonts[which])
                    dialog.dismiss()
                    hideOverlay(overlay)
                    showSettingsPanel()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        body.addView(settingsRow(
            "Reader line spacing",
            "${DynamicColor.readerLineSpacing(prefs)}×"
        ) {
            val labels = arrayOf("1.0×", "1.25×", "1.5×", "1.75×", "2.0×")
            val values = floatArrayOf(1.0f, 1.25f, 1.5f, 1.75f, 2.0f)
            val checked = values.indexOfFirst { it == DynamicColor.readerLineSpacing(prefs) }.coerceAtLeast(2)
            AlertDialog.Builder(this)
                .setTitle("Reader line spacing")
                .setSingleChoiceItems(labels, checked) { dialog, which ->
                    DynamicColor.saveReaderLineSpacing(prefs, values[which])
                    dialog.dismiss()
                    hideOverlay(overlay)
                    showSettingsPanel()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })

        body.addView(sectionLabel("BROWSER"))

        body.addView(settingsRow("Add to Home screen", "Pin this site to your Android home screen") {
            hideOverlay(overlay)
            promptAddToHome()
        })

        body.addView(settingsRow("Translate page", "Pick a language for this page") {
            hideOverlay(overlay)
            offerTranslation(tabs.getOrNull(activeTab)?.webView)
        })

        body.addView(settingsRow("New tab page", "Search engine, shortcuts and news") {
            hideOverlay(overlay)
            showNewTabPanel()
        })

        body.addView(settingsRow("Address bar", "Suggestions and search behavior") {
            hideOverlay(overlay)
            showAddressBarPanel()
        })

        body.addView(settingsRow("Add new tab shortcut", "Add a site tile to the new tab page") {
            hideOverlay(overlay)
            showHome()
            showShortcutEditor(null)
        })

        val currentUrl = tabs.getOrNull(activeTab)?.url.orEmpty()
        body.addView(settingsRow(
            if (pageSaved(KEY_BOOKMARKS, currentUrl)) "Remove bookmark" else "Bookmark this page",
            if (currentUrl.isBlank()) "Open a page to bookmark it" else displayUrl(currentUrl)
        ) {
            toggleSavedPage(KEY_BOOKMARKS, "bookmarks")
            hideOverlay(overlay)
        })

        body.addView(settingsRow(
            if (pageSaved(KEY_READING_LIST, currentUrl)) "Remove from reading list"
            else "Add to reading list",
            if (currentUrl.isBlank()) "Save a page to read later" else "Keep this page for later"
        ) {
            toggleSavedPage(KEY_READING_LIST, "reading list")
            hideOverlay(overlay)
        })

        val readingCount = liveSavedPages(KEY_READING_LIST).size
        body.addView(settingsRow(
            "Reading list",
            if (readingCount == 0) "Nothing saved for later"
            else "$readingCount saved for later"
        ) {
            hideOverlay(overlay)
            showSavedPanel(
                KEY_READING_LIST,
                "Reading list",
                "Add a page from Settings to read it later."
            )
        })

        val offlineCount = ReaderMode.load(prefs).size
        body.addView(settingsRow(
            "Offline reading",
            if (offlineCount == 0) "Save an article from Reader mode"
            else "$offlineCount article${if (offlineCount == 1) "" else "s"} saved"
        ) {
            hideOverlay(overlay)
            showOfflineArticlesPanel()
        })

        val savedGroupCount = loadSavedGroups().size
        body.addView(settingsRow(
            "Saved tab groups",
            if (savedGroupCount == 0) "Keep a tab group for later"
            else "$savedGroupCount saved"
        ) {
            hideOverlay(overlay)
            showSavedGroupsPanel()
        })

        body.addView(sectionLabel("PRIVACY"))
        body.addView(settingsRow(
            "App lock",
            when {
                appLockEnabled -> "Uniq asks for your fingerprint or device PIN"
                else -> "Protect Uniq, profiles and saved passwords"
            }
        ) {
            hideOverlay(overlay)
            showAppLockPanel()
        })
        body.addView(settingsRow("Passwords", passwordsDetail()) {
            hideOverlay(overlay)
            if (lockPasswords && !appLocked) {
                requestUnlockNow { showPasswordsPanel() }
            } else {
                showPasswordsPanel()
            }
        })
        body.addView(settingsRow("Site permissions", sitePermissionsDetail()) {
            hideOverlay(overlay)
            showSitePermissionsPanel()
        })
        body.addView(settingsRow("Safety check", "Check protections, permissions, and the engine") {
            hideOverlay(overlay)
            showSafetyCheckPanel()
        })
        body.addView(settingsRow("Clear browsing data", "Cached pages, cookies, history and recent searches") {
            hideOverlay(overlay)
            clearBrowsingData()
        })

        body.addView(sectionLabel("ABOUT"))
        body.addView(settingsRow("About Uniq", "Version and info about Uniq") { showAbout() })

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(bg)
        }
        scroll.addView(body)
        panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        scroll.setBackgroundColor(Color.TRANSPARENT)
        overlay.addView(panel, FrameLayout.LayoutParams(-1, -1).apply { topMargin = dp(14) })
        showOverlay(overlay)
    }

    // Lines the card's top-right corner up with the toolbar menu button, so the menu
    // opens exactly under the button the reader tapped.
    private fun anchorSidebarToMenu(overlay: View, panel: View) {
        val anchor = moreButton ?: return
        if (!anchor.isShown || overlay.width == 0 || panel.width == 0) return
        val button = IntArray(2)
        val origin = IntArray(2)
        anchor.getLocationOnScreen(button)
        overlay.getLocationOnScreen(origin)
        val cornerX = button[0] + anchor.width - origin[0]
        val cornerY = button[1] - origin[1]
        val params = panel.layoutParams as? FrameLayout.LayoutParams ?: return
        params.topMargin = cornerY
        params.rightMargin = (overlay.width - cornerX).coerceAtLeast(0)
        panel.layoutParams = params
        panel.pivotX = panel.width.toFloat()
        panel.pivotY = 0f
    }

    private fun themeName(mode: Int): String = when (mode) {
        THEME_LIGHT -> "Light"
        THEME_DARK -> "Dark"
        else -> "System default"
    }

    private fun dismissSidebar(overlay: View, panel: View) {
        hideOverlay(overlay)
    }

    // Round quick-action button for the menu card; dimmed when there is nothing to do.
    private fun circleAction(icon: Int, enabled: Boolean, action: () -> Unit): FrameLayout {
        val frame = FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            alpha = if (enabled) 1f else 0.35f
            background = circle(raised)
            attachPressFeedback(this)
            setOnClickListener {
                if (enabled) {
                    Haptics.toggle(this@BrowserActivity, prefs)
                    action()
                }
            }
        }
        frame.addView(ImageView(this).apply {
            setImageResource(icon)
            setColorFilter(fg)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(9), dp(9), dp(9), dp(9))
        }, FrameLayout.LayoutParams(-1, -1))
        return frame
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

    private fun loadHistory(): MutableList<HistoryEntry> =
        historyStore.load().map { HistoryEntry(it.title, it.url, it.time) }.toMutableList()

    private fun recordHistory(url: String, title: String) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return
        try {
            val label = title.ifBlank { Uri.parse(url).host ?: url }
            historyStore.record(url, label)
            sync?.schedulePush()
        } catch (_: Throwable) {
        }
    }

    private fun clearHistory() {
        historyStore.clear()
        // Tell sync the clear happened, and push the now-empty history so other
        // devices converge instead of this one silently re-downloading it.
        sync?.schedulePush()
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
            setPadding(dp(18), dp(14), dp(18), dp(14))
            background = rounded(ntpCard, dp(24))
            isClickable = true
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
        val locationRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(8), dp(8))
            background = rounded(surface, dp(14))
        }
        val locationLabels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        locationLabels.addView(TextView(this).apply {
            text = "Download location"
            textSize = 13f
            setTextColor(fg)
            typeface = Typeface.DEFAULT_BOLD
        })
        val locationValue = TextView(this).apply {
            text = downloadLocationLabel()
            textSize = 12f
            setTextColor(muted)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        downloadLocationView = locationValue
        locationLabels.addView(locationValue, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
        locationRow.addView(locationLabels, LinearLayout.LayoutParams(0, -2, 1f))
        locationRow.addView(TextView(this).apply {
            text = "Change"
            textSize = 13f
            setTextColor(accent)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            isClickable = true
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setOnClickListener { showDownloadLocationOptions() }
        })
        panel.addView(locationRow, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(6)
        })
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(TextView(this).apply {
            text = "Files are saved in public storage, so they stay on the device after Uniq is uninstalled."
            textSize = 11f
            setTextColor(muted)
            setPadding(dp(4), dp(6), dp(4), 0)
        })
        val sortRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(4), dp(8))
        }
        sortRow.addView(TextView(this).apply {
            text = "Sorted by ${downloadSortLabel()}"
            textSize = 12f
            setTextColor(muted)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        sortRow.addView(TextView(this).apply {
            text = "Sort"
            textSize = 12f
            setTextColor(accent)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(4), dp(4), dp(4))
            isClickable = true
            setOnClickListener {
                val options = arrayOf("Newest", "Name", "Size", "Status")
                val values = arrayOf("newest", "name", "size", "status")
                val checked = values.indexOf(downloadSort).coerceAtLeast(0)
                AlertDialog.Builder(this@BrowserActivity)
                    .setTitle("Sort downloads")
                    .setSingleChoiceItems(options, checked) { dialog, which ->
                        downloadSort = values[which]
                        prefs.edit().putString(KEY_DOWNLOAD_SORT, downloadSort).apply()
                        dialog.dismiss()
                        hideOverlay(overlay)
                        showDownloadsPanel()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        })
        panel.addView(sortRow, LinearLayout.LayoutParams(-1, -2))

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
        showOverlay(overlay)
    }

    private fun downloadLocationLabel(): String {
        val uri = downloadTreeUri() ?: return "Downloads"
        return try {
            val documentId = DocumentsContract.getTreeDocumentId(uri)
            val path = documentId.substringAfter(':', documentId).ifBlank { "Selected folder" }
            if (documentId.substringBefore(':').equals("primary", ignoreCase = true)) path
            else "SD card / $path"
        } catch (_: Throwable) {
            "Selected folder"
        }
    }

    private fun sortedDownloads(entries: List<DownloadInfo>): List<DownloadInfo> = when (downloadSort) {
        "name" -> entries.sortedBy { it.title.lowercase(Locale.ROOT) }
        "size" -> entries.sortedByDescending { it.size }
        "status" -> entries.sortedBy { it.status }
        else -> entries
    }

    private fun downloadSortLabel(): String = when (downloadSort) {
        "name" -> "Name"
        "size" -> "Size"
        "status" -> "Status"
        else -> "Newest"
    }

    private fun populateDownloads(overlay: View, list: LinearLayout) {
        if (activeOverlay !== overlay) return
        list.removeAllViews()
        val entries = sortedDownloads(loadDownloads())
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
            // Pause/resume, retry, share and open are one tap away for every download.
            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, 0)
            }
            fun addAction(label: String, action: () -> Unit) {
                actions.addView(TextView(this).apply {
                    text = label
                    textSize = 12f
                    setTextColor(accent)
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(dp(4), dp(6), dp(14), dp(6))
                    isClickable = true
                    setOnClickListener { action() }
                })
            }
            if (entry.status != DownloadManager.STATUS_SUCCESSFUL) {
                addAction(if (entry.status == DownloadManager.STATUS_PAUSED) "Resume" else "Pause") {
                    pauseOrResumeDownload(entry)
                }
            }
            if (entry.status == DownloadManager.STATUS_FAILED) {
                addAction("Retry") {
                    pauseOrResumeDownload(entry)
                }
            }
            if (entry.status == DownloadManager.STATUS_SUCCESSFUL) {
                addAction("Share") { shareDownload(entry) }
                addAction("Open") { openDownloaded(entry) }
            }
            row.addView(actions, LinearLayout.LayoutParams(-1, -2))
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
                if (entry.kind == "public") {
                    DownloadCenter.remove(this, entry.id)
                } else if (entry.id < 0L) {
                    entry.localUri?.let { try { DocumentsContract.deleteDocument(contentResolver, it) } catch (_: Throwable) {} }
                    forgetCustomDownload(entry.id)
                } else {
                    try {
                        (getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager)?.remove(entry.id)
                    } catch (_: Throwable) {
                    }
                    forgetDownload(entry.id)
                }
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
        if (mime == "application/pdf" && openPdfForEntry(entry)) return
        if (entry.kind == "public") {
            val intent = DownloadCenter.openIntent(this, entry.id)
            if (intent != null) {
                if (launchFileView(intent.data ?: Uri.EMPTY, mime)) return
                try {
                    startActivity(intent)
                    return
                } catch (_: Throwable) {
                }
            }
            Toast.makeText(this, "The downloaded file is no longer on the device", Toast.LENGTH_SHORT).show()
            return
        }
        if (entry.id < 0L) {
            val uri = entry.localUri
            if (uri == null || (!launchFileView(uri, mime) && !launchFileView(uri, "*/*"))) {
                Toast.makeText(this, "No installed app can open this file", Toast.LENGTH_SHORT).show()
            }
            return
        }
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
        val extension = entry.title.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "*/*"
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
        val web = tab.webView ?: return
        val url = tab.url
        if (url.isBlank()) {
            renderActiveTab()
            return
        }
        installPageRules(tab, url)
        web.reload()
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
                setRequestProperty("User-Agent", browserUserAgent)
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
        showOverlay(overlay)
    }

    private fun loadDownloads(): List<DownloadInfo> {
        val entries = loadCustomDownloads().toMutableList()
        DownloadCenter.entries(this).forEach { item ->
            val progress = when {
                item.total > 0L -> ((item.downloaded * 100L) / item.total).toInt().coerceIn(0, 100)
                item.status == DownloadManager.STATUS_SUCCESSFUL -> 100
                else -> 0
            }
            entries.add(
                DownloadInfo(
                    id = item.id,
                    title = item.name,
                    status = item.status,
                    progress = progress,
                    mimeType = item.mime,
                    localUri = null,
                    kind = "public",
                    size = item.total,
                    url = item.url
                )
            )
        }
        val ids = loadDownloadIds()
        if (ids.isEmpty()) return entries
        val manager = getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return entries
        val cursor: Cursor = try {
            manager.query(DownloadManager.Query().setFilterById(*ids.toLongArray()))
        } catch (_: Throwable) {
            return entries
        }
        val systemEntries = mutableListOf<DownloadInfo>()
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
                    systemEntries.add(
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
        return entries + systemEntries.sortedByDescending { it.id }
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
        setTextColor(accent)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        letterSpacing = 0.1f
        setPadding(dp(6), dp(18), 0, dp(6))
    }

    private fun settingsRow(label: String, detail: String? = null, action: () -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            minimumHeight = dp(48)
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            attachPressFeedback(this)
            setOnClickListener {
                Haptics.toggle(this@BrowserActivity, prefs)
                action()
            }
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
                tabs.forEach { it.webView?.clearHistory(); it.webView?.clearCache(true) }
                CookieManager.getInstance().removeAllCookies(null)
                CookieManager.getInstance().flush()
                clearHistory()
                prefs.edit().remove(KEY_RECENT_SEARCHES).apply()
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
        desktopSite = prefs.getBoolean(KEY_DESKTOP, false)
        readerTheme = prefs.getInt(ReaderMode.KEY_THEME, ReaderMode.THEME_LIGHT)
        readerTextSize = prefs.getInt(ReaderMode.KEY_SIZE, 18).coerceIn(12, 30)
        downloadSort = prefs.getString(KEY_DOWNLOAD_SORT, "newest") ?: "newest"
        appLockEnabled = prefs.getBoolean(AppLock.KEY_APP_LOCK, false)
        lockPasswords = prefs.getBoolean(AppLock.KEY_LOCK_PASSWORDS, false)
        shortcuts = loadShortcuts()
        userScripts = loadUserScripts()
        removeExampleUserScript()
    }

    private fun saveSession() {
        try {
            val list = JSONArray()
            val savable = tabs.withIndex().filter { !it.value.incognito }
            savable.forEach { entry ->
                list.put(
                    JSONObject()
                        .put("url", entry.value.url)
                        .put("title", entry.value.title)
                        .put("group", entry.value.group)
                        .put("lastActive", entry.value.lastActive)
                        .put("scroll", entry.value.scrollByUrl[entry.value.url] ?: 0)
                )
            }
            val activeIndex = savable.indexOfFirst { it.index == activeTab }.coerceAtLeast(0)
            prefs.edit()
                .putString(KEY_TABS, list.toString())
                .putInt(KEY_ACTIVE_TAB, activeIndex)
                .apply()
            sync?.schedulePush()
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
                val tab = BrowserTab(
                    title = title,
                    url = url,
                    group = entry.optString("group"),
                    lastActive = entry.optLong("lastActive", System.currentTimeMillis())
                )
                val scroll = entry.optInt("scroll", 0)
                if (scroll > 0 && url.isNotBlank()) tab.scrollByUrl[url] = scroll
                restored.add(tab)
            }
        } catch (_: Throwable) {
            return
        }
        if (restored.isEmpty()) return
        tabs.clear()
        tabs.addAll(restored)
        activeTab = prefs.getInt(KEY_ACTIVE_TAB, 0).coerceIn(0, tabs.lastIndex)
    }

    override fun onResume() {
        super.onResume()
        if (appLocked) showLockScreen()
        if (waitingForInstallPermission) {
            waitingForInstallPermission = false
            val apkFile = pendingUpdateInstallFile
            if (apkFile != null && (Build.VERSION.SDK_INT < 26 || packageManager.canRequestPackageInstalls())) {
                installUpdateApk(apkFile)
            } else if (apkFile != null) {
                forceUpdateStatus?.text = "Allow Uniq to install unknown apps in Android settings, then tap Update Now."
                forceUpdateStatus?.setTextColor(muted)
                forceUpdateStatus?.visibility = View.VISIBLE
            }
        }
        if (!standaloneMode) sync?.start()
        if (tabs.getOrNull(activeTab)?.url?.isBlank() == true) {
            updateHomeClock()
            startHomeClock()
        }
        updateBottomNav()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (handleGitHubOAuthCallback(intent)) return
        when (intent.getStringExtra(UniqWidgetProvider.EXTRA_LAUNCH_MODE)) {
            UniqWidgetProvider.MODE_NEW_TAB -> { addTab(); return }
            UniqWidgetProvider.MODE_INCOGNITO -> { addTab(incognito = true); return }
            UniqWidgetProvider.MODE_SEARCH -> { address.requestFocus(); showKeyboard(); return }
            UniqWidgetProvider.MODE_VOICE -> { startVoiceSearch(); return }
        }
        val url = intent.data?.toString().orEmpty()
        if (url.startsWith("http://") || url.startsWith("https://")) openInNewTab(url)
    }

    private fun isGitHubOAuthCallback(uri: Uri?): Boolean =
        uri?.scheme == "com.uniqbrowser" && uri.host == "oauth" && uri.path == "/callback"

    private fun handleGitHubOAuthCallback(intent: Intent): Boolean {
        val uri = intent.data ?: return false
        if (!isGitHubOAuthCallback(uri)) return false
        intent.data = null
        setIntent(intent)

        val manager = sync
        if (manager == null) {
            Toast.makeText(this, "Could not finish GitHub sign-in. Reopen Uniq and try again.",
                Toast.LENGTH_LONG).show()
            return true
        }
        manager.completeOAuthCallback(
            code = uri.getQueryParameter("code"),
            state = uri.getQueryParameter("state"),
            oauthError = uri.getQueryParameter("error"),
            onError = { message ->
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                refreshAccountPage()
            },
            onDone = {
                Toast.makeText(this, "Signed in to GitHub", Toast.LENGTH_SHORT).show()
                refreshAccountPage()
            }
        )
        return true
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !standaloneMode) sync?.onWindowFocused()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (playbackActive) {
            val web = tabs.getOrNull(activeTab)?.webView
            PictureInPictureHelper.enterOnUserLeaveHint(this, web, playbackActive)
        }
    }

    override fun onPause() {
        if (!standaloneMode) saveSession()
        if (appLockEnabled && !authenticating && !isChangingConfigurations) appLocked = true
        sync?.stop()
        stopHomeClock()
        super.onPause()
    }

    inner class PlaybackBridge {
        @JavascriptInterface
        fun setPlaying(playing: Boolean) {
            runOnUiThread { onPlaybackChanged(playing) }
        }
    }

    inner class DownloadBridge {
        @JavascriptInterface
        fun start(url: String?, name: String?) {
            if (url.isNullOrBlank()) return
            runOnUiThread { startDownload(url, null, null, null, name) }
        }
    }

    inner class ReaderBridge {
        @JavascriptInterface
        fun show(payload: String?) {
            val article = ReaderMode.parse(payload) ?: return
            runOnUiThread {
                if (!isFinishing) showReaderOverlay(article)
            }
        }
    }

    inner class TranslateBridge {
        @JavascriptInterface
        fun collect(payload: String?) {
            val raw = payload?.trim().orEmpty()
            if (raw.isEmpty()) return
            val texts = mutableListOf<String>()
            try {
                val array = JSONArray(raw)
                for (index in 0 until array.length()) {
                    val value = array.optString(index)
                    if (value.isNotBlank()) texts.add(value)
                }
            } catch (_: Throwable) {
                return
            }
            if (texts.isEmpty()) return
            runOnUiThread { translateCollected(texts) }
        }
    }

    inner class ChromeBridge {
        @JavascriptInterface
        fun onScrollDelta(delta: Double) {
            runOnUiThread { applyToolbarDelta(delta) }
        }

        @JavascriptInterface
        fun setImmersive(active: Boolean) {
            runOnUiThread { setPageImmersive(active) }
        }

        @JavascriptInterface
        fun downloadBlob(base64: String?, mime: String?, name: String?) {
            val data = base64.orEmpty().trim()
            if (data.isBlank()) return
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                saveBlobDownload(data, mime, name)
            }
        }

        @JavascriptInterface
        fun contextMenu(link: String?, text: String?, image: String?) {
            val linkValue = link.orEmpty().trim()
            val imageValue = image.orEmpty().trim()
            val textValue = text.orEmpty().trim()
            if (linkValue.isBlank() && imageValue.isBlank()) return
            runOnUiThread {
                if (!isFinishing) showLinkMenu(linkValue, textValue, imageValue)
            }
        }
    }

    private fun onPlaybackChanged(playing: Boolean) {
        if (playbackActive == playing) return
        playbackActive = playing
        if (playing) {
            ensureNotificationPermission()
        }
        PictureInPictureHelper.setBackgroundAudioEnabled(this, playing)
        // Tell the service the new state so its notification action flips
        // between Pause and Play.
        if (playing) {
            try {
                val intent = Intent(this, PlaybackService::class.java)
                    .putExtra(PlaybackService.EXTRA_PLAYING, true)
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent)
                else startService(intent)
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
            setPadding(0, dp(10), 0, dp(18))
        }
        val colors = if (darkMode) {
            intArrayOf(
                0xFFA8CCE0.toInt(), 0xFF8FC8BA.toInt(), 0xFFC4CED6.toInt(), 0xFFDBBE88.toInt()
            )
        } else {
            intArrayOf(
                0xFF24526A.toInt(), 0xFF32756F.toInt(), 0xFF536475.toInt(), 0xFF8B6429.toInt()
            )
        }
        val word = SpannableString("Uniq")
        for (index in 0 until word.length) {
            word.setSpan(
                ForegroundColorSpan(colors[index]), index, index + 1,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        header.addView(TextView(this).apply {
            text = word
            textSize = 46f
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
        }, LinearLayout.LayoutParams(-2, -2))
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

    private fun enterFullscreen(view: View, callback: WebChromeClient.CustomViewCallback?) {
        if (fullscreenHolder != null) {
            callback?.onCustomViewHidden()
            return
        }
        fullscreenCallback = callback
        resetTopControlsAnimation()
        scrollSequenceActive = false
        toolbarHidden = false
        topControlsOffset = 0f
        controlsBasePadding = 0
        controlsPermittedState = 0
        hideRefreshIndicator()
        topBar.visibility = View.GONE
        topBar.translationY = 0f
        pageArea.setPadding(0, 0, 0, 0)
        pageArea.getChildAt(0)?.translationY = 0f
        val holder = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            keepScreenOn = true
        }
        holder.addView(view, FrameLayout.LayoutParams(-1, -1))
        root.addView(holder, FrameLayout.LayoutParams(-1, -1))
        fullscreenHolder = holder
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
        if (fullscreenHolder == null) return
        val callback = fullscreenCallback
        fullscreenCallback = null
        cleanupFullscreen()
        try {
            callback?.onCustomViewHidden()
        } catch (_: Throwable) {
        }
    }

    private fun cleanupFullscreen() {
        val holder = fullscreenHolder ?: return
        fullscreenHolder = null
        fullscreenCallback = null
        try {
            root.removeView(holder)
        } catch (_: Throwable) {
        }
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        try {
            requestedOrientation = fullscreenOrientation
        } catch (_: Throwable) {
        }
        if (::topBar.isInitialized) {
            topBar.visibility = if (standaloneMode) View.GONE else View.VISIBLE
            topBar.translationY = 0f
            toolbarHidden = false
            topControlsOffset = 0f
            controlsBasePadding = topBarHeight
            controlsPermittedState = 0
            if (topBarHeight > 0) pageArea.setPadding(0, topBarHeight, 0, pageBottomPadding)
            pageArea.getChildAt(0)?.translationY = 0f
        }
        applySystemBars()
    }

    private fun iconButton(
        icon: Int,
        label: String? = null,
        bgColor: Int = 0,
        iconTint: Int = fg,
        action: () -> Unit
    ): FrameLayout {
        // No rectangular ripple: round icons get a scale press instead of a boxed ripple.
        val frame = FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            // Toolbar buttons are icon-only, so screen readers need the name spelled out.
            if (label != null) contentDescription = label
            if (bgColor != 0) {
                background = circle(bgColor)
                clipToOutline = true
            }
            attachPressFeedback(this)
            setOnClickListener {
                Haptics.toggle(this@BrowserActivity, prefs)
                action()
            }
        }
        frame.addView(ImageView(this).apply {
            setImageResource(icon)
            setColorFilter(iconTint)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }, FrameLayout.LayoutParams(dp(23), dp(23), Gravity.CENTER))
        return frame
    }

    // Press-and-hold scale feedback shared by buttons, cards and rows.
    private fun attachPressFeedback(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (MotionKit.animationsEnabled(this, prefs)) {
                        v.animate().cancel()
                        v.animate().scaleX(0.93f).scaleY(0.93f).setDuration(90L)
                            .setInterpolator(DecelerateInterpolator()).start()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().cancel()
                    if (MotionKit.animationsEnabled(this, prefs)) {
                        v.animate().scaleX(1f).scaleY(1f).setDuration(190L)
                            .setInterpolator(android.view.animation.OvershootInterpolator(2.2f)).start()
                    } else {
                        v.scaleX = 1f
                        v.scaleY = 1f
                    }
                }
            }
            false
        }
    }

    private fun tabCountBox(): GradientDrawable = GradientDrawable().apply {
        setColor(DynamicColor.tint(accent, 0.14f))
        cornerRadius = dp(12).toFloat()
        setStroke(dp(1), DynamicColor.tint(accent, 0.7f))
    }

    private fun glyphButton(label: String, action: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 22f
        setTextColor(fg)
        gravity = Gravity.CENTER
        background = circle(surface)
        isClickable = true
        isFocusable = true
        attachPressFeedback(this)
        setOnClickListener {
            Haptics.toggle(this@BrowserActivity, prefs)
            action()
        }
    }

    private fun rounded(color: Int, radius: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius.toFloat()
    }

    private fun roundedStroke(
        color: Int,
        radius: Int,
        strokeColor: Int,
        strokeWidth: Int = 1
    ): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius.toFloat()
        setStroke(strokeWidth, strokeColor)
    }

    private fun circle(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    private fun blend(base: Int, mix: Int, amount: Float): Int {
        val a = amount.coerceIn(0f, 1f)
        return Color.rgb(
            (Color.red(base) * (1f - a) + Color.red(mix) * a).toInt(),
            (Color.green(base) * (1f - a) + Color.green(mix) * a).toInt(),
            (Color.blue(base) * (1f - a) + Color.blue(mix) * a).toInt()
        )
    }

    // Frosted toolbar surface: a soft top-to-bottom gradient over the theme background.
    private fun toolbarBackground(home: Boolean): Drawable {
        val base = if (home) ntpBg else bg
        val top = if (darkMode) blend(base, Color.WHITE, 0.04f) else blend(base, Color.WHITE, 0.5f)
        return GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(top, base)).apply {
            setStroke(dp(1), DynamicColor.tint(divider, 0.85f))
        }
    }

    // Rounded address bar with a subtle top highlight and a thin accent-tinted rim.
    private fun omniboxBackground(fill: Int, stroke: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            orientation = GradientDrawable.Orientation.TOP_BOTTOM
            colors = intArrayOf(
                blend(fill, Color.WHITE, if (darkMode) 0.05f else 0.35f),
                fill
            )
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1), stroke)
        }

    private fun sheetHandle(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(0, dp(6), 0, dp(10))
        addView(View(this@BrowserActivity).apply {
            background = rounded(muted, dp(2))
            alpha = 0.4f
        }, LinearLayout.LayoutParams(dp(40), dp(4)))
    }

    // ---- Bottom navigation dock ---------------------------------------------

    private fun buildBottomBar() {
        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(5), dp(6), dp(5))
            background = roundedStroke(
                if (darkMode) Color.argb(238, 21, 27, 38) else Color.argb(244, 255, 255, 255),
                dp(30), divider, dp(1)
            )
            elevation = dp(12).toFloat()
        }
        val backItem = bottomNavItem(R.drawable.ic_arrow_back, "Back") {
            val web = tabs.getOrNull(activeTab)?.webView
            if (web?.canGoBack() == true) goBack() else showHome()
        }
        bottomBackButton = backItem
        val forwardItem = bottomNavItem(R.drawable.ic_arrow_forward, "Forward") {
            val web = tabs.getOrNull(activeTab)?.webView
            if (web != null && web.canGoForward()) web.goForward()
        }
        bottomForwardButton = forwardItem
        bottomBar.addView(backItem, LinearLayout.LayoutParams(dp(50), dp(50)))
        bottomBar.addView(forwardItem, LinearLayout.LayoutParams(dp(50), dp(50)))
        bottomBar.addView(
            bottomNavItem(R.drawable.ic_home, "Home") { showHome() },
            LinearLayout.LayoutParams(dp(50), dp(50))
        )
        val tabsSlot = FrameLayout(this)
        tabsSlot.addView(
            bottomNavItem(R.drawable.ic_tabs, "Tabs") { showTabSwitcher() },
            FrameLayout.LayoutParams(-1, -1)
        )
        val badge = TextView(this).apply {
            text = tabs.size.toString()
            textSize = 9.5f
            setTextColor(onAccent)
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            background = circle(accent)
            visibility = View.GONE
        }
        bottomTabsButton = badge
        tabsSlot.addView(
            badge,
            FrameLayout.LayoutParams(dp(18), dp(18), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(5)
                rightMargin = dp(5)
            }
        )
        bottomBar.addView(tabsSlot, LinearLayout.LayoutParams(dp(50), dp(50)))
        bottomBar.addView(
            bottomNavItem(R.drawable.ic_more_vert, "Menu") { showSidebar() },
            LinearLayout.LayoutParams(dp(50), dp(50))
        )
        updateBottomNav()
    }

    private fun bottomNavItem(icon: Int, label: String, action: () -> Unit): FrameLayout {
        val frame = FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            contentDescription = label
            background = circle(if (darkMode) Color.rgb(31, 39, 54) else Color.rgb(241, 244, 250))
            attachPressFeedback(this)
            setOnClickListener {
                Haptics.toggle(this@BrowserActivity, prefs)
                action()
            }
        }
        frame.addView(ImageView(this).apply {
            setImageResource(icon)
            setColorFilter(fg)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }, FrameLayout.LayoutParams(dp(21), dp(21), Gravity.CENTER))
        return frame
    }

    private fun updateBottomNav() {
        if (!::bottomBar.isInitialized) return
        val onHome = tabs.getOrNull(activeTab)?.url?.isBlank() == true
        val web = tabs.getOrNull(activeTab)?.webView
        bottomBackButton?.alpha = if (onHome) 0.5f else 1f
        bottomForwardButton?.alpha = if (!onHome && web?.canGoForward() == true) 1f else 0.42f
        bottomTabsButton?.apply {
            text = tabs.size.toString()
            visibility = if (tabs.size > 1) View.VISIBLE else View.GONE
        }
    }

    private fun applyBottomBarPreference() {
        if (!::bottomBar.isInitialized) return
        val show = !standaloneMode && prefs.getBoolean(KEY_BOTTOM_BAR, true)
        bottomBar.visibility = if (show) View.VISIBLE else View.GONE
        pageBottomPadding = if (show) dp(72) else 0
        settleChrome()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (forceUpdateOverlay != null) return
        if (accountPageView != null) {
            closeAccountPage()
            return
        }
        if (fullscreenHolder != null) {
            exitFullscreen()
            return
        }
        if (standaloneMode) {
            val tab = tabs.getOrNull(activeTab)
            val web = tab?.webView
            if (tab != null && web?.canGoBack() == true) {
                rememberScroll(tab, web.scrollY)
                web.goBack()
            } else {
                finish()
            }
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
        val web = tabs.getOrNull(activeTab)?.webView
        when {
            web?.canGoBack() == true -> goBack()
            tabs.size > 1 -> closeTab(activeTab)
            else -> showHome()
        }
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= 33) {
            forceUpdateBackCallback?.let {
                onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it)
            }
        }
        forceUpdateBackCallback = null
        pendingFileChooser?.onReceiveValue(null)
        pendingFileChooser = null
        if (!standaloneMode) saveSession()
        sync?.stop()
        playbackActive = false
        try {
            stopService(Intent(this, PlaybackService::class.java))
        } catch (_: Throwable) {
        }
        tabs.forEach { tab ->
            tab.startScript?.remove()
            tab.webView?.stopLoading()
            tab.webView?.destroy()
        }
        PlaybackControls.unregister(this, mediaControlReceiver)
        mediaControlReceiver = null
        stopHomeClock()
        homeClockHandler.removeCallbacksAndMessages(null)
        uiScope.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------- profiles and sync

    private fun createSyncListener(): BrowserSyncManager.Listener =
        object : BrowserSyncManager.Listener {
            override fun onSyncStateChanged() {
                runOnUiThread {
                    renderAvatar()
                    syncStatusView?.text = sync?.stateText() ?: "Not signed in"
                }
            }

            override fun onRemoteApplied(received: List<ReceivedTab>) {
                runOnUiThread {
                    if (received.isNotEmpty()) {
                        received.forEach { tab -> openInNewTab(tab.url) }
                        val message = if (received.size == 1) {
                            "Tab received from " + received[0].from
                        } else {
                            received.size.toString() + " tabs received"
                        }
                        Toast.makeText(this@BrowserActivity, message, Toast.LENGTH_SHORT).show()
                    }
                    if (themeMode != prefs.getInt(KEY_THEME, THEME_SYSTEM)) {
                        recreate()
                        return@runOnUiThread
                    }
                    renderAvatar()
                    if (received.isNotEmpty()) {
                        val current = tabs.getOrNull(activeTab)
                        if (current != null && current.url.isBlank()) renderActiveTab()
                    }
                }
            }

            override fun onAccountChanged() {
                runOnUiThread {
                    avatarBitmap = null
                    renderAvatar()
                    sync?.avatarUrl()?.takeIf { it.isNotBlank() }?.let { loadAvatar(it) }
                    refreshAccountPage()
                }
            }

            override fun onDeviceRevoked() {
                runOnUiThread {
                    avatarBitmap = null
                    renderAvatar()
                    refreshAccountPage()
                    Toast.makeText(
                        this@BrowserActivity,
                        "This device was removed from sync",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

    private fun loadAvatar(url: String) {
        if (url.isBlank()) return
        thread(name = "uniq-avatar") {
            val bitmap = try {
                val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 8000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", browserUserAgent)
                }
                val bytes = connection.inputStream.use { it.readBytes() }
                try {
                    connection.disconnect()
                } catch (_: Throwable) {
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            } catch (_: Throwable) {
                null
            }
            if (bitmap == null) return@thread
            runOnUiThread {
                avatarBitmap = circularBitmap(bitmap)
                renderAvatar()
            }
        }
    }

    private fun renderAvatar() {
        val button = avatarButton ?: return
        button.removeAllViews()
        val manager = sync
        val bitmap = avatarBitmap
        val signedIn = manager != null && manager.isSignedIn()
        if (signedIn && bitmap != null) {
            button.addView(ImageView(this).apply {
                setImageBitmap(bitmap)
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = circle(surface)
                clipToOutline = true
            }, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER))
            return
        }
        if (signedIn && manager != null) {
            val initial = (manager.accountName().ifBlank { manager.accountLogin() })
                .trim().firstOrNull()?.uppercaseChar()?.toString() ?: "U"
            button.addView(TextView(this).apply {
                text = initial
                textSize = 13f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                typeface = Typeface.DEFAULT_BOLD
                background = circle(accent)
            }, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER))
            return
        }
        button.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_person)
            setColorFilter(fg)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
    }

    private fun buildAvatarView(size: Int): View {
        val frame = FrameLayout(this).apply { background = circle(surface) }
        val bitmap = avatarBitmap
        if (bitmap != null) {
            frame.addView(ImageView(this).apply {
                setImageBitmap(bitmap)
                scaleType = ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
            }, FrameLayout.LayoutParams(-1, -1))
        } else {
            frame.addView(ImageView(this).apply {
                setImageResource(R.drawable.ic_person)
                setColorFilter(muted)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp(6), dp(6), dp(6), dp(6))
            }, FrameLayout.LayoutParams(-1, -1))
        }
        return frame
    }

    // The account and sign-in screens are full windows of their own: they draw their own
    // headers, so the browser toolbar must not sit above them.
    private fun showFullScreenPage(page: View) {
        resetTopControlsAnimation()
        scrollSequenceActive = false
        toolbarHidden = false
        topControlsOffset = 0f
        controlsBasePadding = 0
        controlsPermittedState = 0
        topBar.translationY = 0f
        topBar.visibility = View.GONE
        window.statusBarColor = bg
        if (::root.isInitialized) root.setBackgroundColor(bg)
        if (::contentArea.isInitialized) contentArea.setBackgroundColor(bg)
        pageArea.removeAllViews()
        pageArea.setPadding(0, 0, 0, 0)
        pageArea.addView(page, FrameLayout.LayoutParams(-1, -1))
        // Ease the full-window page in instead of flashing a new screen.
        if (MotionKit.animationsEnabled(this, prefs)) {
            page.alpha = 0f
            page.translationX = dp(22).toFloat()
            page.animate()
                .alpha(1f)
                .translationX(0f)
                .setDuration(200L)
                .setInterpolator(DecelerateInterpolator(1.5f))
                .start()
        }
    }

    private fun openAccountPage() {
        hideSuggestions()
        hideKeyboard()
        if (::address.isInitialized) address.clearFocus()
        val page = buildAccountPage()
        accountPageView = page
        showFullScreenPage(page)
    }

    private fun refreshAccountPage() {
        if (accountPageView != null) openAccountPage()
    }

    private fun closeAccountPage() {
        val page = accountPageView ?: return
        if (MotionKit.animationsEnabled(this, prefs) && page.isAttachedToWindow) {
            // Let the page leave first. Bringing the toolbar back before this animation
            // ends drew it on top of the page while the page's padding was already restored,
            // which is the jump that was visible when closing.
            page.animate().cancel()
            page.animate()
                .alpha(0f)
                .translationX(dp(18).toFloat())
                .setDuration(140L)
                .setInterpolator(AccelerateInterpolator(1.6f))
                .withEndAction { restorePageChrome() }
                .start()
            return
        }
        restorePageChrome()
    }

    // Closing the account page swaps a full-window page for the browser and its toolbar in
    // one frame, then fades that frame in, so nothing is seen sliding under a toolbar that
    // was not there a moment ago.
    private fun restorePageChrome() {
        val page = accountPageView
        accountPageView = null
        if (page != null && page.parent === pageArea) pageArea.removeView(page)
        topBar.visibility = if (standaloneMode) View.GONE else View.VISIBLE
        topBar.translationY = 0f
        toolbarHidden = false
        controlsPermittedState = 0
        settleChrome()
        renderActiveTab()
        if (!standaloneMode && MotionKit.animationsEnabled(this, prefs)) {
            pageArea.alpha = 0f
            pageArea.animate().alpha(1f).setDuration(150L).start()
            topBar.alpha = 0f
            topBar.animate().alpha(1f).setDuration(150L).start()
        }
    }

    private fun buildAccountPage(): View {
        val manager = sync
        val signedIn = manager != null && manager.isSignedIn()
        val scroll = ScrollView(this).apply { setBackgroundColor(bg) }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(28))
            setBackgroundColor(bg)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            iconButton(R.drawable.ic_arrow_back) { closeAccountPage() },
            LinearLayout.LayoutParams(dp(40), dp(40))
        )
        header.addView(TextView(this).apply {
            text = "Account"
            textSize = 22f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(8), 0, 0, 0)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        column.addView(header, LinearLayout.LayoutParams(-1, -2))

        val identity = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = rounded(surface, dp(20))
        }
        identity.addView(
            buildAvatarView(dp(56)),
            LinearLayout.LayoutParams(dp(56), dp(56)).apply { rightMargin = dp(14) }
        )
        val labels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        labels.addView(TextView(this).apply {
            text = if (signedIn && manager != null) {
                manager.accountName().ifBlank { manager.accountLogin() }
            } else "Guest"
            textSize = 18f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(-1, -2))
        labels.addView(TextView(this).apply {
            text = if (signedIn && manager != null) "@" + manager.accountLogin()
            else "Local profile \u00b7 nothing is uploaded"
            textSize = 13f
            setTextColor(muted)
            setPadding(0, dp(3), 0, 0)
        }, LinearLayout.LayoutParams(-1, -2))
        if (signedIn && manager != null) {
            labels.addView(TextView(this).apply {
                text = manager.stateText() + " \u00b7 " + manager.lastSyncedLabel()
                textSize = 12f
                setTextColor(
                    if (manager.lastError().isNotBlank()) Color.rgb(217, 48, 37) else accent
                )
                setPadding(0, dp(4), 0, 0)
            }, LinearLayout.LayoutParams(-1, -2))
        }
        identity.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
        column.addView(identity, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        val slot = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(slot, LinearLayout.LayoutParams(-1, -2))

        if (manager == null) {
            column.addView(bodyText("Sync is not available in this profile."))
        } else if (!signedIn) {
            column.addView(sectionLabel("SYNC"))
            column.addView(bodyText(
                "Sign in with GitHub to sync bookmarks, history, open tabs, settings and an " +
                    "encrypted password vault through a private Gist. No GitHub password is " +
                    "ever typed into Uniq."
            ))
            column.addView(actionButton("Sign in with GitHub") {
                startGitHubOAuthSignIn(slot)
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        }

        if (signedIn && manager != null) {
            column.addView(sectionLabel("SYNC"))
            column.addView(settingsRow(
                "Manage sync",
                "Sync status, categories and Sync now"
            ) {
                showManageSyncPanel()
            })
            column.addView(settingsRow("Turn off sync", "Keep this profile's local data") {
                confirmSignOut()
            })
        }

        column.addView(sectionLabel("PROFILE"))
        if (signedIn && manager != null) {
            column.addView(profileRow("Online", "@" + manager.accountLogin() + " \u00b7 synced"))
            column.addView(bodyText("Uniq keeps one Guest and one Online profile. Turning sync off returns this profile to Guest."))
        } else {
            column.addView(profileRow("Guest", "Local browsing, nothing uploaded"))
            column.addView(bodyText("Uniq keeps one Guest and one Online profile. Signing in turns this profile into the Online one."))
        }

        column.addView(settingsRow("Passwords & Autofill", "Saved logins and autofill") {
            showPasswordsPanel()
        })
        column.addView(settingsRow("Devices", "Synced devices and their tabs") {
            showDevicesPanel()
        })

        scroll.addView(column)
        return scroll
    }

    private fun profileRow(title: String, detail: String): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        row.addView(TextView(this).apply {
            text = title.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "G"
            textSize = 14f
            setTextColor(fg)
            gravity = Gravity.CENTER
            background = circle(surface)
        }, LinearLayout.LayoutParams(dp(36), dp(36)).apply { rightMargin = dp(12) })
        val labels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        labels.addView(TextView(this).apply {
            text = title
            textSize = 15f
            setTextColor(fg)
        })
        labels.addView(TextView(this).apply {
            text = detail
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(2), 0, 0)
        })
        row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(TextView(this).apply {
            text = "\u2713"
            textSize = 15f
            setTextColor(accent)
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(dp(24), -2))
        return row
    }

    private fun startGitHubOAuthSignIn(slot: LinearLayout? = null) {
        val manager = sync ?: return
        try {
            val authorizationUrl = manager.beginOAuthFlow()
            slot?.removeAllViews()
            slot?.addView(bodyText("Continue in GitHub and approve Uniq. You will return here when done."))
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(authorizationUrl)))
        } catch (t: Throwable) {
            manager.cancelOAuthFlow()
            val message = t.message ?: "Could not open GitHub sign-in."
            if (slot != null) {
                slot.removeAllViews()
                slot.addView(TextView(this).apply {
                    text = message
                    textSize = 13f
                    setTextColor(Color.rgb(217, 48, 37))
                    setPadding(dp(4), dp(8), dp(4), dp(8))
                })
                slot.addView(actionButton("Try again") { startGitHubOAuthSignIn(slot) },
                    LinearLayout.LayoutParams(-1, -2))
            } else {
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showProfilePopover() {
        val manager = sync
        val overlay = FrameLayout(this).apply { setBackgroundColor(scrim) }
        overlay.setOnClickListener { hideOverlay(overlay) }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(16), dp(16), dp(16), dp(10))
            background = rounded(bg, dp(18))
            elevation = dp(10).toFloat()
            isClickable = true
        }
        val width = minOf(dp(330), (resources.displayMetrics.widthPixels * 0.92f).toInt())

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            buildAvatarView(dp(44)),
            LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(12) }
        )
        val identity = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val profile = ProfileStore.active(this)
        val signedIn = manager != null && manager.isSignedIn()
        val accountName = if (signedIn && manager != null) {
            manager.accountName().ifBlank { manager.accountLogin() }
        } else ""
        identity.addView(TextView(this).apply {
            text = if (signedIn) accountName.ifBlank { "GitHub user" }
            else profile?.displayName ?: "Guest"
            textSize = 16f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(-1, -2))
        identity.addView(TextView(this).apply {
            text = if (signedIn && manager != null) "@" + manager.accountLogin()
            else "Not signed in"
            textSize = 12f
            setTextColor(muted)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(-1, -2))
        val status = TextView(this).apply {
            text = manager?.stateText() ?: "Not signed in"
            textSize = 11f
            setTextColor(
                if (!manager?.lastError().isNullOrBlank()) Color.rgb(217, 48, 37) else accent
            )
            setPadding(0, dp(3), 0, 0)
        }
        syncStatusView = status
        identity.addView(status, LinearLayout.LayoutParams(-1, -2))
        header.addView(identity, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(
            glyphButton("\u2715") { hideOverlay(overlay) },
            LinearLayout.LayoutParams(dp(36), dp(36))
        )
        card.addView(header, LinearLayout.LayoutParams(-1, -2))


        card.addView(sectionLabel("OTHER PROFILES"))
        ProfileStore.profiles(this).forEach { other ->
            val active = other.id == ProfileStore.activeId(this)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                isClickable = true
                setOnClickListener {
                    if (other.id == ProfileStore.activeId(this@BrowserActivity)) {
                        hideOverlay(overlay)
                    } else {
                        ProfileStore.setActive(this@BrowserActivity, other.id)
                        hideOverlay(overlay)
                        recreate()
                    }
                }
            }
            row.addView(TextView(this).apply {
                text = other.displayName.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "G"
                textSize = 13f
                setTextColor(fg)
                gravity = Gravity.CENTER
                background = circle(surface)
            }, LinearLayout.LayoutParams(dp(28), dp(28)).apply { rightMargin = dp(10) })
            val labels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            labels.addView(TextView(this).apply {
                text = other.displayName
                textSize = 14f
                setTextColor(fg)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            })
            labels.addView(TextView(this).apply {
                text = if (other.signedIn) "@" + other.login else "Local profile"
                textSize = 11f
                setTextColor(muted)
                setPadding(0, dp(2), 0, 0)
            })
            row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
            if (active) {
                row.addView(TextView(this).apply {
                    text = "\u2713"
                    textSize = 14f
                    setTextColor(accent)
                    gravity = Gravity.CENTER
                }, LinearLayout.LayoutParams(dp(24), -2))
            }
            card.addView(row, LinearLayout.LayoutParams(-1, -2))
        }
        card.addView(settingsRow("+ Add Profile", "A separate browser with its own data") {
            ProfileStore.add(
                this,
                "Profile " + (ProfileStore.profiles(this).size + 1)
            )
            hideOverlay(overlay)
            recreate()
        })

        val scroll = ScrollView(this).apply { addView(card) }
        overlay.addView(
            scroll,
            FrameLayout.LayoutParams(width, -2, Gravity.TOP or Gravity.END).apply {
                topMargin = (if (topBarHeight > 0) topBarHeight else dp(56)) - dp(4)
                rightMargin = dp(10)
            }
        )
        showOverlay(overlay)
    }

    private fun confirmSignOut() {
        AlertDialog.Builder(this)
            .setTitle("Turn off sync?")
            .setMessage(
                "GitHub sync stops for this profile and this device is removed from your " +
                    "synced device list. Bookmarks, history, and passwords already on this " +
                    "device stay where they are."
            )
            .setPositiveButton("Turn off") { _, _ ->
                sync?.signOut()
                avatarBitmap = null
                renderAvatar()
                refreshAccountPage()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun actionButton(label: String, action: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 14f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(16), dp(12), dp(16), dp(12))
        background = rounded(accent, dp(14))
        isClickable = true
        setOnClickListener { action() }
    }

    private fun bodyText(value: String): TextView = TextView(this).apply {
        text = value
        textSize = 13f
        setTextColor(muted)
        setPadding(dp(4), dp(6), dp(4), dp(6))
    }

    private fun switchRow(
        title: String,
        detail: String,
        checked: Boolean,
        enabled: Boolean = true,
        onChange: (Boolean) -> Unit
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(8), dp(10))
            background = rounded(surface, dp(16))
        }
        val labels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        labels.addView(TextView(this).apply {
            text = title
            textSize = 15f
            setTextColor(fg)
        })
        labels.addView(TextView(this).apply {
            text = detail
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(3), 0, 0)
        })
        row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(Switch(this).apply {
            isChecked = checked
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.45f
            setOnCheckedChangeListener { _, value -> onChange(value) }
        })
        return row
    }

    private fun showSignInIntro() {
        val overlay = FrameLayout(this).apply { setBackgroundColor(scrim) }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(20), dp(18), dp(20), dp(20))
        }
        overlay.setOnClickListener { hideOverlay(overlay) }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "Turn on sync"
            textSize = 20f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(
            glyphButton("\u2715") { hideOverlay(overlay) },
            LinearLayout.LayoutParams(dp(40), dp(40))
        )
        panel.addView(header, LinearLayout.LayoutParams(-1, -2))
        panel.addView(bodyText(
            "Uniq signs in with GitHub and asks only for the gist scope. Your data lives in a " +
                "private GitHub Gist that only your account can open."
        ))
        panel.addView(bodyText(
            "Passwords are encrypted on this device before they are uploaded, so GitHub only " +
                "ever stores ciphertext. Signing in with GitHub is the only step."
        ))
        panel.addView(bodyText(
            "GitHub opens in your browser so you can sign in and approve Uniq, then returns you " +
                "to the app. Your GitHub password is never entered into Uniq."
        ))
        panel.addView(actionButton("Sign in with GitHub") {
            hideOverlay(overlay)
            startGitHubOAuthSignIn()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
        panel.addView(TextView(this).apply {
            text = "Sign in with a code"
            textSize = 13f
            setTextColor(accent)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(14), dp(8), dp(4))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                hideOverlay(overlay)
                startDeviceSignIn()
            }
        }, LinearLayout.LayoutParams(-1, -2))
        overlay.addView(panel, FrameLayout.LayoutParams(-1, -1))
        showOverlay(overlay)
    }

    // Device-code sign-in: Uniq shows a short code, GitHub approves it in any browser, and the
    // app polls for the token. No browser handoff, no exchange service.
    private fun startDeviceSignIn() {
        val manager = sync ?: return
        val overlay = FrameLayout(this).apply { setBackgroundColor(scrim) }
        // A tap outside must not abandon a pending approval, so the overlay swallows it.
        overlay.setOnClickListener { }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(20), dp(18), dp(20), dp(20))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "Sign in with a code"
            textSize = 20f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(
            glyphButton("\u2715") {
                manager.cancelDeviceSignIn()
                hideOverlay(overlay)
            },
            LinearLayout.LayoutParams(dp(40), dp(40))
        )
        panel.addView(header, LinearLayout.LayoutParams(-1, -2))
        panel.addView(bodyText("Uniq is asking GitHub for a one-time code\u2026"))
        val codeView = TextView(this).apply {
            text = "\u2026"
            textSize = 24f
            setTextColor(fg)
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.18f
            gravity = Gravity.CENTER
            setPadding(0, dp(20), 0, dp(20))
            setTextIsSelectable(true)
        }
        panel.addView(codeView, LinearLayout.LayoutParams(-1, -2))
        var shownCode = ""
        panel.addView(actionButton("Copy code") {
            if (shownCode.isNotBlank()) copyToClipboard("GitHub code", shownCode)
        }, LinearLayout.LayoutParams(-1, -2))
        panel.addView(settingsRow(
            "Open github.com/login/device",
            "Paste the code there and approve Uniq"
        ) {
            // Carrying the code over is the whole point of the row, so copy it and get out of
            // the way of the page the code has to be typed into.
            if (shownCode.isNotBlank()) copyToClipboard("GitHub code", shownCode)
            hideOverlay(overlay)
            openInNewTab(GitHubClient.DEVICE_VERIFICATION_URI)
        })
        panel.addView(settingsRow("Cancel", null) {
            manager.cancelDeviceSignIn()
            hideOverlay(overlay)
        })
        overlay.addView(panel, FrameLayout.LayoutParams(-1, -1))
        showOverlay(overlay)
        manager.beginDeviceSignIn(
            onCode = { code ->
                shownCode = code.userCode
                codeView.text = code.userCode
            },
            onDone = {
                hideOverlay(overlay)
                avatarBitmap = null
                renderAvatar()
                refreshAccountPage()
                Toast.makeText(this, "Sync is on", Toast.LENGTH_SHORT).show()
            },
            onError = { message ->
                hideOverlay(overlay)
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            }
        )
    }

    private fun showManageSyncPanel() {
        val manager = sync ?: return
        if (!manager.isSignedIn()) {
            showSignInIntro()
            return
        }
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
            text = "Sync"
            textSize = 20f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(
            glyphButton("\u2715") { hideOverlay(overlay) },
            LinearLayout.LayoutParams(dp(40), dp(40))
        )
        panel.addView(header, LinearLayout.LayoutParams(-1, -2))

        val account = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(10))
        }
        account.addView(
            buildAvatarView(dp(40)),
            LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(12) }
        )
        val identity = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        identity.addView(TextView(this).apply {
            text = manager.accountName().ifBlank { manager.accountLogin() }
            textSize = 15f
            setTextColor(fg)
        })
        identity.addView(TextView(this).apply {
            text = "@" + manager.accountLogin() + "  \u00b7  " + manager.stateText()
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(3), 0, 0)
        })
        identity.addView(TextView(this).apply {
            text = "Last synced " + manager.lastSyncedLabel()
            textSize = 11f
            setTextColor(muted)
            setPadding(0, dp(2), 0, 0)
        })
        account.addView(identity, LinearLayout.LayoutParams(0, -2, 1f))
        panel.addView(account, LinearLayout.LayoutParams(-1, -2))

        // Signing in with GitHub is the whole setup: the sync key lives with the account, so
        // there is no passphrase to choose, remember or type again.
        panel.addView(TextView(this).apply {
            text = "Signed in with GitHub — bookmarks, history, tabs, passwords and settings " +
                "sync through your private gist. Nothing else to set up."
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(2), 0, dp(6))
        }, LinearLayout.LayoutParams(-1, -2))

        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(switchRow(
            "Sync everything",
            "Master switch for every category below",
            manager.syncEverything()
        ) { enabled ->
            manager.setSyncEverything(enabled)
            hideOverlay(overlay)
            showManageSyncPanel()
        }, LinearLayout.LayoutParams(-1, -2))

        val categories = listOf(
            Triple(BrowserSyncManager.CAT_BOOKMARKS, "Bookmarks", "Saved pages, including deletions"),
            Triple(BrowserSyncManager.CAT_HISTORY, "History", "Your latest 1,000 pages"),
            Triple(BrowserSyncManager.CAT_TABS, "Open tabs", "Tabs on your other devices"),
            Triple(
                BrowserSyncManager.CAT_PASSWORDS,
                "Passwords & Autofill",
                "Included in your encrypted sync file"
            ),
            Triple(BrowserSyncManager.CAT_SETTINGS, "Settings", "Theme, search engine, ad blocking")
        )
        categories.forEach { entry ->
            val key = entry.first
            val active = manager.syncEverything()
            body.addView(switchRow(
                entry.second,
                entry.third,
                manager.categoryEnabled(key),
                active
            ) { value ->
                manager.setCategoryEnabled(key, value)
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        }

        body.addView(settingsRow("Sync now", "Last synced " + manager.lastSyncedLabel()) {
            manager.syncNow()
            SyncWorker.enqueueNow(this)
            hideOverlay(overlay)
            Toast.makeText(this, "Sync started", Toast.LENGTH_SHORT).show()
        })
        if (manager.gistUrl().isNotBlank()) {
            body.addView(settingsRow("View the sync gist on GitHub", "Private to your account") {
                hideOverlay(overlay)
                openInNewTab(manager.gistUrl())
            })
        }
        val errorText = manager.lastError()
        if (errorText.isNotBlank()) {
            body.addView(TextView(this).apply {
                text = errorText
                textSize = 12f
                setTextColor(Color.rgb(217, 48, 37))
                setPadding(dp(4), dp(10), dp(4), 0)
            })
        }
        body.addView(settingsRow("Sync health", "Uploads, devices and the last sync") {
            hideOverlay(overlay)
            showSyncHealthPanel()
        })
        body.addView(settingsRow("Turn off sync", "Keeps local data in this profile") {
            hideOverlay(overlay)
            confirmSignOut()
        })

        val scroll = ScrollView(this).apply { setBackgroundColor(bg) }
        scroll.addView(body)
        panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        overlay.addView(panel, FrameLayout.LayoutParams(-1, -1))
        showOverlay(overlay)
    }

    // Called after the engine is ready; all network work runs on a background thread.
    private fun maybeCheckFilterUpdates() {
        if (!FilterUpdater.dueForCheck(prefs)) return
        if (!FilterUpdater.onUnmeteredNetwork(this)) return
        thread(name = "brave-filter-update") {
            FilterUpdater.check(applicationContext, prefs)
        }
    }

    // ---------------------------------------------------------------- sync health

    private fun showSyncHealthPanel() {
        val manager = sync ?: return
        if (!manager.isSignedIn()) {
            showSignInIntro()
            return
        }
        val health = manager.health()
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
            text = "Sync health"
            textSize = 20f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(
            glyphButton("\u2715") { hideOverlay(overlay) },
            LinearLayout.LayoutParams(dp(40), dp(40))
        )
        panel.addView(header, LinearLayout.LayoutParams(-1, -2))

        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(settingsRow("Status", health.status + "  \u00b7  " + manager.lastSyncedLabel()) {})
        body.addView(settingsRow(
            "Last upload",
            if (health.lastPushAt > 0L) relativeTime(health.lastPushAt) else "Nothing uploaded yet"
        ) {
            manager.syncNow()
            Toast.makeText(this, "Sync started", Toast.LENGTH_SHORT).show()
        })
        body.addView(settingsRow(
            "Uploaded size",
            if (health.payloadBytes > 0) sizeLabel(health.payloadBytes) else "Unknown"
        ) {})
        body.addView(settingsRow(
            "Downloaded size",
            if (health.remoteBytes > 0) sizeLabel(health.remoteBytes) else "Unknown"
        ) {})
        body.addView(settingsRow(
            "Devices",
            health.devices.toString() + if (health.devices == 1) " device" else " devices"
        ) {})
        body.addView(settingsRow(
            "Passwords",
            if (health.remoteVault) "Synced with your account" else "Nothing uploaded yet"
        ) {})
        if (health.gistUrl.isNotBlank()) {
            body.addView(settingsRow("Sync file", "Open the private gist on GitHub") {
                hideOverlay(overlay)
                openInNewTab(health.gistUrl)
            })
        }
        if (health.error.isNotBlank()) {
            body.addView(TextView(this).apply {
                text = health.error
                textSize = 12f
                setTextColor(Color.rgb(217, 48, 37))
                setPadding(dp(4), dp(12), dp(4), 0)
            })
        }
        val scroll = ScrollView(this).apply { setBackgroundColor(bg) }
        scroll.addView(body)
        panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        overlay.addView(panel, FrameLayout.LayoutParams(-1, -1))
        showOverlay(overlay)
    }

    private fun sizeLabel(bytes: Int): String =
        android.text.format.Formatter.formatShortFileSize(this, bytes.toLong())

    private fun showDevicesPanel() {
        val manager = sync ?: return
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
            text = "Devices"
            textSize = 20f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(
            glyphButton("\u2715") { hideOverlay(overlay) },
            LinearLayout.LayoutParams(dp(40), dp(40))
        )
        panel.addView(header, LinearLayout.LayoutParams(-1, -2))

        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (!manager.isSignedIn()) {
            body.addView(bodyText("Sign in to GitHub to sync devices and their tabs."))
            body.addView(actionButton("Turn on sync\u2026") {
                hideOverlay(overlay)
                showSignInIntro()
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        } else {
            body.addView(bodyText(
                "Signed in as @" + manager.accountLogin() + "  \u00b7  " + manager.stateText()
            ))
            body.addView(sectionLabel("THIS DEVICE"))
            body.addView(deviceCard(manager.currentDevice(), removable = false) {})
            val devices = manager.otherDevices()
            body.addView(sectionLabel("OTHER DEVICES"))
            if (devices.isEmpty()) {
                body.addView(bodyText(
                    "No other device has synced yet. Sign in on another device with the same " +
                        "GitHub account and it appears here."
                ))
            } else {
                devices.forEach { device ->
                    body.addView(
                        deviceCard(device, removable = true) {
                            confirmRemoveDevice(device) {
                                hideOverlay(overlay)
                                showDevicesPanel()
                            }
                        },
                        LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
                    )
                    if (device.tabs.isEmpty()) {
                        body.addView(bodyText("No open tabs reported"))
                    } else {
                        device.tabs.take(5).forEach { tab ->
                            val card = LinearLayout(this).apply {
                                orientation = LinearLayout.VERTICAL
                                setPadding(dp(14), dp(10), dp(14), dp(10))
                                background = rounded(surface, dp(12))
                                isClickable = true
                                setOnClickListener {
                                    hideOverlay(overlay)
                                    openInNewTab(tab.url)
                                }
                            }
                            card.addView(TextView(this).apply {
                                text = tab.title.ifBlank { displayUrl(tab.url) }
                                textSize = 14f
                                setTextColor(fg)
                                setSingleLine(true)
                                ellipsize = TextUtils.TruncateAt.END
                            })
                            card.addView(TextView(this).apply {
                                text = displayUrl(tab.url)
                                textSize = 11f
                                setTextColor(muted)
                                setSingleLine(true)
                                ellipsize = TextUtils.TruncateAt.END
                            })
                            body.addView(
                                card,
                                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) }
                            )
                        }
                        if (device.tabs.size > 5) {
                            body.addView(settingsRow(
                                (device.tabs.size - 5).toString() + " more tabs on this device",
                                "Tap to see all of them"
                            ) {
                                hideOverlay(overlay)
                                showDeviceTabs(device)
                            })
                        }
                    }
                }
                val current = tabs.getOrNull(activeTab)
                val url = current?.url.orEmpty()
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    body.addView(sectionLabel("SEND THIS TAB"))
                    val title = current?.title.orEmpty().ifBlank { displayUrl(url) }
                    devices.forEach { device ->
                        body.addView(settingsRow(device.name, "Send this page to that device") {
                            manager.sendTab(url, title, device.id)
                            hideOverlay(overlay)
                            Toast.makeText(this, "Sent to " + device.name, Toast.LENGTH_SHORT).show()
                        })
                    }
                }
            }
        }
        val scroll = ScrollView(this).apply { setBackgroundColor(bg) }
        scroll.addView(body)
        panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        overlay.addView(panel, FrameLayout.LayoutParams(-1, -1))
        showOverlay(overlay)
    }

    private fun deviceCard(
        device: RemoteDevice,
        removable: Boolean,
        onRemove: () -> Unit
    ): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(10), dp(10))
            background = rounded(surface, dp(12))
        }
        val labels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        labels.addView(TextView(this).apply {
            text = device.name
            textSize = 14f
            setTextColor(fg)
            typeface = Typeface.DEFAULT_BOLD
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        })
        val meta = mutableListOf<String>()
        if (device.platform.isNotBlank()) meta.add(device.platform)
        if (device.isCurrent) {
            meta.add("Active now")
        } else if (device.lastActiveAt > 0L) {
            meta.add("Active " + relativeTime(device.lastActiveAt))
        }
        meta.add(
            when (device.tabs.size) {
                0 -> "No open tabs"
                1 -> "1 open tab"
                else -> device.tabs.size.toString() + " open tabs"
            }
        )
        labels.addView(TextView(this).apply {
            text = meta.joinToString("  \u00b7  ")
            textSize = 11f
            setTextColor(muted)
            setPadding(0, dp(3), 0, 0)
        })
        card.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
        if (device.isCurrent) {
            card.addView(TextView(this).apply {
                text = "This device"
                textSize = 11f
                setTextColor(accent)
                setPadding(dp(8), 0, dp(4), 0)
            })
        } else if (removable) {
            card.addView(TextView(this).apply {
                text = "Remove"
                textSize = 12f
                setTextColor(Color.rgb(217, 48, 37))
                setPadding(dp(10), dp(8), dp(8), dp(8))
                isClickable = true
                isFocusable = true
                setOnClickListener { onRemove() }
            })
        }
        return card
    }

    private fun showDeviceTabs(device: RemoteDevice) {
        if (device.tabs.isEmpty()) {
            Toast.makeText(this, "No open tabs on that device", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = device.tabs.map { tab ->
            tab.title.ifBlank { displayUrl(tab.url) }
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(device.name)
            .setItems(labels) { _, which ->
                device.tabs.getOrNull(which)?.let { openInNewTab(it.url) }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun confirmRemoveDevice(device: RemoteDevice, refresh: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle("Remove " + device.name + "?")
            .setMessage(
                "It stops syncing and disappears from your device list. Uniq signs out on that " +
                    "device the next time it syncs; data already saved there stays on it."
            )
            .setPositiveButton("Remove") { _, _ ->
                sync?.removeDevice(device.id)
                Toast.makeText(this, "Removed " + device.name, Toast.LENGTH_SHORT).show()
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showAddressMenu() {
        val current = tabs.getOrNull(activeTab)
        val url = current?.url.orEmpty()
        val manager = sync
        val signedIn = manager?.isSignedIn() == true
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        if (url.isNotBlank()) {
            labels.add("Copy address")
            actions.add { copyToClipboard("Address", url) }
            labels.add("Site permissions")
            actions.add { showSitePermissionsPanel() }
            labels.add("Share as QR code")
            actions.add { QrShare.showQrShareDialog(this, url, current?.title.orEmpty()) }
            labels.add("Save full-page screenshot")
            actions.add { captureFullPageScreenshot() }
            labels.add("Voice search")
            actions.add { startVoiceSearch() }
            labels.add("Picture-in-picture")
            actions.add { PictureInPictureHelper.enterPictureInPicture(this, current?.webView) }
            val locked = TabLock.isLocked(this, url)
            labels.add(if (locked) "Unlock this tab" else "Lock this tab")
            actions.add {
                if (locked) {
                    TabLock.promptUnlock(this, url,
                        onUnlocked = { TabLock.setLocked(this, url, false) },
                        onDenied = {})
                } else {
                    TabLock.setLocked(this, url, true)
                    Toast.makeText(this, "Tab locked — it will ask for your fingerprint or PIN", Toast.LENGTH_SHORT).show()
                }
            }
        }
        if (url.isNotBlank() && signedIn) {
            labels.add("Send to your devices")
            actions.add { showSendTabPanel(url, current?.title.orEmpty()) }
        }
        if (labels.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle(displayUrl(url).ifBlank { "Page" })
            .setItems(labels.toTypedArray()) { _, which -> actions.getOrNull(which)?.invoke() }
            .setNegativeButton("Cancel", null)
            .show()
    }
    private fun captureFullPageScreenshot() {
        val tab = tabs.getOrNull(activeTab) ?: return
        val web = tab.webView ?: return
        val name = tab.title.take(40).ifBlank { "uniq" }
            .replace(Regex("[\\\\/:*?\"<>|]"), "_") + ".jpg"
        ScreenshotHelper.captureFullPage(web, name, uiScope) { result ->
            when (result) {
                is ScreenshotHelper.Result.Success -> {
                    Toast.makeText(this, "Screenshot saved", Toast.LENGTH_SHORT).show()
                    startActivity(
                        Intent.createChooser(
                            ScreenshotHelper.shareIntent(this, result.uri), "Share screenshot"
                        )
                    )
                }
                is ScreenshotHelper.Result.Failure ->
                    Toast.makeText(this, result.reason, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun startVoiceSearch() {
        if (Build.VERSION.SDK_INT >= 23 &&
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            try {
                requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), REQ_VOICE)
            } catch (_: Throwable) {
            }
            return
        }
        VoiceSearch.startFromMicButton(this) { query ->
            if (query.isNotBlank()) pickSuggestion(query)
        }
    }

    private fun openPdfForEntry(entry: DownloadInfo): Boolean {
        val uri = mediaStoreDownloadUri(entry) ?: entry.localUri ?: return false
        val viewer = PdfViewer.openUri(this, uri) ?: return false
        val overlay = FrameLayout(this).apply { setBackgroundColor(scrim) }
        val panel = viewer.buildViewerPanel(this, uiScope) {
            viewer.close()
            hideOverlay(overlay)
        }
        overlay.addView(panel, FrameLayout.LayoutParams(-1, -1))
        showOverlay(overlay)
        return true
    }


    private fun showSendTabPanel(url: String, title: String) {
        val manager = sync ?: return
        val devices = manager.otherDevices()
        if (devices.isEmpty()) {
            Toast.makeText(this, "No other synced devices yet", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = devices.map { it.name }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Send to your devices")
            .setItems(labels) { _, which ->
                val device = devices.getOrNull(which) ?: return@setItems
                val label = title.ifBlank { displayUrl(url) }
                manager.sendTab(url, label, device.id)
                SendHistory.recordSent(this, device.id, device.name, url, label)
                Toast.makeText(this, "Sent to " + device.name, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------------- links and new windows

    private fun openInNewTab(url: String, incognito: Boolean = false) {
        val store = storeIntent(url)
        if (store != null && openExternally(store)) return
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            openExternally(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            return
        }
        addTab(incognito = incognito)
        // navigate() brings the toolbar back, so a link opened from another app, a popup
        // or another device never lands on a page whose bar is still scrolled away.
        navigate(url)
    }

    // Play Store pages open in the Play Store app, like Chrome's "open in app" handoff.
    private fun storeIntent(url: String): Intent? {
        val uri = try { Uri.parse(url) } catch (_: Throwable) { return null }
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        if (host != "play.google.com") return null
        val id = uri.getQueryParameter("id")?.takeIf { it.isNotBlank() } ?: return null
        return Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$id")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun openExternally(intent: Intent): Boolean = try {
        startActivity(intent)
        true
    } catch (_: Throwable) {
        false
    }

    private fun copyToClipboard(label: String, value: String) {
        try {
            val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            manager.setPrimaryClip(ClipData.newPlainText(label, value))
            Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
            Toast.makeText(this, "Could not copy", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showLinkMenu(link: String, linkText: String, image: String) {
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        if (link.isNotBlank()) {
            labels.add("Open in new tab")
            actions.add { openInNewTab(link) }
            labels.add("Open in incognito tab")
            actions.add { openInNewTab(link, incognito = true) }
            labels.add("Copy link address")
            actions.add { copyToClipboard("Link", link) }
            if (linkText.isNotBlank()) {
                labels.add("Copy link text")
                actions.add { copyToClipboard("Link text", linkText) }
            }
        }
        if (image.isNotBlank()) {
            labels.add("Download image")
            actions.add { startDownload(image, null, null, null) }
            labels.add("Open image in new tab")
            actions.add { openInNewTab(image) }
            labels.add("Copy image address")
            actions.add { copyToClipboard("Image", image) }
        }
        if (labels.isEmpty()) return
        val items = labels.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(if (link.isNotBlank()) displayUrl(link) else "Image")
            .setItems(items) { _, which -> actions.getOrNull(which)?.invoke() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun detach(view: View) {
        (view.parent as? android.view.ViewGroup)?.removeView(view)
    }

    // ------------------------------------------------------------ saved pages

    private fun savedKind(key: String): String =
        if (key == KEY_READING_LIST) BookmarkStore.Kind.READING_LIST
        else BookmarkStore.Kind.BOOKMARK

    private fun loadSavedPages(key: String): MutableList<SavedPage> =
        bookmarkStore.load(savedKind(key)).map { entry ->
            SavedPage(
                title = entry.title,
                url = entry.url,
                time = entry.time,
                id = entry.id,
                updatedAt = entry.updatedAt,
                deleted = entry.deleted
            )
        }.toMutableList()

    private fun saveSavedPages(key: String, entries: List<SavedPage>) {
        bookmarkStore.replace(
            savedKind(key),
            entries.mapIndexed { index, entry ->
                BookmarkStore.SavedPageEntry(
                    id = entry.id.ifBlank { "bm_" + entry.url.hashCode().toString(16) },
                    title = entry.title,
                    url = entry.url,
                    time = entry.time,
                    updatedAt = if (entry.updatedAt > 0L) entry.updatedAt else entry.time,
                    deleted = entry.deleted,
                    kind = savedKind(key),
                    position = index
                )
            }
        )
    }

    private fun liveSavedPages(key: String): List<SavedPage> =
        loadSavedPages(key).filter { !it.deleted && it.url.isNotBlank() }

    private fun pageSaved(key: String, url: String): Boolean =
        url.isNotBlank() && liveSavedPages(key).any { it.url == url }

    private fun toggleSavedPage(key: String, label: String) {
        val tab = tabs.getOrNull(activeTab) ?: return
        val url = tab.url
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            Toast.makeText(this, "Open a page first", Toast.LENGTH_SHORT).show()
            return
        }
        val entries = loadSavedPages(key)
        val existing = entries.indexOfFirst { it.url == url && !it.deleted }
        val now = System.currentTimeMillis()
        if (existing >= 0) {
            entries[existing] = entries[existing].copy(deleted = true, updatedAt = now)
            Toast.makeText(this, "Removed from $label", Toast.LENGTH_SHORT).show()
        } else {
            val title = tab.title.takeIf { it.isNotBlank() && it != url } ?: displayUrl(url)
            entries.add(
                0,
                SavedPage(
                    title = title,
                    url = url,
                    time = now,
                    id = "bm_" + now.toString(36),
                    updatedAt = now
                )
            )
            Toast.makeText(this, "Saved to $label", Toast.LENGTH_SHORT).show()
        }
        saveSavedPages(key, entries)
        sync?.schedulePush()
    }

    private fun showSavedPanel(key: String, title: String, emptyHint: String) {
        val overlay = FrameLayout(this).apply { setBackgroundColor(scrim) }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(16), dp(18), dp(16), dp(16))
        }
        overlay.setOnClickListener { hideOverlay(overlay) }

        val entries = liveSavedPages(key)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = title
            textSize = 20f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(glyphButton("\u2715") { hideOverlay(overlay) }, LinearLayout.LayoutParams(dp(40), dp(40)))
        panel.addView(header, LinearLayout.LayoutParams(-1, -2))
        panel.addView(TextView(this).apply {
            text = if (entries.isEmpty()) emptyHint
            else "${entries.size} saved page${if (entries.size == 1) "" else "s"}"
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(2), 0, dp(12))
        })

        if (entries.isEmpty()) {
            panel.addView(TextView(this).apply {
                text = emptyHint
                textSize = 14f
                setTextColor(muted)
                setPadding(dp(4), dp(8), dp(4), 0)
            })
        } else {
            val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            entries.forEach { entry ->
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14), dp(11), dp(4), dp(11))
                    background = rounded(surface, dp(14))
                    isClickable = true
                    setOnClickListener {
                        hideOverlay(overlay)
                        navigate(entry.url)
                    }
                }
                val labels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                labels.addView(TextView(this).apply {
                    text = entry.title.ifBlank { displayUrl(entry.url) }
                    textSize = 14f
                    setTextColor(fg)
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(-1, -2))
                labels.addView(TextView(this).apply {
                    text = displayUrl(entry.url)
                    textSize = 12f
                    setTextColor(muted)
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(3), 0, 0)
                }, LinearLayout.LayoutParams(-1, -2))
                card.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
                card.addView(glyphButton("\u2715") {
                    val now = System.currentTimeMillis()
                    val remaining = loadSavedPages(key).map {
                        if (it.url == entry.url && !it.deleted) {
                            it.copy(deleted = true, updatedAt = now)
                        } else it
                    }
                    saveSavedPages(key, remaining)
                    sync?.schedulePush()
                    hideOverlay(overlay)
                    showSavedPanel(key, title, emptyHint)
                }, LinearLayout.LayoutParams(dp(40), dp(40)))
                list.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            }
            val scroll = ScrollView(this).apply { setBackgroundColor(bg) }
            scroll.addView(list)
            panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        }

        overlay.addView(panel, FrameLayout.LayoutParams(-1, -1))
        showOverlay(overlay)
    }

    // -------------------------------------------------------------- passwords

    private fun loadLogins(): MutableList<SavedLogin> {
        val entries = mutableListOf<SavedLogin>()
        val raw = prefs.getString(KEY_PASSWORDS, null) ?: return entries
        try {
            val array = JSONArray(raw)
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val host = item.optString("host")
                val blob = item.optString("secret")
                if (host.isBlank() || blob.isBlank()) continue
                val password = SecureStore.open(blob) ?: continue
                entries.add(SavedLogin(host, item.optString("username"), password, item.optLong("time")))
            }
        } catch (_: Throwable) {
            entries.clear()
        }
        return entries
    }

    private fun saveLogins(entries: List<SavedLogin>) {
        val array = JSONArray()
        entries.forEach { entry ->
            val secret = SecureStore.seal(entry.password)
            if (secret.isBlank()) return@forEach
            array.put(
                JSONObject()
                    .put("host", entry.host)
                    .put("username", entry.username)
                    .put("secret", secret)
                    .put("time", entry.time)
            )
        }
        prefs.edit().putString(KEY_PASSWORDS, array.toString()).apply()
    }

    private fun loginForHost(host: String): SavedLogin? =
        loadLogins().firstOrNull { it.host.equals(host, ignoreCase = true) }

    private fun rememberLogin(host: String, username: String, password: String) {
        if (host.isBlank() || password.isBlank()) return
        val entries = loadLogins()
            .filterNot { it.host.equals(host, ignoreCase = true) }
            .toMutableList()
        entries.add(0, SavedLogin(host, username, password, System.currentTimeMillis()))
        saveLogins(entries)
        sync?.schedulePush()
    }

    private fun offerSaveLogin(host: String, username: String, password: String) {
        if (host.isBlank() || password.isBlank() || isFinishing) return
        if (loginPromptVisible) return
        val existing = loginForHost(host)
        if (existing != null && existing.username == username && existing.password == password) return
        loginPromptVisible = true
        AlertDialog.Builder(this)
            .setTitle("Save password?")
            .setMessage(
                if (username.isBlank()) "Save the password for $host in Uniq? It is kept encrypted on this device."
                else "Save the login for $username on $host? It is kept encrypted on this device."
            )
            .setPositiveButton("Save") { _, _ ->
                rememberLogin(host, username, password)
                Toast.makeText(this, "Password saved", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Not now", null)
            .setOnDismissListener { loginPromptVisible = false }
            .show()
    }

    inner class PasswordBridge {
        @JavascriptInterface
        fun capture(host: String?, username: String?, password: String?) {
            if (host.isNullOrBlank() || password.isNullOrBlank()) return
            runOnUiThread { offerSaveLogin(host, username.orEmpty(), password) }
        }
    }

    private fun passwordScript(url: String): String {
        val host = try { Uri.parse(url).host } catch (_: Throwable) { null } ?: return ""
        val login = loginForHost(host)
        val hostJson = JSONObject.quote(host)
        val userJson = JSONObject.quote(login?.username.orEmpty())
        val passJson = JSONObject.quote(login?.password.orEmpty())
        return """
            (function(){
              try {
                if (window.__uniqLogins) return;
                window.__uniqLogins = true;
                var host = $hostJson;
                var user = $userJson;
                var pass = $passJson;
                var fill = function(){
                  if (!pass) return;
                  try {
                    var forms = document.querySelectorAll('form');
                    for (var f = 0; f < forms.length; f++) {
                      var passwordFields = forms[f].querySelectorAll('input[type="password"]');
                      for (var i = 0; i < passwordFields.length; i++) {
                        var field = passwordFields[i];
                        if (field.value) continue;
                        field.value = pass;
                        var inputs = forms[f].querySelectorAll('input');
                        for (var j = 0; j < inputs.length; j++) {
                          var candidate = inputs[j];
                          var type = (candidate.type || '').toLowerCase();
                          var name = ((candidate.name || '') + ' ' + (candidate.id || '') + ' ' + (candidate.autocomplete || '')).toLowerCase();
                          if ((type === 'text' || type === 'email' || type === 'tel') && !candidate.value &&
                              /user|email|login|account|phone|mail/.test(name)) {
                            candidate.value = user;
                            candidate.dispatchEvent(new Event('input', { bubbles: true }));
                            candidate.dispatchEvent(new Event('change', { bubbles: true }));
                            break;
                          }
                        }
                        field.dispatchEvent(new Event('input', { bubbles: true }));
                        field.dispatchEvent(new Event('change', { bubbles: true }));
                      }
                    }
                  } catch(e) {}
                };
                var capture = function(){
                  try {
                    var bridge = window.UniqPasswords;
                    if (!bridge) return;
                    var passwordFields = document.querySelectorAll('input[type="password"]');
                    for (var i = 0; i < passwordFields.length; i++) {
                      var field = passwordFields[i];
                      if (!field.value) continue;
                      var scope = field.form || document;
                      var userValue = '';
                      var inputs = scope.querySelectorAll('input');
                      for (var j = 0; j < inputs.length; j++) {
                        var candidate = inputs[j];
                        var type = (candidate.type || '').toLowerCase();
                        if ((type === 'text' || type === 'email' || type === 'tel') && candidate.value) {
                          userValue = candidate.value;
                          break;
                        }
                      }
                      bridge.capture(host, userValue, field.value);
                      return;
                    }
                  } catch(e) {}
                };
                document.addEventListener('submit', capture, true);
                document.addEventListener('click', function(event){
                  try {
                    var target = event.target;
                    if (target && target.closest &&
                        target.closest('button, input[type="submit"], [role="button"]')) {
                      setTimeout(capture, 350);
                    }
                  } catch(e) {}
                }, true);
                if (document.readyState === 'loading') {
                  document.addEventListener('DOMContentLoaded', fill, { once: true });
                } else {
                  fill();
                }
                setTimeout(fill, 1200);
              } catch(e) {}
            })();
        """.trimIndent()
    }

    private fun showPasswordsPanel() {
        val overlay = FrameLayout(this).apply { setBackgroundColor(scrim) }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(16), dp(18), dp(16), dp(16))
        }
        overlay.setOnClickListener { hideOverlay(overlay) }

        val logins = loadLogins()
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "Passwords"
            textSize = 20f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(glyphButton("\u2715") { hideOverlay(overlay) }, LinearLayout.LayoutParams(dp(40), dp(40)))
        panel.addView(header, LinearLayout.LayoutParams(-1, -2))
        panel.addView(TextView(this).apply {
            text = "Logins are encrypted with a key held by this device's Keystore and never leave it"
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(2), 0, dp(12))
        })

        panel.addView(actionButton("Check passwords for breaches") {
            checkSavedPasswordsForBreaches(logins)
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(12) })

        if (logins.isEmpty()) {
            panel.addView(TextView(this).apply {
                text = "Uniq offers to save a login when you sign in to a site. Saved logins autofill the next time you visit."
                textSize = 14f
                setTextColor(muted)
                setPadding(dp(4), dp(8), dp(4), 0)
            })
        } else {
            val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            logins.forEach { entry ->
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14), dp(11), dp(4), dp(11))
                    background = rounded(surface, dp(14))
                    isClickable = true
                    setOnClickListener {
                        AlertDialog.Builder(this@BrowserActivity)
                            .setTitle(entry.host)
                            .setMessage(
                                "Username: " + entry.username.ifBlank { "not saved" } +
                                    "\nPassword: " + entry.password
                            )
                            .setPositiveButton("Open site") { _, _ ->
                                hideOverlay(overlay)
                                navigate("https://${entry.host}")
                            }
                            .setNegativeButton("Remove") { _, _ ->
                                val remaining = loadLogins().filterNot { it.host.equals(entry.host, true) }
                                saveLogins(remaining)
                                hideOverlay(overlay)
                                showPasswordsPanel()
                            }
                            .setNeutralButton("Close", null)
                            .show()
                    }
                }
                val labels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                labels.addView(TextView(this).apply {
                    text = entry.host
                    textSize = 14f
                    setTextColor(fg)
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(-1, -2))
                labels.addView(TextView(this).apply {
                    text = entry.username.ifBlank { "No username" }
                    textSize = 12f
                    setTextColor(muted)
                    setSingleLine(true)
                    setPadding(0, dp(3), 0, 0)
                }, LinearLayout.LayoutParams(-1, -2))
                card.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
                list.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            }
            val scroll = ScrollView(this).apply { setBackgroundColor(bg) }
            scroll.addView(list)
            panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        }

        overlay.addView(panel, FrameLayout.LayoutParams(-1, -1))
        showOverlay(overlay)
    }
    // v1.4: check saved passwords against Have I Been Pwned (k-anonymity —
    // only the first 5 characters of the SHA-1 hash ever leave the device).
    private fun checkSavedPasswordsForBreaches(logins: List<SavedLogin>) {
        if (logins.isEmpty()) {
            Toast.makeText(this, "No saved passwords to check", Toast.LENGTH_SHORT).show()
            return
        }
        val entries = logins.map { it.username to it.password }.distinct()
        var checked = 0
        var breached = 0
        var failed = 0
        fun finish() {
            val text = when {
                failed == entries.size -> "Breach check failed — check your connection and try again"
                breached > 0 -> "Breach check done: $breached of $checked password(s) appeared in a data breach — change those passwords"
                else -> "Breach check done: no saved passwords found in known data breaches"
            }
            AlertDialog.Builder(this)
                .setTitle("Password breach check")
                .setMessage(text)
                .setPositiveButton("OK", null)
                .show()
        }
        for ((_, password) in entries) {
            BreachCheck.checkPassword(password, uiScope) { result ->
                when (result) {
                    is BreachCheck.Result.Breached -> breached++
                    is BreachCheck.Result.NotFound -> {}
                    is BreachCheck.Result.Error -> failed++
                }
                checked++
                if (checked == entries.size) finish()
            }
        }
    }


    // ------------------------------------------------------ site permissions

    private fun permissionOrigin(value: String): String? {
        val uri = try { Uri.parse(value) } catch (_: Throwable) { return null }
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        val host = uri.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return null
        if (scheme != "http" && scheme != "https") return null
        val port = uri.port
        val defaultPort = (scheme == "https" && port == 443) || (scheme == "http" && port == 80)
        val formattedHost = if (host.contains(':') && !host.startsWith('[')) "[$host]" else host
        return "$scheme://$formattedHost" + if (port >= 0 && !defaultPort) ":$port" else ""
    }

    private fun loadSiteDecisions(): MutableList<SiteDecision> {
        val entries = mutableListOf<SiteDecision>()
        val raw = prefs.getString(KEY_SITE_PERMISSIONS, null) ?: return entries
        try {
            val array = JSONArray(raw)
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                // Older host-only grants are intentionally ignored: they were broader than
                // the exact website origin that requested the permission.
                val origin = permissionOrigin(item.optString("origin")) ?: continue
                val kind = item.optString("kind")
                if (kind !in setOf("camera", "microphone", "location")) continue
                entries.add(SiteDecision(origin, kind, item.optBoolean("allowed"), item.optLong("time")))
            }
        } catch (_: Throwable) {
            entries.clear()
        }
        return entries
    }

    private fun saveSiteDecisions(entries: List<SiteDecision>) {
        val array = JSONArray()
        entries.forEach { entry ->
            array.put(
                JSONObject()
                    .put("origin", entry.origin)
                    .put("kind", entry.kind)
                    .put("allowed", entry.allowed)
                    .put("time", entry.time)
            )
        }
        prefs.edit().putString(KEY_SITE_PERMISSIONS, array.toString()).apply()
    }

    private fun siteDecision(origin: String, kind: String): Boolean? =
        loadSiteDecisions()
            .firstOrNull { it.origin.equals(origin, ignoreCase = true) && it.kind == kind }
            ?.allowed

    private fun rememberSiteDecision(origin: String, kind: String, allowed: Boolean) {
        val entries = loadSiteDecisions()
            .filterNot { it.origin.equals(origin, ignoreCase = true) && it.kind == kind }
            .toMutableList()
        entries.add(0, SiteDecision(origin, kind, allowed, System.currentTimeMillis()))
        saveSiteDecisions(entries)
    }

    private fun permissionKind(resource: String): String? = when (resource) {
        PermissionRequest.RESOURCE_VIDEO_CAPTURE -> "camera"
        PermissionRequest.RESOURCE_AUDIO_CAPTURE -> "microphone"
        else -> null
    }

    private fun permissionLabel(kind: String): String = when (kind) {
        "camera" -> "Camera"
        "microphone" -> "Microphone"
        else -> "Location"
    }

    private fun handleSitePermissionRequest(tab: BrowserTab, request: PermissionRequest) {
        val origin = permissionOrigin(request.origin?.toString().orEmpty())
            ?: permissionOrigin(tab.url)
        val kinds = request.resources.mapNotNull { permissionKind(it) }.distinct()
        if (origin == null || kinds.isEmpty()) {
            request.deny()
            return
        }
        val remembered = kinds.map { siteDecision(origin, it) }
        if (remembered.all { it == true }) {
            grantWebPermission(request, kinds)
            return
        }
        if (remembered.all { it == false }) {
            request.deny()
            return
        }
        val wanted = kinds.joinToString(" and ") { permissionLabel(it).lowercase(Locale.ROOT) }
        AlertDialog.Builder(this)
            .setTitle("Allow $origin?")
            .setMessage("This site wants to use your $wanted.")
            .setPositiveButton("Allow") { _, _ ->
                kinds.forEach { rememberSiteDecision(origin, it, true) }
                grantWebPermission(request, kinds)
            }
            .setNegativeButton("Block") { _, _ ->
                kinds.forEach { rememberSiteDecision(origin, it, false) }
                request.deny()
            }
            .setOnCancelListener { request.deny() }
            .show()
    }

    private fun grantWebPermission(request: PermissionRequest, kinds: List<String>) {
        val approvedResources = request.resources.filter { resource ->
            permissionKind(resource)?.let { it in kinds } == true
        }.toTypedArray()
        if (approvedResources.isEmpty()) {
            request.deny()
            return
        }
        val needed = kinds.mapNotNull { kind ->
            when (kind) {
                "camera" -> android.Manifest.permission.CAMERA
                "microphone" -> android.Manifest.permission.RECORD_AUDIO
                else -> null
            }
        }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isEmpty()) {
            try {
                request.grant(approvedResources)
            } catch (_: Throwable) {
                request.deny()
            }
            return
        }
        // The request is answered from onRequestPermissionsResult, so hold on to it.
        pendingSitePermission = {
            if (needed.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) {
                try {
                    request.grant(approvedResources)
                } catch (_: Throwable) {
                    request.deny()
                }
            } else {
                request.deny()
                Toast.makeText(
                    this,
                    "Uniq needs the Android permission before the site can use it",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        requestPermissions(needed.toTypedArray(), REQ_SITE_PERMISSION)
    }

    private fun handleGeolocationRequest(origin: String, callback: GeolocationPermissions.Callback) {
        val permissionScope = permissionOrigin(origin)
        if (permissionScope == null) {
            callback.invoke(origin, false, false)
            return
        }
        when (siteDecision(permissionScope, "location")) {
            true -> grantLocation(origin, callback)
            false -> callback.invoke(origin, false, false)
            null -> AlertDialog.Builder(this)
                .setTitle("Allow $permissionScope?")
                .setMessage("This site wants to know your location.")
                .setPositiveButton("Allow") { _, _ ->
                    rememberSiteDecision(permissionScope, "location", true)
                    grantLocation(origin, callback)
                }
                .setNegativeButton("Block") { _, _ ->
                    rememberSiteDecision(permissionScope, "location", false)
                    callback.invoke(origin, false, false)
                }
                .setOnCancelListener { callback.invoke(origin, false, false) }
                .show()
        }
    }

    private fun grantLocation(origin: String, callback: GeolocationPermissions.Callback) {
        val fine = android.Manifest.permission.ACCESS_FINE_LOCATION
        val coarse = android.Manifest.permission.ACCESS_COARSE_LOCATION
        if (checkSelfPermission(fine) == PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(coarse) == PackageManager.PERMISSION_GRANTED
        ) {
            callback.invoke(origin, true, false)
            return
        }
        pendingSitePermission = {
            val granted = checkSelfPermission(fine) == PackageManager.PERMISSION_GRANTED ||
                checkSelfPermission(coarse) == PackageManager.PERMISSION_GRANTED
            callback.invoke(origin, granted, false)
        }
        requestPermissions(arrayOf(fine, coarse), REQ_SITE_PERMISSION)
    }

    private fun showSitePermissionsPanel() {
        val overlay = FrameLayout(this).apply { setBackgroundColor(scrim) }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(16), dp(18), dp(16), dp(10))
        }
        overlay.setOnClickListener { hideOverlay(overlay) }

        val decisions = loadSiteDecisions()
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "Site permissions"
            textSize = 20f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(glyphButton("\u2715") { hideOverlay(overlay) }, LinearLayout.LayoutParams(dp(40), dp(40)))
        panel.addView(header, LinearLayout.LayoutParams(-1, -2))
        panel.addView(TextView(this).apply {
            text = "Camera, microphone, and location choices you made for each site"
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(2), 0, dp(12))
        })

        val currentHost = try {
            Uri.parse(tabs.getOrNull(activeTab)?.url.orEmpty()).host
        } catch (_: Throwable) {
            null
        }
        if (!currentHost.isNullOrBlank()) {
            val host = currentHost
            if (HttpsOnly.isEnabled(this)) {
                panel.addView(switchRow(
                    "HTTPS-only for this site",
                    if (HttpsOnly.isExcepted(this, host)) "This site is allowed to stay on HTTP" else "Upgrades this site to HTTPS",
                    !HttpsOnly.isExcepted(this, host)
                ) { value ->
                    if (value) HttpsOnly.removeException(this, host) else HttpsOnly.addException(this, host)
                    hideOverlay(overlay)
                    showSitePermissionsPanel()
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            }
            panel.addView(switchRow(
                "Block third-party cookies",
                "Applies to $host",
                !SitePrivacy.isThirdPartyAllowed(this, host)
            ) { value ->
                SitePrivacy.setThirdPartyAllowed(this, host, !value)
                tabs.getOrNull(activeTab)?.webView?.let {
                    SitePrivacy.applyToWebView(this, it, host, browserUserAgent)
                }
                hideOverlay(overlay)
                showSitePermissionsPanel()
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            panel.addView(switchRow(
                "Reduce fingerprinting",
                "Applies to $host",
                SitePrivacy.isFingerprintReduced(this, host)
            ) { value ->
                SitePrivacy.setFingerprintReduced(this, host, value)
                tabs.getOrNull(activeTab)?.webView?.let {
                    SitePrivacy.applyToWebView(this, it, host, browserUserAgent)
                }
                hideOverlay(overlay)
                showSitePermissionsPanel()
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            panel.addView(switchRow(
                "Clear data when its tabs close",
                "Cookies are wiped once the last $host tab closes",
                SitePrivacy.isClearOnExit(this, host)
            ) { value ->
                SitePrivacy.setClearOnExit(this, host, value)
                hideOverlay(overlay)
                showSitePermissionsPanel()
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }

        if (decisions.isEmpty()) {
            panel.addView(TextView(this).apply {
                text = "No site has asked yet. Sites must ask before using the camera, microphone, or your location."
                textSize = 14f
                setTextColor(muted)
                setPadding(dp(4), dp(8), dp(4), 0)
            })
        } else {
            val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            decisions.groupBy { it.origin }.forEach { (origin, entries) ->
                val detail = entries.sortedBy { it.kind }.joinToString("  ·  ") {
                    permissionLabel(it.kind) + if (it.allowed) " allowed" else " blocked"
                }
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(14), dp(11), dp(14), dp(11))
                    background = rounded(surface, dp(14))
                    isClickable = true
                    setOnClickListener {
                        AlertDialog.Builder(this@BrowserActivity)
                            .setTitle(origin)
                            .setMessage(detail)
                            .setPositiveButton("Reset") { _, _ ->
                                saveSiteDecisions(loadSiteDecisions().filterNot { it.origin.equals(origin, true) })
                                hideOverlay(overlay)
                                showSitePermissionsPanel()
                            }
                            .setNegativeButton("Close", null)
                            .show()
                    }
                }
                card.addView(TextView(this).apply {
                    text = origin
                    textSize = 14f
                    setTextColor(fg)
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(-1, -2))
                card.addView(TextView(this).apply {
                    text = detail
                    textSize = 12f
                    setTextColor(muted)
                    setPadding(0, dp(3), 0, 0)
                }, LinearLayout.LayoutParams(-1, -2))
                list.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            }
            val scroll = ScrollView(this).apply { setBackgroundColor(bg) }
            scroll.addView(list)
            panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        }

        overlay.addView(panel, FrameLayout.LayoutParams(-1, -1))
        showOverlay(overlay)
    }

    private fun passwordsDetail(): String {
        val count = loadLogins().size
        return when (count) {
            0 -> "No saved logins"
            1 -> "1 saved login"
            else -> "$count saved logins"
        }
    }

    private fun sitePermissionsDetail(): String {
        val hosts = loadSiteDecisions().map { it.origin }.distinct()
        return when { 
            hosts.isEmpty() -> "Camera, microphone, and location per site"
            hosts.size == 1 -> "1 site has a decision"
            else -> "${hosts.size} sites have decisions"
        }
    }

    // ------------------------------------------------------------ safety check

    private fun showSafetyCheckPanel() {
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
            text = "Safety check"
            textSize = 20f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(glyphButton("\u2715") { hideOverlay(overlay) }, LinearLayout.LayoutParams(dp(40), dp(40)))
        panel.addView(header, LinearLayout.LayoutParams(-1, -2))
        panel.addView(TextView(this).apply {
            text = "Checks this browser's protections and the permissions you have granted"
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(2), 0, dp(12))
        })

        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val web = tabs.getOrNull(activeTab)?.webView
        val safeBrowsing = if (Build.VERSION.SDK_INT >= 26) {
            try { web?.settings?.safeBrowsingEnabled ?: true } catch (_: Throwable) { true }
        } else false
        list.addView(safetyRow(
            "Safe Browsing",
            if (safeBrowsing) "Warns about dangerous sites and downloads"
            else "Not available on this WebView version",
            safeBrowsing
        ), LinearLayout.LayoutParams(-1, -2))
        list.addView(safetyRow(
            "Ad and tracker blocking",
            when {
                !blockerReady -> "Filter engine is still starting"
                blockerEnabled -> "Blocking is on for every site"
                else -> "Blocking is turned off in Settings"
            },
            blockerReady && blockerEnabled
        ), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        val statsRow = safetyRow(
            "Blocked ads & trackers",
            "${AdblockStats.formatCount(AdblockStats.totalBlocked(this))} blocked in total · " +
                "${AdblockStats.formatCount(AdblockStats.todayBlocked(this))} today",
            true
        )
        statsRow.setOnClickListener {
            hideOverlay(overlay)
            val dashOverlay = FrameLayout(this).apply { setBackgroundColor(scrim) }
            dashOverlay.setOnClickListener { hideOverlay(dashOverlay) }
            dashOverlay.addView(
                AdblockStats.buildDashboardPanel(this) { enabled ->
                    AdblockStats.setEnabled(this, enabled)
                },
                FrameLayout.LayoutParams(-1, -1)
            )
            showOverlay(dashOverlay)
        }
        list.addView(statsRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        val stale = stalePermissions()
        val staleRow = safetyRow(
            "Unused site permissions",
            if (stale.isEmpty()) "No permission has gone unused for 30 days"
            else "${stale.size} permission${if (stale.size == 1) "" else "s"} unused for 30+ days",
            stale.isEmpty()
        )
        if (stale.isNotEmpty()) {
            staleRow.setOnClickListener {
                val hosts = stale.map { it.origin }.distinct()
                saveSiteDecisions(
                    loadSiteDecisions().filterNot { decision ->
                        decision.allowed && stale.any {
                            it.origin.equals(decision.origin, true) && it.kind == decision.kind
                        }
                    }
                )
                Toast.makeText(
                    this,
                    "Removed ${hosts.size} unused permission${if (hosts.size == 1) "" else "s"}",
                    Toast.LENGTH_SHORT
                ).show()
                hideOverlay(overlay)
                showSafetyCheckPanel()
            }
        }
        list.addView(staleRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        val logins = loadLogins()
        list.addView(safetyRow(
            "Saved passwords",
            if (logins.isEmpty()) "No logins saved on this device"
            else "${logins.size} login${if (logins.size == 1) "" else "s"} encrypted on this device",
            true
        ), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        val version = Regex("Chrome/(\\d+)").find(browserUserAgent)?.groupValues?.get(1) ?: "unknown"
        list.addView(safetyRow(
            "Browser engine",
            "System WebView on Chromium $version; update Android System WebView through the Play Store",
            version.toIntOrNull()?.let { it >= 100 } ?: false
        ), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        panel.addView(list, LinearLayout.LayoutParams(-1, -2))
        panel.addView(TextView(this).apply {
            text = "Run again"
            textSize = 13f
            setTextColor(accent)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4), dp(14), 0, dp(4))
            isClickable = true
            setOnClickListener {
                hideOverlay(overlay)
                showSafetyCheckPanel()
            }
        })

        overlay.addView(panel, FrameLayout.LayoutParams(-1, -1))
        showOverlay(overlay)
    }

    private fun safetyRow(label: String, detail: String, ok: Boolean): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = rounded(surface, dp(14))
        }
        val dot = TextView(this).apply {
            text = if (ok) "\u2713" else "!"
            textSize = 15f
            setTextColor(if (ok) Color.rgb(52, 168, 83) else Color.rgb(217, 48, 37))
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        row.addView(dot, LinearLayout.LayoutParams(dp(26), -2))
        val labels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        labels.addView(TextView(this).apply {
            text = label
            textSize = 14f
            setTextColor(fg)
        }, LinearLayout.LayoutParams(-1, -2))
        labels.addView(TextView(this).apply {
            text = detail
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(3), 0, 0)
        }, LinearLayout.LayoutParams(-1, -2))
        row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
        return row
    }

    private fun stalePermissions(): List<SiteDecision> {
        val cutoff = System.currentTimeMillis() - STALE_PERMISSION_MS
        return loadSiteDecisions().filter { it.allowed && it.time in 1..cutoff }
    }

    private companion object {
        const val KEY_ENGINE = "search_engine"
        const val KEY_TABS = "open_tabs"
        const val KEY_ACTIVE_TAB = "active_tab"
        const val KEY_HISTORY = "history"
        const val KEY_THEME = "theme_mode"
        const val KEY_BLOCKING = "adblock_enabled"
        const val KEY_DESKTOP = "desktop_site"
        const val KEY_SHORTCUTS = "shortcuts"
        const val KEY_DOWNLOADS = "download_ids"
        const val KEY_CUSTOM_DOWNLOADS = "custom_downloads"
        const val KEY_DOWNLOAD_FOLDER_URI = "download_folder_uri"
        const val KEY_USERSCRIPTS = "userscripts"
        const val KEY_NTP_SHORTCUTS = "ntp_shortcuts"
        const val KEY_NTP_NEWS = "ntp_news"
        const val KEY_NTP_TRENDING = "ntp_trending"
        const val KEY_NTP_DOWNLOADS = "ntp_downloads"
        const val KEY_NTP_RECENT = "uniq14_ntp_recent"
        const val KEY_NTP_WALLPAPER = "uniq14_ntp_wallpaper"
        const val KEY_BOTTOM_BAR = "uniq14_bottom_bar"
        const val KEY_AUTO_HIDE = "uniq14_auto_hide_toolbar"
        const val KEY_REMOTE_SUGGESTIONS = "remote_suggestions"
        const val KEY_LOCAL_SUGGESTIONS = "local_suggestions"
        const val KEY_TRANSLATE_PROMPTS = "translate_prompts"
        const val KEY_DOWNLOAD_SORT = "download_sort"
        const val KEY_RECENT_CLOSED = "recently_closed"
        const val KEY_SAVED_GROUPS = "saved_tab_groups"
        const val KEY_RECENT_SEARCHES = "recent_searches"
        const val KEY_BOOKMARKS = "bookmarks"
        const val KEY_READING_LIST = "reading_list"
        const val KEY_PASSWORDS = "saved_passwords"
        const val KEY_SITE_PERMISSIONS = "site_permissions"
        const val STALE_PERMISSION_MS = 30L * 24L * 60L * 60L * 1000L
        const val INACTIVE_TAB_MS = 24L * 60L * 60L * 1000L
        const val RECENT_SEARCH_LIMIT = 10
        const val EXTRA_STANDALONE = "com.uniqbrowser.extra.STANDALONE"
        const val EXTRA_STANDALONE_NAME = "com.uniqbrowser.extra.STANDALONE_NAME"
        const val ACTION_SHORTCUT_PINNED = "com.uniqbrowser.action.SHORTCUT_PINNED"
        const val LEGACY_INSTALL_SHORTCUT = "com.android.launcher.action.INSTALL_SHORTCUT"
        const val HISTORY_LIMIT = 300
        const val MAX_LIVE_TABS = 4
        const val POPUP_PROBE_TIMEOUT_MS = 8000L
        const val THEME_SYSTEM = 0
        const val THEME_LIGHT = 1
        const val THEME_DARK = 2
        const val REQ_DOWNLOAD = 41
        const val REQ_NOTIFY = 42
        const val REQ_SITE_PERMISSION = 43
        const val REQ_DOWNLOAD_FOLDER = 44
        const val REQ_FILE_CHOOSER = 45
        const val REQ_UNLOCK = 46
        const val REQ_VOICE = 48
    }
}
