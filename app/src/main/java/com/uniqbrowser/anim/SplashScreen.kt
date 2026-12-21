package com.uniqbrowser.anim

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.FrameLayout
import android.widget.ImageView
import com.uniqbrowser.BrowserActivity
import com.uniqbrowser.R
import com.uniqbrowser.sync.ProfileStore

/** Brief branded launch screen that always hands off to the browser promptly. */
class SplashScreen : Activity() {
    companion object {
        const val MAX_SPLASH_MS = 650L
        const val KEY_SHOW_SPLASH = "uniq14_show_splash"
    }

    private val handler = Handler(Looper.getMainLooper())
    private var finished = false
    private val finishRunnable = Runnable { finishToBrowser() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val showSplash = try {
            ProfileStore.prefs(this).getBoolean(MotionKit.KEY_ANIMATIONS_ENABLED, true) &&
                ProfileStore.prefs(this).getBoolean(KEY_SHOW_SPLASH, true)
        } catch (_: Throwable) {
            true
        }
        if (!showSplash) {
            finishToBrowser()
            return
        }
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val root = FrameLayout(this).apply {
            setBackgroundColor(if (night) Color.rgb(32, 33, 36) else Color.WHITE)
        }
        val mark = ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = getString(R.string.app_name)
        }
        root.addView(mark, FrameLayout.LayoutParams(dp(176), dp(176), android.view.Gravity.CENTER))
        setContentView(root)
        handler.postDelayed(finishRunnable, MAX_SPLASH_MS)
    }

    private fun finishToBrowser() {
        if (finished) return
        finished = true
        handler.removeCallbacks(finishRunnable)
        val incoming = intent
        val next = Intent(this, BrowserActivity::class.java).apply {
            data = incoming?.data
            incoming?.extras?.let { putExtras(it) }
            addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        try {
            startActivity(next)
        } catch (_: Throwable) {
            try { startActivity(Intent(this, BrowserActivity::class.java)) } catch (_: Throwable) { }
        }
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    override fun onDestroy() {
        handler.removeCallbacks(finishRunnable)
        super.onDestroy()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
