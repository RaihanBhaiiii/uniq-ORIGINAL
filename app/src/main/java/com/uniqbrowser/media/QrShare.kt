package com.uniqbrowser.media

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * QR sharing for the current page (v1.4, workstream B).
 *
 * Uses ZXing *core* only ([QRCodeWriter]); there is no Android ZXing
 * dependency and no camera use — this only *generates* a QR bitmap for the
 * URL so another device can scan it. Generation runs on the calling thread,
 * so callers should call [generateQrBitmap] off the main thread for long
 * URLs (it is fast: a 512px code encodes in a few ms).
 *
 * Wiring (see INTEGRATION_B.md): call [showQrShareDialog] from the share /
 * page menu with the active tab's URL. Requires approved dep
 * com.google.zxing:core:3.5.3 (coordinator adds it).
 */
object QrShare {

    /** Default bitmap edge in pixels; large enough to scan from a phone screen. */
    const val DEFAULT_SIZE_PX = 512

    /**
     * Renders [text] (normally a page URL) as a black-on-white QR bitmap, or
     * null when the text cannot be encoded. [sizePx] is the bitmap edge.
     * Uses error-correction level M: readable even if part of the code is
     * obscured, without bloating small URLs.
     */
    @JvmStatic
    fun generateQrBitmap(text: String, sizePx: Int = DEFAULT_SIZE_PX): Bitmap? {
        if (text.isBlank()) return null
        val size = sizePx.coerceIn(128, 2048)
        return try {
            val hints = mapOf(
                EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
                EncodeHintType.MARGIN to 2
            )
            val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            for (y in 0 until size) {
                for (x in 0 until size) {
                    bitmap.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
                }
            }
            bitmap
        } catch (_: Throwable) {
            null
        }
    }

    /** Share intent for [url] (text/plain, chooser-friendly). */
    @JvmStatic
    fun shareIntent(url: String, title: String = ""): Intent =
        Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, url)
            if (title.isNotBlank()) putExtra(Intent.EXTRA_SUBJECT, title)
        }

    /**
     * Dialog showing the QR code for [url] with the URL underneath and a
     * Share button that fires [shareIntent]. Returns false (and shows
     * nothing) when the URL is blank or cannot be encoded.
     * [onShare] defaults to starting a chooser for the share intent.
     */
    @JvmStatic
    fun showQrShareDialog(
        context: Context,
        url: String,
        title: String = "",
        onShare: ((Context, String) -> Unit)? = null
    ): Boolean {
        if (url.isBlank()) return false
        val bitmap = generateQrBitmap(url) ?: return false
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val dark = isDark(context)
        val fg = if (dark) Color.rgb(232, 234, 237) else Color.rgb(32, 33, 36)
        val muted = if (dark) Color.rgb(154, 160, 166) else Color.rgb(95, 99, 104)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
            gravity = android.view.Gravity.CENTER_HORIZONTAL
        }
        root.addView(ImageView(context).apply {
            setImageBitmap(bitmap)
            // White backing so the code scans on a dark theme too.
            setBackgroundColor(Color.WHITE)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }, LinearLayout.LayoutParams(dp(240), dp(240)))
        root.addView(TextView(context).apply {
            text = title.ifBlank { url }
            textSize = 14f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
        })
        root.addView(TextView(context).apply {
            text = "Scan with another device to open this page"
            textSize = 12f
            setTextColor(muted)
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(4), 0, 0)
        })
        AlertDialog.Builder(context)
            .setTitle("Share as QR code")
            .setView(root)
            .setPositiveButton("Share") { _, _ ->
                if (onShare != null) onShare(context, url)
                else context.startActivity(
                    Intent.createChooser(shareIntent(url, title), "Share link")
                )
            }
            .setNegativeButton("Close", null)
            .show()
        return true
    }

    private fun isDark(context: Context): Boolean {
        val mode = context.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK
        return mode == android.content.res.Configuration.UI_MODE_NIGHT_YES
    }
}
