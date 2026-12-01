package com.uniqbrowser.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Workstream A — ErrorStates (Uniq v1.4).
 *
 * Builders for better load-error and empty-state views. They take colours
 * and text as parameters (the caller passes its current theme colours) and
 * return a plain [LinearLayout] the caller can drop into `pageArea` or any
 * other container. The retry action is a caller-supplied callback — this
 * file never touches a WebView or a tab.
 *
 * Error copy is deliberately specific: "offline" (no connection), "DNS
 * failure" (name did not resolve), "blocked" (page blocked by policy) and a
 * generic fallback. Use [classify] to pick the kind from a WebView error
 * description, or pass the kind directly.
 */
object ErrorStates {

    enum class ErrorKind {
        OFFLINE,
        DNS,
        BLOCKED,
        GENERIC
    }

    data class Colors(val bg: Int, val fg: Int, val muted: Int, val accent: Int)

    /**
     * Classify a load failure. [isOffline] comes from the caller's own
     * connectivity check; [detail] is the WebView error description
     * (e.g. "net::ERR_NAME_NOT_RESOLVED").
     */
    fun classify(detail: String, isOffline: Boolean): ErrorKind {
        if (isOffline) return ErrorKind.OFFLINE
        val d = detail.uppercase()
        return when {
            "ERR_NAME_NOT_RESOLVED" in d || "ERR_DNS" in d ||
                "NAME_NOT_RESOLVED" in d || "UNKNOWN_HOST" in d -> ErrorKind.DNS
            "ERR_BLOCKED" in d || "ERR_ACCESS_DENIED" in d ||
                "BLOCKED" in d -> ErrorKind.BLOCKED
            "ERR_INTERNET_DISCONNECTED" in d || "ERR_NETWORK_CHANGED" in d ||
                "NO_INTERNET" in d -> ErrorKind.OFFLINE
            else -> ErrorKind.GENERIC
        }
    }

    /** Title / detail / glyph per kind. */
    fun copyFor(kind: ErrorKind): Triple<String, String, String> = when (kind) {
        ErrorKind.OFFLINE -> Triple(
            "You're offline",
            "Check your connection, then try again. Pages you've already opened stay available offline.",
            "\uD83D\uDCE1" // 📡 — glyph only; no image asset needed
        )
        ErrorKind.DNS -> Triple(
            "This site can't be reached",
            "The address didn't resolve to a server. Check the spelling, or try a search for the site instead.",
            "\uD83D\uDD0D" // 🔍
        )
        ErrorKind.BLOCKED -> Triple(
            "This page is blocked",
            "Uniq or your network blocked this page. If you trust it, check your ad-blocking and site settings.",
            "\uD83D\uDEAB" // 🚫
        )
        ErrorKind.GENERIC -> Triple(
            "This page didn't load",
            "Something went wrong while loading. Check your connection and try again.",
            "\u26A0\uFE0F" // ⚠️
        )
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    private fun roundedRect(color: Int, radiusDp: Float, context: Context): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radiusDp * context.resources.displayMetrics.density
        }

    /**
     * Full load-error view: glyph, title, detail, failing URL and a retry
     * button. [onRetry] is invoked when the button is tapped.
     */
    fun buildLoadError(
        context: Context,
        kind: ErrorKind,
        failingUrl: String,
        detail: String,
        colors: Colors,
        onRetry: () -> Unit
    ): LinearLayout {
        val (title, body, glyph) = copyFor(kind)
        val page = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(colors.bg)
            setPadding(dp(context, 32), dp(context, 24), dp(context, 32), dp(context, 24))
        }
        page.addView(TextView(context).apply {
            text = glyph
            textSize = 40f
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-1, -2))
        page.addView(TextView(context).apply {
            text = title
            textSize = 20f
            setTextColor(colors.fg)
            gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            setPadding(0, dp(context, 12), 0, 0)
        }, LinearLayout.LayoutParams(-1, -2))
        page.addView(TextView(context).apply {
            text = detail.ifBlank { body }
            textSize = 14f
            setTextColor(colors.muted)
            gravity = Gravity.CENTER
            setPadding(0, dp(context, 10), 0, 0)
        }, LinearLayout.LayoutParams(-1, -2))
        if (failingUrl.isNotBlank()) {
            page.addView(TextView(context).apply {
                text = failingUrl
                textSize = 12f
                setTextColor(colors.muted)
                gravity = Gravity.CENTER
                setSingleLine(true)
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                setPadding(0, dp(context, 6), 0, 0)
            }, LinearLayout.LayoutParams(-1, -2))
        }
        val retry = TextView(context).apply {
            text = "Try again"
            textSize = 15f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            background = roundedRect(colors.accent, 22f, context)
            setPadding(dp(context, 24), dp(context, 12), dp(context, 24), dp(context, 12))
            isClickable = true
            isFocusable = true
            setOnClickListener { onRetry() }
        }
        page.addView(retry, LinearLayout.LayoutParams(-2, -2).apply {
            topMargin = dp(context, 20)
            gravity = Gravity.CENTER_HORIZONTAL
        })
        return page
    }

    /**
     * Empty-state view for lists with nothing in them yet (no bookmarks,
     * no history, no downloads, empty reading list). No retry button — an
     * optional [actionLabel]/[onAction] pair adds one (e.g. "Browse" /
     * "Clear").
     */
    fun buildEmptyState(
        context: Context,
        glyph: String,
        title: String,
        detail: String,
        colors: Colors,
        actionLabel: String? = null,
        onAction: (() -> Unit)? = null
    ): LinearLayout {
        val page = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(colors.bg)
            setPadding(dp(context, 32), dp(context, 24), dp(context, 32), dp(context, 24))
        }
        page.addView(TextView(context).apply {
            text = glyph
            textSize = 40f
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-1, -2))
        page.addView(TextView(context).apply {
            text = title
            textSize = 18f
            setTextColor(colors.fg)
            gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            setPadding(0, dp(context, 12), 0, 0)
        }, LinearLayout.LayoutParams(-1, -2))
        page.addView(TextView(context).apply {
            text = detail
            textSize = 14f
            setTextColor(colors.muted)
            gravity = Gravity.CENTER
            setPadding(0, dp(context, 8), 0, 0)
        }, LinearLayout.LayoutParams(-1, -2))
        if (!actionLabel.isNullOrBlank() && onAction != null) {
            page.addView(TextView(context).apply {
                text = actionLabel
                textSize = 14f
                setTextColor(colors.accent)
                gravity = Gravity.CENTER
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setPadding(dp(context, 16), dp(context, 10), dp(context, 16), dp(context, 10))
                isClickable = true
                isFocusable = true
                setOnClickListener { onAction() }
            }, LinearLayout.LayoutParams(-2, -2).apply {
                topMargin = dp(context, 16)
                gravity = Gravity.CENTER_HORIZONTAL
            })
        }
        return page
    }
}
