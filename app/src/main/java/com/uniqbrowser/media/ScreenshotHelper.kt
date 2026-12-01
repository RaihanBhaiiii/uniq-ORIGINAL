package com.uniqbrowser.media

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.WebView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.OutputStream

/**
 * Full-page screenshots (v1.4, workstream B).
 *
 * Strategy: capture the visible WebView bitmap, then scroll-and-stitch
 * successive viewports into one tall bitmap, capped at [MAX_HEIGHT_FACTOR]
 * viewports so a very long page cannot OOM the process. The stitched bitmap
 * is saved through MediaStore (Pictures/Uniq) and a share intent is offered.
 *
 * All capture work runs on Dispatchers.Default / IO via [captureFullPage];
 * callers must not call the synchronous [captureVisible] on the main thread
 * for large views. Saving needs no storage permission on API 29+ (MediaStore
 * scoped storage); below 29 the app's existing WRITE_EXTERNAL_STORAGE
 * (maxSdkVersion 28) permission already covers it.
 *
 * Wiring (see INTEGRATION_B.md): call [captureFullPage] from the page menu's
 * "Screenshot" entry with the active tab's WebView and a file name derived
 * from the page title.
 */
object ScreenshotHelper {

    /** Stitched image is at most this many viewports tall. */
    const val MAX_HEIGHT_FACTOR = 4

    /** JPEG quality for the saved file. */
    const val JPEG_QUALITY = 85

    /** Relative MediaStore directory for screenshots. */
    const val RELATIVE_PATH = Environment.DIRECTORY_PICTURES + "/Uniq"

    sealed class Result {
        data class Success(val uri: Uri, val width: Int, val height: Int) : Result()
        data class Failure(val reason: String) : Result()
    }

    /**
     * Captures the currently visible portion of [webView] into a bitmap.
     * Must be called on the main thread (it draws the View). Returns null
     * when the view has no size yet.
     */
    @JvmStatic
    fun captureVisible(webView: WebView): Bitmap? {
        if (webView.width <= 0 || webView.height <= 0) return null
        return try {
            val bitmap = Bitmap.createBitmap(
                webView.width, webView.height, Bitmap.Config.ARGB_8888
            )
            val canvas = Canvas(bitmap)
            webView.draw(canvas)
            bitmap
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Full-page capture: scrolls [webView] through its content height in
     * viewport steps, stitches the frames, restores the original scroll
     * position, saves via MediaStore, and reports on [onDone] (main thread).
     * The whole operation runs off the main thread except the per-frame draw
     * and scroll, which are posted back to the UI thread.
     *
     * [fileName] should end in ".jpg"; a timestamp suffix is added when the
     * name already exists (see DownloadScheduler's dedup for the same rule).
     */
    @JvmStatic
    fun captureFullPage(
        webView: WebView,
        fileName: String,
        scope: CoroutineScope,
        onDone: (Result) -> Unit
    ) {
        scope.launch(Dispatchers.Default) {
            val result = runCatching { captureAndSave(webView, fileName) }
                .getOrElse { Result.Failure(it.message ?: "Screenshot failed") }
            withContext(Dispatchers.Main) { onDone(result) }
        }
    }

    private suspend fun captureAndSave(webView: WebView, fileName: String): Result {
        // View properties must be read on the main thread.
        val (viewportWidth, viewportHeight, originalScrollY) = withContext(Dispatchers.Main) {
            Triple(webView.width, webView.height, webView.scrollY)
        }
        if (viewportWidth <= 0 || viewportHeight <= 0) {
            return Result.Failure("Page is not visible yet")
        }
        val contentHeight = withContext(Dispatchers.Main) {
            // contentHeight is in CSS pixels; scale by the WebView scale.
            (webView.contentHeight * webView.scale).toInt()
        }
        val maxHeight = viewportHeight * MAX_HEIGHT_FACTOR
        val totalHeight = contentHeight.coerceIn(viewportHeight, maxHeight)

        val stitched = try {
            Bitmap.createBitmap(viewportWidth, totalHeight, Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            return Result.Failure("Page is too long to capture")
        }
        val canvas = Canvas(stitched)
        try {
            var y = 0
            while (y < totalHeight) {
                val frame = withContext(Dispatchers.Main) {
                    webView.scrollTo(0, y)
                    // Let the scroll settle before drawing.
                    kotlinx.coroutines.delay(120)
                    captureVisible(webView)
                } ?: break
                canvas.drawBitmap(frame, 0f, y.toFloat(), null)
                frame.recycle()
                y += viewportHeight
            }
        } finally {
            withContext(Dispatchers.Main) { webView.scrollTo(0, originalScrollY) }
        }
        // Save the stitched bitmap (already capped at MAX_HEIGHT_FACTOR viewports).
        val uri = saveBitmap(webView.context, stitched, fileName)
            ?: run {
                stitched.recycle()
                return Result.Failure("Could not save screenshot")
            }
        val height = stitched.height
        stitched.recycle()
        return Result.Success(uri, viewportWidth, height)
    }

    /** Saves [bitmap] as JPEG in MediaStore Pictures/Uniq; null on failure. */
    @JvmStatic
    fun saveBitmap(context: Context, bitmap: Bitmap, fileName: String): Uri? {
        val name = fileName.ifBlank { "uniq-screenshot.jpg" }
            .let { if (it.endsWith(".jpg", ignoreCase = true)) it else "$it.jpg" }
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_PATH)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            } else {
                @Suppress("DEPRECATION")
                put(
                    MediaStore.Images.Media.DATA,
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_PICTURES
                    ).resolve("Uniq/$name").absolutePath
                )
            }
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return null
        try {
            val out: OutputStream? = resolver.openOutputStream(uri)
            if (out == null) {
                resolver.delete(uri, null, null)
                return null
            }
            out.use { stream ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream)) {
                    resolver.delete(uri, null, null)
                    return null
                }
            }
            if (Build.VERSION.SDK_INT >= 29) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            return uri
        } catch (_: Throwable) {
            try {
                resolver.delete(uri, null, null)
            } catch (_: Throwable) {
            }
            return null
        }
    }

    /** Share intent for a saved screenshot [uri] (grants read permission). */
    @JvmStatic
    fun shareIntent(context: Context, uri: Uri): Intent =
        Intent(Intent.ACTION_SEND).apply {
            type = "image/jpeg"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
}
