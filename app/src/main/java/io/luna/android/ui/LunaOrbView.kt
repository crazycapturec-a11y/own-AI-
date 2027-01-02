// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors (original AirPilot code)
// LUNA fork: glossy neon-green glass orb

package io.luna.android.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.sin

/**
 * Shared painter for LUNA's glossy glass sphere. Used by [LunaOrbView] (dashboard,
 * onboarding, wake word) and [LunaVisualizerView] (voice screen) so every place
 * shows the same liquid emerald orb from the LUNA reference design.
 */
internal object GlossyOrb {
    private val clip = Path()

    fun draw(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        phase: Float,
        live: Boolean,
        density: Float,
        paint: Paint,
    ) {
        if (r <= 0f) return
        val breath = 0.5f + 0.5f * sin(phase.toDouble()).toFloat()
        val rr = r * (1f + 0.018f * breath)

        clip.reset()
        clip.addCircle(cx, cy, rr, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clip)

        // Glass body: bright green top-left falling into deep emerald bottom-right.
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(
            cx - rr * 0.34f, cy - rr * 0.40f, rr * 1.75f,
            intArrayOf(
                0xffe9ffe2.toInt(),
                0xff7dff6a.toInt(),
                0xff22e070.toInt(),
                0xff0b7a45.toInt(),
                0xff032318.toInt(),
            ),
            floatArrayOf(0f, 0.16f, 0.40f, 0.72f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, rr, paint)
        paint.shader = null

        // Liquid ribbons that slowly flow inside the sphere.
        canvas.save()
        val spin = Math.toDegrees(phase.toDouble() * (if (live) 1.7 else 1.0)).toFloat()
        canvas.rotate(spin, cx, cy)
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = rr * 0.26f
        paint.color = 0x44023a22
        canvas.drawArc(cx - rr * 0.86f, cy - rr * 0.52f, cx + rr * 0.86f, cy + rr * 1.02f, 196f, 128f, false, paint)
        paint.color = 0x3d8dff7a
        canvas.drawArc(cx - rr * 0.78f, cy - rr * 0.92f, cx + rr * 0.92f, cy + rr * 0.62f, 12f, 118f, false, paint)
        paint.strokeWidth = rr * 0.16f
        paint.color = 0x33d9ffd0
        canvas.drawArc(cx - rr * 0.62f, cy - rr * 0.62f, cx + rr * 0.62f, cy + rr * 0.62f, 232f, 92f, false, paint)
        canvas.restore()

        // Depth shadow in the lower right.
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(
            cx + rr * 0.50f, cy + rr * 0.62f, rr * 1.15f,
            intArrayOf(0x00000000, 0x6601180d.toInt(), 0xcc010d08.toInt()),
            floatArrayOf(0.35f, 0.75f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, rr, paint)
        paint.shader = null

        // Neon rim light on the lower right.
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = rr * 0.055f
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = if (live) 0xcc39ff14.toInt() else 0x9939ff14.toInt()
        canvas.drawArc(cx - rr * 0.97f, cy - rr * 0.97f, cx + rr * 0.97f, cy + rr * 0.97f, 18f, 100f, false, paint)

        // Main tilted specular highlight (upper-left).
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(
            cx - rr * 0.40f, cy - rr * 0.46f, rr * 0.62f,
            intArrayOf(0xd9ffffff.toInt(), 0x33ffffff, 0x00ffffff),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.save()
        canvas.rotate(-32f, cx, cy)
        canvas.scale(1f, 0.52f, cx - rr * 0.40f, cy - rr * 0.46f)
        canvas.drawCircle(cx - rr * 0.40f, cy - rr * 0.46f, rr * 0.34f, paint)
        canvas.restore()
        paint.shader = null

        // Soft bounce light at the bottom.
        paint.color = 0x4039ff14
        canvas.save()
        canvas.rotate(-24f, cx, cy)
        canvas.scale(1f, 0.35f, cx + rr * 0.18f, cy + rr * 0.70f)
        canvas.drawCircle(cx + rr * 0.18f, cy + rr * 0.70f, rr * 0.30f, paint)
        canvas.restore()

        canvas.restore()
    }
}

/**
 * LUNA's focal orb: a glossy neon-green glass sphere with a breathing halo.
 * Public API (setLive / configureGlider) is unchanged for all existing callers.
 */
internal class LunaOrbView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var phase = 0f
    private var live = false

    private val animator = ValueAnimator.ofFloat(0f, (Math.PI * 2.0).toFloat()).apply {
        duration = 7000L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            phase = it.animatedValue as Float
            invalidate()
        }
    }

    fun setLive(active: Boolean) {
        if (live == active) return
        live = active
        invalidate()
    }

    /** Kept for API compatibility with existing callers; [offsetYFraction] is unused. */
    fun configureGlider(visible: Boolean, @Suppress("UNUSED_PARAMETER") offsetYFraction: Float = -0.10f) {
        if (visible) invalidate()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible && ValueAnimator.areAnimatorsEnabled()) {
            if (!animator.isRunning) animator.start()
        } else {
            animator.cancel()
        }
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w / 2f
        val cy = h / 2f
        val minDim = minOf(w, h)
        val breath = 0.5f + 0.5f * sin(phase.toDouble()).toFloat()

        // Outer neon halo.
        val haloR = minDim * (0.50f + breath * 0.025f)
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(
            cx, cy, haloR,
            intArrayOf(
                if (live) 0x6639ff14 else 0x4539ff14,
                0x1a39ff14,
                Color.TRANSPARENT,
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, haloR, paint)
        paint.shader = null

        GlossyOrb.draw(canvas, cx, cy, minDim * 0.34f, phase, live, density, paint)
    }
}
