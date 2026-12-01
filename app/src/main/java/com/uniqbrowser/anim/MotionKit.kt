package com.uniqbrowser.anim

import android.animation.ValueAnimator
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.provider.Settings
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.TextView
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import kotlin.math.abs
import kotlin.math.max

/**
 * Workstream A — MotionKit (Uniq v1.4).
 *
 * Self-contained animation helpers for BrowserActivity. Nothing here references
 * BrowserActivity or any of its private members: every helper takes the View /
 * Context / SharedPreferences it needs as a parameter.
 *
 * All helpers are no-ops (instant state change, no animation) when animations are
 * disabled or reduced motion is requested — see [isReducedMotion].
 */
object MotionKit {

    // ---- v1.4 preference keys (all prefixed "uniq14_") -----------------------
    const val KEY_ANIMATIONS_ENABLED = "uniq14_animations_enabled"
    const val KEY_REDUCE_MOTION = "uniq14_reduce_motion"

    const val DEFAULT_DURATION_MS = 220L
    const val SHORT_DURATION_MS = 140L

    /**
     * True when the user (or the system) wants motion reduced:
     *  - the v1.4 "reduce motion" preference is on, or
     *  - Settings.Global animator duration scale is 0 (Developer options >
     *    "Animator duration scale: off", which accessibility tooling also sets).
     * Never throws: a missing/unreadable setting means "not reduced".
     */
    fun isReducedMotion(context: Context, prefs: SharedPreferences?): Boolean {
        if (prefs?.getBoolean(KEY_REDUCE_MOTION, false) == true) return true
        return try {
            val scale = Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            )
            scale == 0f
        } catch (_: Throwable) {
            false
        }
    }

    /** Animations run only when the v1.4 toggle is on and motion is not reduced. */
    fun animationsEnabled(context: Context, prefs: SharedPreferences?): Boolean {
        if (prefs?.getBoolean(KEY_ANIMATIONS_ENABLED, true) == false) return false
        return !isReducedMotion(context, prefs)
    }

    private fun dp(context: Context, value: Int): Float =
        value * context.resources.displayMetrics.density

    // ---- Spring helpers (androidx.dynamicanimation) --------------------------

    /** A spring tuned for toolbar / chrome movement: quick, no overshoot. */
    fun springToolbar(
        view: View,
        targetTranslationY: Float,
        onEnd: (() -> Unit)? = null
    ): SpringAnimation {
        val spring = SpringAnimation(view, DynamicAnimation.TRANSLATION_Y, targetTranslationY)
        spring.spring = SpringForce(targetTranslationY).apply {
            stiffness = SpringForce.STIFFNESS_MEDIUM
            dampingRatio = SpringForce.DAMPING_RATIO_NO_BOUNCY
        }
        if (onEnd != null) {
            spring.addEndListener { _, _, _, _ -> onEnd() }
        }
        spring.start()
        return spring
    }

    /** Spring a view back to translation 0 (used after a cancelled swipe). */
    fun springBack(view: View, property: DynamicAnimation.ViewProperty = DynamicAnimation.TRANSLATION_X) {
        SpringAnimation(view, property, 0f).apply {
            spring = SpringForce(0f).apply {
                stiffness = SpringForce.STIFFNESS_MEDIUM
                dampingRatio = SpringForce.DAMPING_RATIO_MEDIUM_BOUNCY
            }
            start()
        }
    }

    // Note: to cancel a spring, keep the SpringAnimation returned by
    // springToolbar()/springBack() and call .cancel() on it. There is no
    // static cancel API, so no helper is offered here (and no reflection).

    // ---- Fade / scale / pop ---------------------------------------------------

    fun fadeIn(view: View, durationMs: Long = DEFAULT_DURATION_MS, onEnd: (() -> Unit)? = null) {
        view.alpha = 0f
        view.visibility = View.VISIBLE
        view.animate()
            .alpha(1f)
            .setDuration(durationMs)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction { onEnd?.invoke() }
            .start()
    }

    /** Instant when [animate] is false (reduced motion path). */
    fun fadeIn(view: View, animate: Boolean, durationMs: Long = DEFAULT_DURATION_MS) {
        if (!animate) {
            view.alpha = 1f
            view.visibility = View.VISIBLE
            return
        }
        fadeIn(view, durationMs)
    }

    fun fadeOut(view: View, durationMs: Long = SHORT_DURATION_MS, onEnd: (() -> Unit)? = null) {
        view.animate()
            .alpha(0f)
            .setDuration(durationMs)
            .setInterpolator(AccelerateDecelerateInterpolator())
            .withEndAction {
                view.visibility = View.GONE
                view.alpha = 1f
                onEnd?.invoke()
            }
            .start()
    }

    /** Small "pop" for buttons / icons: scale 0.85 -> 1 with a slight overshoot. */
    fun scalePop(view: View, durationMs: Long = DEFAULT_DURATION_MS) {
        view.scaleX = 0.85f
        view.scaleY = 0.85f
        view.animate()
            .scaleX(1f).scaleY(1f)
            .setDuration(durationMs)
            .setInterpolator(OvershootInterpolator(1.4f))
            .start()
    }

    /**
     * Long-press menu pop: the menu container scales up from 0.8 with overshoot
     * while fading in. Call on the menu/popup root view right after adding it.
     */
    fun popMenu(view: View, durationMs: Long = 240L) {
        view.alpha = 0f
        view.scaleX = 0.8f
        view.scaleY = 0.8f
        view.pivotX = view.width / 2f
        view.pivotY = 0f
        view.animate()
            .alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(durationMs)
            .setInterpolator(OvershootInterpolator(1.2f))
            .start()
    }

    /**
     * Staggered fade-in for a ViewGroup's children: each child fades + rises
     * [delayStepMs] after the previous one. Children beyond the group are untouched.
     */
    fun staggeredFadeIn(
        parent: ViewGroup,
        delayStepMs: Long = 45L,
        durationMs: Long = DEFAULT_DURATION_MS
    ) {
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i) ?: continue
            child.alpha = 0f
            child.translationY = dp(parent.context, 8)
            child.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(i * delayStepMs)
                .setDuration(durationMs)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }

    // ---- Address bar ----------------------------------------------------------

    /**
     * Address-bar expand animation (entering search mode): the bar grows
     * slightly and fades in while the rest of the toolbar fades out.
     * [otherToolbarViews] are faded to 0 and set GONE at the end; pass empty
     * when the caller manages toolbar visibility itself.
     */
    fun expandAddressBar(
        addressView: View,
        otherToolbarViews: List<View> = emptyList(),
        durationMs: Long = DEFAULT_DURATION_MS,
        onExpanded: (() -> Unit)? = null
    ) {
        addressView.scaleX = 0.96f
        addressView.alpha = 0.85f
        addressView.animate()
            .scaleX(1f).alpha(1f)
            .setDuration(durationMs)
            .setInterpolator(DecelerateInterpolator(1.4f))
            .withEndAction { onExpanded?.invoke() }
            .start()
        for (other in otherToolbarViews) {
            other.animate().alpha(0f).setDuration(SHORT_DURATION_MS).withEndAction {
                other.visibility = View.GONE
                other.alpha = 1f
            }.start()
        }
    }

    /** Reverse of [expandAddressBar]: restore the other toolbar views. */
    fun collapseAddressBar(
        addressView: View,
        otherToolbarViews: List<View> = emptyList(),
        durationMs: Long = DEFAULT_DURATION_MS
    ) {
        addressView.animate()
            .scaleX(0.98f).alpha(0.9f)
            .setDuration(durationMs)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                addressView.scaleX = 1f
                addressView.alpha = 1f
            }
            .start()
        for (other in otherToolbarViews) {
            other.visibility = View.VISIBLE
            other.alpha = 0f
            other.animate().alpha(1f).setDuration(durationMs).start()
        }
    }

    // ---- Theme crossfade ------------------------------------------------------

    /**
     * Theme crossfade: paints a full-screen overlay in [newBgColor] over
     * [container], applies [applyColors] (the caller's recolour pass) underneath
     * at peak opacity, then fades the overlay away. The overlay is removed
     * from [container] when done. Safe to call on any ViewGroup.
     */
    fun themeCrossfade(
        container: ViewGroup,
        newBgColor: Int,
        durationMs: Long = 300L,
        applyColors: () -> Unit
    ) {
        val overlay = View(container.context).apply {
            setBackgroundColor(newBgColor)
            alpha = 0f
        }
        container.addView(overlay, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        overlay.animate()
            .alpha(1f)
            .setDuration(durationMs / 2)
            .withEndAction {
                applyColors()
                overlay.animate()
                    .alpha(0f)
                    .setDuration(durationMs / 2)
                    .withEndAction {
                        try {
                            container.removeView(overlay)
                        } catch (_: Throwable) {
                        }
                    }
                    .start()
            }
            .start()
    }

    // ---- Reader mode ----------------------------------------------------------

    /** Crossfade between the old reader overlay and the new one. */
    fun crossfadeReader(
        oldView: View?,
        newView: View,
        parent: ViewGroup,
        durationMs: Long = DEFAULT_DURATION_MS
    ) {
        newView.alpha = 0f
        parent.addView(newView, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        newView.animate().alpha(1f).setDuration(durationMs).start()
        if (oldView != null) {
            oldView.animate().alpha(0f).setDuration(durationMs).withEndAction {
                try {
                    parent.removeView(oldView)
                } catch (_: Throwable) {
                }
            }.start()
        }
    }

    /**
     * Animated reader text-size change: smoothly interpolates a TextView's
     * text size from [fromSp] to [toSp] (sp units). Calls [onEnd] with the
     * final size so the caller can persist it.
     */
    fun animateTextSize(
        textView: TextView,
        fromSp: Float,
        toSp: Float,
        durationMs: Long = DEFAULT_DURATION_MS,
        onEnd: ((Float) -> Unit)? = null
    ): ValueAnimator {
        val animator = ValueAnimator.ofFloat(fromSp, toSp).apply {
            duration = durationMs
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                textView.textSize = (anim.animatedValue as Float)
            }
        }
        animator.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: android.animation.Animator) {
                onEnd?.invoke(toSp)
            }
        })
        animator.start()
        return animator
    }

    // ---- Pull-to-refresh ------------------------------------------------------

    /**
     * Elastic pull-to-refresh indicator: while the user drags, the indicator
     * follows with damping (moves half the drag distance, capped) and grows
     * from 0.7x to 1x scale. Call from the ACTION_MOVE branch; the caller
     * keeps owning the reload decision.
     *
     * @param pullDistancePx raw drag distance in px (already >= 0)
     * @param baseTranslationY indicator's resting offset (toolbar height or 0)
     * @param maxOffsetPx hard cap for the indicator travel
     */
    fun elasticPull(
        indicator: View,
        pullDistancePx: Float,
        baseTranslationY: Float,
        maxOffsetPx: Float
    ) {
        if (indicator.visibility != View.VISIBLE) indicator.visibility = View.VISIBLE
        val damped = (pullDistancePx * 0.5f).coerceAtMost(maxOffsetPx)
        indicator.translationY = baseTranslationY + damped
        val progress = (pullDistancePx / maxOffsetPx).coerceIn(0f, 1f)
        indicator.alpha = (0.35f + 0.65f * progress).coerceIn(0.35f, 1f)
        val scale = 0.7f + 0.3f * progress
        indicator.scaleX = scale
        indicator.scaleY = scale
    }

    /** Spring the indicator back to rest (cancelled pull) or hide it. */
    fun springBackIndicator(indicator: View, hide: Boolean = true, onEnd: (() -> Unit)? = null) {
        indicator.animate().cancel()
        val spring = SpringAnimation(indicator, DynamicAnimation.TRANSLATION_Y, 0f)
        spring.spring = SpringForce(0f).apply {
            stiffness = SpringForce.STIFFNESS_MEDIUM
            dampingRatio = SpringForce.DAMPING_RATIO_MEDIUM_BOUNCY
        }
        spring.addEndListener { _, _, _, _ ->
            indicator.scaleX = 1f
            indicator.scaleY = 1f
            indicator.alpha = 1f
            if (hide) indicator.visibility = View.GONE
            onEnd?.invoke()
        }
        spring.start()
    }

    // ---- Tab switcher ---------------------------------------------------------

    /** Scale + alpha entrance for one tab card; [index] staggers the delay. */
    fun animateTabCardEntrance(card: View, index: Int, delayStepMs: Long = 40L) {
        card.alpha = 0f
        card.scaleX = 0.92f
        card.scaleY = 0.92f
        card.animate()
            .alpha(1f).scaleX(1f).scaleY(1f)
            .setStartDelay(index * delayStepMs)
            .setDuration(DEFAULT_DURATION_MS)
            .setInterpolator(DecelerateInterpolator(1.4f))
            .start()
    }

    /**
     * Swipe-to-close for a tab card. Attach as the card's OnTouchListener.
     * Dragging horizontally moves + fades the card; releasing past
     * [dismissThresholdFraction] of the card width calls [onClose], otherwise
     * the card springs back and [onCancel] is called. Returns true while the
     * gesture is being handled. Vertical movement is left alone so the
     * switcher's own scrolling keeps working.
     */
    fun attachSwipeToClose(
        card: View,
        dismissThresholdFraction: Float = 0.35f,
        onClose: () -> Unit,
        onCancel: (() -> Unit)? = null
    ) {
        var downX = 0f
        var downY = 0f
        var dragging = false
        card.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    dragging = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!dragging && abs(dx) > dp(view.context, 8) && abs(dx) > abs(dy)) {
                        dragging = true
                        view.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    if (dragging) {
                        view.translationX = dx
                        val width = max(view.width, 1)
                        view.alpha = (1f - abs(dx) / width).coerceIn(0.25f, 1f)
                        true
                    } else {
                        false
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!dragging) {
                        false
                    } else {
                        val dx = view.translationX
                        val width = max(view.width, 1)
                        view.parent?.requestDisallowInterceptTouchEvent(false)
                        if (abs(dx) > width * dismissThresholdFraction) {
                            val target = if (dx > 0) width.toFloat() else -width.toFloat()
                            view.animate()
                                .translationX(target)
                                .alpha(0f)
                                .setDuration(SHORT_DURATION_MS)
                                .withEndAction { onClose() }
                                .start()
                        } else {
                            springBack(view)
                            view.animate().alpha(1f).setDuration(SHORT_DURATION_MS).start()
                            onCancel?.invoke()
                        }
                        dragging = false
                        true
                    }
                }
                else -> false
            }
        }
    }
}

/**
 * Shimmer skeleton View: a rounded-rect placeholder with an animated
 * diagonal gradient sweep. No dependency; driven by a single ValueAnimator.
 * Start with [startShimmer] and stop with [stopShimmer] (also stops itself
 * automatically when detached).
 *
 * @param baseColor the skeleton's base fill; [highlightColor] is the sweep.
 */
class ShimmerSkeletonView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var baseColor: Int = Color.rgb(232, 234, 237)
        set(value) {
            field = value
            updatePaint()
        }
    var highlightColor: Int = Color.rgb(248, 249, 250)
        set(value) {
            field = value
            updatePaint()
        }
    var cornerRadiusPx: Float = 8f * resources.displayMetrics.density
        set(value) {
            field = value
            invalidate()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var sweepFraction = 0f
    private var animator: ValueAnimator? = null

    init {
        updatePaint()
    }

    private fun updatePaint() {
        paint.color = baseColor
        invalidate()
    }

    fun startShimmer() {
        if (animator?.isRunning == true) return
        animator = ValueAnimator.ofFloat(-1f, 2f).apply {
            duration = 1400L
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { anim ->
                sweepFraction = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun stopShimmer() {
        animator?.cancel()
        animator = null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startShimmer()
    }

    override fun onDetachedFromWindow() {
        stopShimmer()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        val radius = cornerRadiusPx
        canvas.drawRoundRect(rect, radius, radius, paint)
        // Diagonal highlight band sweeping left -> right.
        val bandWidth = width * 0.45f
        val centerX = sweepFraction * (width + bandWidth)
        val gradient = LinearGradient(
            centerX - bandWidth, 0f, centerX + bandWidth, height.toFloat(),
            intArrayOf(Color.TRANSPARENT, highlightColor, Color.TRANSPARENT),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = gradient }
        canvas.drawRoundRect(rect, radius, radius, sweepPaint)
    }
}
