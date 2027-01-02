// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors (original AirPilot code)
// LUNA fork: large voice visualizer for the Assistant screen

package io.luna.android.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.view.View
import android.view.animation.LinearInterpolator
import io.luna.android.overlay.VoiceLevels
import kotlin.math.cos
import kotlin.math.sin

/**
 * Large voice visualizer for the LUNA voice screen: the glossy emerald glass orb
 * from [GlossyOrb] surrounded by a live radial waveform ring driven by [VoiceLevels]
 * (mic input while listening, output audio while speaking), with synthetic motion
 * for thinking and a calm breathing ring while idle.
 */
internal class LunaVisualizerView(context: Context) : View(context) {
    enum class Mode { IDLE, LISTENING, THINKING, SPEAKING }

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val smooth = FloatArray(VoiceLevels.BANDS)
    private var phase = 0f
    private var mode = Mode.IDLE

    private val animator = ValueAnimator.ofFloat(0f, (Math.PI * 2.0).toFloat()).apply {
        duration = 2600L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            phase = it.animatedValue as Float
            invalidate()
        }
    }

    fun setMode(newMode: Mode) {
        if (mode == newMode) return
        mode = newMode
        invalidate()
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
        val active = mode == Mode.LISTENING || mode == Mode.SPEAKING

        // Ambient neon glow.
        val haloR = minDim * (0.48f + breath * 0.025f)
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(
            cx, cy, haloR,
            intArrayOf(
                when (mode) {
                    Mode.LISTENING -> 0x5539ff14
                    Mode.SPEAKING -> 0x6639ff14
                    Mode.THINKING -> 0x3a39ff14
                    Mode.IDLE -> 0x2a39ff14
                },
                0x1239ff14,
                Color.TRANSPARENT,
            ),
            floatArrayOf(0f, 0.58f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, haloR, paint)
        paint.shader = null

        // Radial waveform bars around the orb.
        val bands = VoiceLevels.bands.value
        for (i in 0 until VoiceLevels.BANDS) {
            smooth[i] += (bands[i] - smooth[i]) * 0.28f
        }
        val orbR = minDim * 0.27f
        val innerR = orbR * 1.32f
        val maxBar = minDim * 0.18f
        val bars = 56
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = 2.2f * density
        for (i in 0 until bars) {
            val angle = (i * 2.0 * Math.PI / bars).toFloat() +
                if (mode == Mode.THINKING) phase * 1.6f else phase * 0.18f
            val band = smooth[i % VoiceLevels.BANDS]
            val wave = 0.5f + 0.5f * sin(phase * 2f + i * 0.55f)
            val level = when (mode) {
                Mode.LISTENING, Mode.SPEAKING -> (0.14f + 0.86f * maxOf(band, wave * 0.28f)).coerceIn(0f, 1f)
                Mode.THINKING -> (0.20f + 0.45f * wave).coerceIn(0f, 1f)
                Mode.IDLE -> (0.06f + 0.08f * (0.5f + 0.5f * sin(phase + i * 0.32f))).coerceIn(0f, 1f)
            }
            val len = maxBar * (0.14f + 0.86f * level)
            val c = cos(angle.toDouble()).toFloat()
            val s = sin(angle.toDouble()).toFloat()
            val startX = cx + c * innerR
            val startY = cy + s * innerR
            val endX = cx + c * (innerR + len)
            val endY = cy + s * (innerR + len)
            val alpha = when (mode) {
                Mode.LISTENING, Mode.SPEAKING -> (100 + 140 * level).toInt().coerceIn(0, 255)
                Mode.THINKING -> (100 + 90 * wave).toInt().coerceIn(0, 255)
                Mode.IDLE -> 70
            }
            paint.color = Color.argb(alpha, 57, 255, 20)
            canvas.drawLine(startX, startY, endX, endY, paint)
        }

        // Glossy glass sphere.
        GlossyOrb.draw(canvas, cx, cy, orbR, if (active) phase * 2f else phase, active, density, paint)

        // Rotating thinking arc around the orb.
        if (mode == Mode.THINKING) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2.6f * density
            paint.strokeCap = Paint.Cap.ROUND
            paint.color = 0xcc39ff14.toInt()
            val arcR = orbR * 1.14f
            val deg = Math.toDegrees((phase * 2f).toDouble()).toFloat()
            canvas.drawArc(cx - arcR, cy - arcR, cx + arcR, cy + arcR, deg, 78f, false, paint)
        }
    }
}
