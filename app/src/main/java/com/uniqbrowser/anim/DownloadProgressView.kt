package com.uniqbrowser.anim

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.min

/**
 * Workstream A — DownloadProgressView (Uniq v1.4).
 *
 * A circular progress ring that morphs into a checkmark when the download
 * finishes. Pure Canvas drawing + one ValueAnimator; no dependency.
 *
 * Usage:
 * ```
 * val ring = DownloadProgressView(context)
 * ring.setProgressAnimated(0.42f)   // 0..1
 * ring.setProgressAnimated(1f)      // ring completes, then morphs to a check
 * ring.reset()
 * ```
 * Colours are settable so the caller can match the current theme; defaults
 * follow the v1.3 light-theme accent.
 */
class DownloadProgressView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    /** 0..1. Setting it directly jumps; use [setProgressAnimated] to animate. */
    var progress: Float = 0f
        private set

    /** Ring / check colour. */
    var progressColor: Int = Color.rgb(26, 115, 232)
        set(value) {
            field = value
            ringPaint.color = value
            checkPaint.color = value
            invalidate()
        }

    /** Track colour behind the ring. */
    var trackColor: Int = Color.rgb(232, 234, 237)
        set(value) {
            field = value
            trackPaint.color = value
            invalidate()
        }

    /** Stroke width in dp. */
    var strokeWidthDp: Float = 4f
        set(value) {
            field = value
            val px = value * resources.displayMetrics.density
            ringPaint.strokeWidth = px
            trackPaint.strokeWidth = px
            checkPaint.strokeWidth = px
            invalidate()
        }

    /** True once the checkmark morph has finished. */
    var isComplete: Boolean = false
        private set

    /** 0..1 morph factor: 0 = full ring, 1 = full checkmark. */
    private var morphFraction = 0f

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = progressColor
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = trackColor
    }
    private val checkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = progressColor
    }
    private val ringBounds = RectF()
    private val checkPath = Path()

    private var progressAnimator: ValueAnimator? = null
    private var morphAnimator: ValueAnimator? = null

    init {
        val px = strokeWidthDp * resources.displayMetrics.density
        ringPaint.strokeWidth = px
        trackPaint.strokeWidth = px
        checkPaint.strokeWidth = px
    }

    /**
     * Animate [progress] to [target] (0..1). When [target] reaches 1 the ring
     * morphs into a checkmark and [onComplete] fires at the end of the morph.
     */
    fun setProgressAnimated(target: Float, onComplete: (() -> Unit)? = null) {
        val clamped = target.coerceIn(0f, 1f)
        progressAnimator?.cancel()
        morphAnimator?.cancel()
        isComplete = false
        morphFraction = 0f
        progressAnimator = ValueAnimator.ofFloat(progress, clamped).apply {
            duration = 300L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                progress = anim.animatedValue as Float
                invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (clamped >= 1f) morphToCheck(onComplete) else onComplete?.invoke()
                }
            })
            start()
        }
    }

    /** Jump straight to a progress value with no animation. */
    fun setProgressImmediate(value: Float) {
        progressAnimator?.cancel()
        morphAnimator?.cancel()
        progress = value.coerceIn(0f, 1f)
        isComplete = false
        morphFraction = 0f
        invalidate()
    }

    /** Back to the empty ring. */
    fun reset() {
        progressAnimator?.cancel()
        morphAnimator?.cancel()
        progress = 0f
        morphFraction = 0f
        isComplete = false
        invalidate()
    }

    private fun morphToCheck(onComplete: (() -> Unit)?) {
        morphAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 320L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                morphFraction = anim.animatedValue as Float
                invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    isComplete = true
                    onComplete?.invoke()
                }
            })
            start()
        }
    }

    override fun onDetachedFromWindow() {
        progressAnimator?.cancel()
        morphAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = min(width, height).toFloat()
        if (size <= 0f) return
        val stroke = ringPaint.strokeWidth
        val inset = stroke / 2f + 1f
        ringBounds.set(inset, inset, size - inset, size - inset)

        // Track (fades out as the check morphs in).
        if (morphFraction < 1f) {
            trackPaint.alpha = ((1f - morphFraction) * 255).toInt()
            canvas.drawArc(ringBounds, 0f, 360f, false, trackPaint)
        }
        // Progress ring (shrinks away during the morph).
        if (progress > 0f && morphFraction < 1f) {
            ringPaint.alpha = ((1f - morphFraction) * 255).toInt()
            canvas.drawArc(ringBounds, -90f, 360f * progress, false, ringPaint)
        }
        // Checkmark: drawn progressively along its two segments.
        if (morphFraction > 0f) {
            checkPaint.alpha = (morphFraction * 255).toInt()
            val cx = size / 2f
            val cy = size / 2f
            val r = size * 0.26f
            // Check vertices, relative to centre: short arm then long arm.
            val x0 = cx - r
            val y0 = cy
            val x1 = cx - r * 0.15f
            val y1 = cy + r * 0.85f
            val x2 = cx + r * 1.05f
            val y2 = cy - r * 0.9f
            checkPath.reset()
            val total = morphFraction * 2f
            if (total <= 1f) {
                // First segment only.
                checkPath.moveTo(x0, y0)
                checkPath.lineTo(
                    x0 + (x1 - x0) * total,
                    y0 + (y1 - y0) * total
                )
            } else {
                checkPath.moveTo(x0, y0)
                checkPath.lineTo(x1, y1)
                val t = total - 1f
                checkPath.lineTo(
                    x1 + (x2 - x1) * t,
                    y1 + (y2 - y1) * t
                )
            }
            canvas.drawPath(checkPath, checkPaint)
        }
    }
}
