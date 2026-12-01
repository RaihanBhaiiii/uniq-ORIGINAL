package com.uniqbrowser.anim

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import com.airbnb.lottie.LottieAnimationView
import com.uniqbrowser.BrowserActivity
import com.uniqbrowser.sync.ProfileStore

/**
 * Workstream A — SplashScreen (Uniq v1.4).
 *
 * Lightweight launch screen: plays `assets/uniq_splash.json` in a
 * LottieAnimationView, then hands off to [BrowserActivity]. It never blocks
 * startup for more than [MAX_SPLASH_MS] (900 ms); it finishes earlier when
 * the animation ends, after a [MIN_SPLASH_MS] floor so the splash is not a
 * flicker. Any Lottie failure (missing/corrupt composition) falls back to
 * [GradientUView], a static gradient "U" drawn on Canvas — the splash can
 * never crash startup.
 *
 * Manifest wiring (see INTEGRATION_A.md): this activity takes the
 * MAIN/LAUNCHER intent-filter from BrowserActivity. The original launch
 * intent (VIEW data, extras) is forwarded unchanged to BrowserActivity.
 */
class SplashScreen : Activity() {

    companion object {
        /** Hard ceiling: startup is never delayed longer than this. */
        const val MAX_SPLASH_MS = 900L
        /** Floor so a fast load still shows the mark briefly. */
        const val MIN_SPLASH_MS = 350L
        const val SPLASH_ASSET = "uniq_splash.json"

        /** v1.4 pref: show the splash screen at launch (default true). */
        const val KEY_SHOW_SPLASH = "uniq14_show_splash"
    }

    private val handler = Handler(Looper.getMainLooper())
    private val startedAtMs = SystemClock.uptimeMillis()
    private var finished = false
    private var animationEnded = false
    private var fallbackShown = false

    private val finishRunnable = Runnable { finishToBrowser() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Opt-out: if the user disabled the splash, go straight through.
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

        val night = (resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val root = FrameLayout(this).apply {
            setBackgroundColor(if (night) Color.rgb(32, 33, 36) else Color.WHITE)
        }
        val lottieView = LottieAnimationView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                dp(200), dp(200), Gravity.CENTER
            )
        }
        root.addView(lottieView)
        setContentView(root)

        var compositionOk = false
        try {
            lottieView.setAnimation(SPLASH_ASSET)
            lottieView.addLottieOnCompositionLoadedListener { compositionOk = true }
            // Lottie 6.6.7 LottieAnimationView has no addFailureListener; failure
            // is handled by the 400ms compositionOk timeout below + try/catch.
            lottieView.addAnimatorListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    animationEnded = true
                    finishToBrowser()
                }
            })
            lottieView.playAnimation()
        } catch (_: Throwable) {
            showFallback(root, lottieView)
        }

        // If the composition never loads (and no failure fires), the fallback
        // still appears and the hard timeout below still finishes us.
        handler.postDelayed({
            if (!compositionOk && !fallbackShown) showFallback(root, lottieView)
        }, 400L)

        handler.postDelayed(finishRunnable, MAX_SPLASH_MS)
    }

    private fun showFallback(root: FrameLayout, lottieView: LottieAnimationView) {
        if (fallbackShown || finished) return
        fallbackShown = true
        try {
            root.removeView(lottieView)
        } catch (_: Throwable) {
        }
        root.addView(
            GradientUView(this),
            FrameLayout.LayoutParams(dp(200), dp(200), Gravity.CENTER)
        )
    }

    private fun finishToBrowser() {
        if (finished) return
        val elapsed = SystemClock.uptimeMillis() - startedAtMs
        if (animationEnded && elapsed < MIN_SPLASH_MS) {
            handler.postDelayed(finishRunnable, MIN_SPLASH_MS - elapsed)
            return
        }
        finished = true
        handler.removeCallbacks(finishRunnable)
        val incoming = intent
        val next = Intent(this, BrowserActivity::class.java).apply {
            data = incoming?.data
            incoming?.extras?.let { putExtras(it) }
            // BrowserActivity is singleTop; a plain start is enough.
            addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        try {
            startActivity(next)
        } catch (_: Throwable) {
            // Last resort: never trap the user on the splash.
            try {
                startActivity(Intent(this, BrowserActivity::class.java))
            } catch (_: Throwable) {
            }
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

/**
 * Static fallback for the splash: a blue gradient "U" drawn on Canvas.
 * Used when the Lottie composition fails to load, so startup never depends
 * on the animation asset.
 */
class GradientUView @JvmOverloads constructor(
    context: Context,
    attrs: android.util.AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val path = Path()
    private var gradient: LinearGradient? = null
    private var lastW = 0
    private var lastH = 0

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        lastW = w
        lastH = h
        gradient = LinearGradient(
            0f, 0f, w.toFloat(), h.toFloat(),
            intArrayOf(Color.rgb(26, 115, 232), Color.rgb(138, 180, 248)),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
        buildPath(w, h)
    }

    private fun buildPath(w: Int, h: Int) {
        val left = w * 0.14f
        val right = w * 0.86f
        val top = h * 0.12f
        val bottom = h * 0.88f
        val innerLeft = w * 0.36f
        val innerRight = w * 0.64f
        val innerBottom = h * 0.62f
        // Thick "U" as a single closed polygon: left arm down, bowl across,
        // right arm up, then back down the inner edge and across the bowl.
        path.reset()
        path.moveTo(left, top)
        path.lineTo(left, bottom)
        path.lineTo(right, bottom)
        path.lineTo(right, top)
        path.lineTo(innerRight, top)
        path.lineTo(innerRight, innerBottom)
        path.lineTo(innerLeft, innerBottom)
        path.lineTo(innerLeft, top)
        path.close()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (lastW <= 0 || lastH <= 0) return
        paint.shader = gradient
        canvas.drawPath(path, paint)
        // Small expanding halo ring, drawn once (static fallback, no animator).
        val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f * resources.displayMetrics.density
            color = Color.rgb(26, 115, 232)
            alpha = 60
        }
        val r = (minOf(lastW, lastH) * 0.48f)
        canvas.drawCircle(lastW / 2f, lastH / 2f, r, halo)
    }
}
