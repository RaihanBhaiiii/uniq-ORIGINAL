package com.uniqbrowser.media

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Built-in PDF viewer (v1.4, workstream B).
 *
 * Renders a PDF [File] or content [Uri] page by page with
 * [PdfRenderer] (framework, API 21+ — safe on minSdk 24) into ImageViews
 * inside a ScrollView, with Previous / Next navigation and a page counter.
 * Rendering happens on Dispatchers.IO; only one page bitmap is held at a
 * time in the simple single-page mode ([buildViewerPanel]), which keeps
 * memory bounded on long documents. The caller owns closing: [close] must
 * be called (e.g. when the panel is dismissed) to release the renderer and
 * its file descriptor.
 *
 * Wiring (see INTEGRATION_B.md): when a download/navigation ends in a
 * `.pdf` file, offer "Open in Uniq" — build the panel with
 * [buildViewerPanel] and show it in the overlay the way the existing panels
 * do. No new manifest entries are needed.
 */
class PdfViewer private constructor(
    private val renderer: PdfRenderer,
    private val pfd: ParcelFileDescriptor?,
    private val displayName: String
) {

    val pageCount: Int get() = renderer.pageCount

    companion object {
        /** Max rendered page edge in pixels; balances legibility vs memory. */
        const val MAX_PAGE_EDGE_PX = 2048

        /** Opens [file] for viewing, or null when it is not a readable PDF. */
        @JvmStatic
        fun openFile(file: File): PdfViewer? {
            if (!file.isFile || !file.canRead()) return null
            return try {
                val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                val renderer = PdfRenderer(pfd)
                PdfViewer(renderer, pfd, file.name)
            } catch (_: Throwable) {
                null
            }
        }

        /** Opens a content [uri] for viewing, or null when it cannot be read. */
        @JvmStatic
        fun openUri(context: Context, uri: Uri): PdfViewer? {
            return try {
                val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return null
                val renderer = PdfRenderer(pfd)
                PdfViewer(renderer, pfd, uri.lastPathSegment ?: "document.pdf")
            } catch (_: Throwable) {
                null
            }
        }

        /** True when the device can render PDFs (always true on minSdk 24). */
        @JvmStatic
        fun isSupported(): Boolean = Build.VERSION.SDK_INT >= 21
    }

    /**
     * Renders page [index] (0-based) into a bitmap-backed ImageView on the
     * calling scope. Returns null for an out-of-range page or a render
     * failure. Must be called off the main thread for large pages; the
     * returned ImageView is safe to attach on the main thread.
     */
    suspend fun renderPage(context: Context, index: Int): ImageView? {
        if (index !in 0 until renderer.pageCount) return null
        val bitmap = withContext(Dispatchers.IO) {
            try {
                renderer.openPage(index).use { page ->
                    val scale = MAX_PAGE_EDGE_PX.toFloat() /
                        maxOf(page.width, page.height).coerceAtLeast(1)
                    val width = (page.width * scale).toInt().coerceAtLeast(1)
                    val height = (page.height * scale).toInt().coerceAtLeast(1)
                    val bmp = android.graphics.Bitmap.createBitmap(
                        width, height, android.graphics.Bitmap.Config.ARGB_8888
                    )
                    bmp.eraseColor(Color.WHITE)
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bmp
                }
            } catch (_: Throwable) {
                null
            }
        } ?: return null
        return ImageView(context).apply { setImageBitmap(bitmap) }
    }

    /**
     * Builds the viewer panel: title, page counter, Previous/Next buttons,
     * and a ScrollView showing one page at a time. [scope] renders pages in
     * the background; [onClose] runs when the Close button is tapped (the
     * caller should also call [close] and remove the panel). The panel is
     * self-contained programmatic Views; colours follow the system night mode.
     */
    fun buildViewerPanel(
        context: Context,
        scope: CoroutineScope,
        onClose: (() -> Unit)? = null
    ): View {
        val dark = isDark(context)
        val fg = if (dark) Color.rgb(232, 234, 237) else Color.rgb(32, 33, 36)
        val muted = if (dark) Color.rgb(154, 160, 166) else Color.rgb(95, 99, 104)
        val bg = if (dark) Color.rgb(32, 33, 36) else Color.WHITE
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        var currentPage = 0
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        panel.addView(TextView(context).apply {
            text = displayName
            textSize = 17f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        val counter = TextView(context).apply {
            textSize = 13f
            setTextColor(muted)
            setPadding(0, dp(4), 0, dp(8))
        }
        panel.addView(counter)

        val scroll = ScrollView(context)
        val pageHolder = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        scroll.addView(pageHolder)
        panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        fun updateCounter() {
            counter.text = if (pageCount == 0) "Empty document"
            else "Page ${currentPage + 1} of $pageCount"
        }

        fun showPage(index: Int) {
            if (pageCount == 0) {
                updateCounter()
                return
            }
            currentPage = index.coerceIn(0, pageCount - 1)
            updateCounter()
            scope.launch {
                val view = renderPage(context, currentPage)
                withContext(Dispatchers.Main) {
                    pageHolder.removeAllViews()
                    if (view != null) pageHolder.addView(view)
                    scroll.scrollTo(0, 0)
                }
            }
        }

        val nav = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
        }
        val prev = Button(context).apply {
            text = "Previous"
            setOnClickListener { showPage(currentPage - 1) }
        }
        val next = Button(context).apply {
            text = "Next"
            setOnClickListener { showPage(currentPage + 1) }
        }
        val close = Button(context).apply {
            text = "Close"
            setOnClickListener { onClose?.invoke() }
        }
        nav.addView(prev, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
        nav.addView(next, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
        nav.addView(close)
        panel.addView(nav)

        showPage(0)
        return panel
    }

    /** Releases the renderer and its file descriptor. Call exactly once. */
    fun close() {
        try {
            renderer.close()
        } catch (_: Throwable) {
        }
        try {
            pfd?.close()
        } catch (_: Throwable) {
        }
    }

    private fun isDark(context: Context): Boolean {
        val mode = context.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK
        return mode == android.content.res.Configuration.UI_MODE_NIGHT_YES
    }
}
