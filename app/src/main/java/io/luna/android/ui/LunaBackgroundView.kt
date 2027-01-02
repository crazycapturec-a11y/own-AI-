// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors (original AirPilot code)
// LUNA fork: deep emerald glass backdrop

package io.luna.android.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.view.View

/**
 * Full-screen ambient backdrop for the LUNA UI: near-black emerald base with a soft
 * green aurora glow from the top and a faint neon haze in the lower corner.
 * It is static (no animator) so it costs zero CPU while screens rebuild.
 */
internal class LunaBackgroundView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        canvas.drawColor(0xff040907.toInt())

        // Top emerald aurora (matches the dark-green gradient in the reference UI).
        paint.shader = RadialGradient(
            w * 0.50f, h * 0.08f, maxOf(w, h) * 0.92f,
            intArrayOf(0xff0f7042.toInt(), 0xff083522.toInt(), 0xff040907.toInt()),
            floatArrayOf(0f, 0.46f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, paint)

        // Neon haze from the lower right.
        paint.shader = RadialGradient(
            w * 0.86f, h * 0.82f, w * 0.78f,
            intArrayOf(0x4a39ff14, 0x2014a35a, Color.TRANSPARENT),
            floatArrayOf(0f, 0.42f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, paint)

        // Subtle left teal lift.
        paint.shader = RadialGradient(
            w * 0.08f, h * 0.36f, w * 0.58f,
            intArrayOf(0x2a12b567, Color.TRANSPARENT),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null
    }
}
