// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// LUNA fork: ORION floating mascot companion

package io.luna.android.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * ORION: compact floating robotic companion drawn with lightweight custom canvas painting.
 * No 3D engine and no extra assets, so it stays cheap on low-RAM devices like Galaxy A07.
 *
 * The look follows the LUNA robot reference: glossy black spherical helmet, recessed visor
 * band with glowing lime-green happy arc eyes, small smile, green seam trim, embossed crown
 * emblem, shoulder bust with glowing chest edge, and a soft green underglow.
 *
 * Expressions are driven by assistant state through [Mode].
 */
internal class OrionBallView(context: Context) : View(context) {
    sealed interface Mode {
        data object IDLE : Mode
        data object LISTENING : Mode
        data object THINKING : Mode
        data object SPEAKING : Mode
        data object ERROR : Mode
    }

    interface Listener {
        fun onTap()
        fun onDragBy(dx: Float, dy: Float)
    }

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    private val accent = Color.parseColor("#9DFF45")
    private val accentCore = Color.parseColor("#CFFF9E")
    private val accentBright = Color.parseColor("#F0FFE2")
    private val warn = Color.parseColor("#FFB020")
    private val warnCore = Color.parseColor("#FFE0A0")
    private val shellLight = Color.parseColor("#343C36")
    private val shellMid = Color.parseColor("#151A17")
    private val shellDeep = Color.parseColor("#020303")

    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val torsoPath = Path()
    private val trimPath = Path()
    private val crownPath = Path()
    private val boxRect = RectF()
    private val eyeRect = RectF()
    private val mouthRect = RectF()

    private var shaderKey = 0f
    private var headShader: Shader? = null
    private var torsoShader: Shader? = null
    private var groundShader: Shader? = null
    private var haloShader: Shader? = null

    private var mode: Mode = Mode.IDLE
    private var listener: Listener? = null

    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var dragged = false
    private var pointerDown = false

    private val frameAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1000L
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener { invalidate() }
    }

    init {
        isClickable = true
        contentDescription = context.getString(io.luna.android.R.string.orion_companion_desc)
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    fun setListener(l: Listener?) {
        listener = l
    }

    fun setMode(newMode: Mode) {
        if (mode == newMode) return
        mode = newMode
        invalidate()
    }

    fun currentMode(): Mode = mode

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!frameAnimator.isRunning) frameAnimator.start()
    }

    override fun onDetachedFromWindow() {
        frameAnimator.cancel()
        listener = null
        super.onDetachedFromWindow()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointerDown = true
                dragged = false
                downRawX = event.rawX
                downRawY = event.rawY
                lastRawX = event.rawX
                lastRawY = event.rawY
                performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!pointerDown) return false
                if (!dragged) {
                    val dxTotal = event.rawX - downRawX
                    val dyTotal = event.rawY - downRawY
                    if (dxTotal * dxTotal + dyTotal * dyTotal > touchSlop * touchSlop) {
                        dragged = true
                    }
                }
                if (dragged) {
                    val dx = event.rawX - lastRawX
                    val dy = event.rawY - lastRawY
                    if (dx != 0f || dy != 0f) listener?.onDragBy(dx, dy)
                }
                lastRawX = event.rawX
                lastRawY = event.rawY
                return true
            }
            MotionEvent.ACTION_UP -> {
                val wasDown = pointerDown
                pointerDown = false
                if (wasDown && !dragged) {
                    performClick()
                    listener?.onTap()
                }
                dragged = false
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                pointerDown = false
                dragged = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun ensureShaders(w: Float, h: Float) {
        val key = w * 31f + h
        if (shaderKey == key && headShader != null) return
        shaderKey = key
        val cx = w / 2f
        val r = min(w, h) * 0.255f
        val cy = h * 0.385f

        headShader = RadialGradient(
            cx - r * 0.36f, cy - r * 0.42f, r * 1.9f,
            intArrayOf(shellLight, Color.parseColor("#1F2621"), shellMid, shellDeep),
            floatArrayOf(0f, 0.30f, 0.62f, 1f),
            Shader.TileMode.CLAMP,
        )
        torsoShader = LinearGradient(
            cx, cy + r * 0.70f, cx, cy + r * 2.0f,
            intArrayOf(Color.parseColor("#242B26"), Color.parseColor("#0B0E0C"), Color.parseColor("#020303")),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        val groundY = cy + r * 1.93f
        groundShader = RadialGradient(
            cx, groundY, r * 1.45f,
            intArrayOf(Color.argb(150, 157, 255, 69), Color.argb(70, 157, 255, 69), Color.TRANSPARENT),
            floatArrayOf(0f, 0.4f, 1f),
            Shader.TileMode.CLAMP,
        )
        haloShader = RadialGradient(
            cx, cy, r * 2.0f,
            intArrayOf(Color.argb(46, 157, 255, 69), Color.argb(14, 157, 255, 69), Color.TRANSPARENT),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val t = SystemClock.uptimeMillis() / 1000f
        val u = min(w, h)
        val r = u * 0.255f
        val cx = w / 2f
        val baseCy = h * 0.385f
        val bob = sin(t * 2.2f) * r * 0.055f
        val cy = baseCy + bob

        ensureShaders(w, h)

        val errorMode = mode == Mode.ERROR
        val mainColor = if (errorMode) warn else accent
        val coreColor = if (errorMode) warnCore else accentCore
        val brightColor = if (errorMode) warnCore else accentBright
        val energy = when (mode) {
            Mode.LISTENING -> 1f + 0.22f * sin(t * 6f)
            Mode.SPEAKING -> 1f + 0.16f * sin(t * 8f)
            Mode.THINKING -> 0.92f
            Mode.ERROR -> 0.8f
            Mode.IDLE -> 0.88f
        }.coerceIn(0.5f, 1.3f)

        // Compact when idle, full presence when active.
        val scale = when (mode) {
            Mode.IDLE -> 0.88f
            else -> 1f
        }

        // Soft aura behind the robot.
        glowPaint.shader = if (errorMode) {
            RadialGradient(
                cx, cy, r * 2.0f,
                intArrayOf(Color.argb((40 * energy).toInt(), 255, 176, 32), Color.TRANSPARENT),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP,
            )
        } else {
            haloShader
        }
        glowPaint.alpha = (255 * energy).toInt().coerceIn(0, 255)
        canvas.drawCircle(cx, cy, r * 2.0f, glowPaint)
        glowPaint.alpha = 255
        glowPaint.shader = null

        // Ground glow under the bust, like the reference robot.
        val gy = baseCy + r * 1.93f
        canvas.save()
        canvas.scale(1f, 0.36f, cx, gy)
        glowPaint.shader = if (errorMode) {
            RadialGradient(
                cx, gy, r * 1.45f,
                intArrayOf(Color.argb(150, 255, 176, 32), Color.TRANSPARENT),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP,
            )
        } else {
            groundShader
        }
        glowPaint.alpha = (235 * energy).toInt().coerceIn(0, 255)
        canvas.drawCircle(cx, gy, r * 1.45f, glowPaint)
        canvas.restore()
        glowPaint.alpha = 255
        glowPaint.shader = null

        canvas.save()
        canvas.scale(scale, scale, cx, cy)

        // ---- Torso / shoulders bust ----
        torsoPath.reset()
        torsoPath.moveTo(cx - r * 1.24f, cy + r * 1.50f)
        torsoPath.cubicTo(cx - r * 1.30f, cy + r * 1.14f, cx - r * 1.02f, cy + r * 0.90f, cx - r * 0.52f, cy + r * 0.84f)
        torsoPath.lineTo(cx + r * 0.52f, cy + r * 0.84f)
        torsoPath.cubicTo(cx + r * 1.02f, cy + r * 0.90f, cx + r * 1.30f, cy + r * 1.14f, cx + r * 1.24f, cy + r * 1.50f)
        torsoPath.cubicTo(cx + r * 1.18f, cy + r * 1.76f, cx + r * 0.58f, cy + r * 1.90f, cx, cy + r * 1.90f)
        torsoPath.cubicTo(cx - r * 0.58f, cy + r * 1.90f, cx - r * 1.18f, cy + r * 1.76f, cx - r * 1.24f, cy + r * 1.50f)
        torsoPath.close()
        bodyPaint.shader = torsoShader
        canvas.drawPath(torsoPath, bodyPaint)
        bodyPaint.shader = null

        // Subtle metallic edge on the shoulders.
        linePaint.strokeWidth = r * 0.03f
        linePaint.color = Color.argb(28, 255, 255, 255)
        linePaint.alpha = 28
        canvas.drawPath(torsoPath, linePaint)
        linePaint.alpha = 255

        // Green seam lines on the shoulders.
        val seamAlpha = when (mode) {
            Mode.LISTENING, Mode.SPEAKING -> 235
            Mode.THINKING -> 185
            Mode.ERROR -> 200
            Mode.IDLE -> 165
        }
        linePaint.color = mainColor
        linePaint.alpha = seamAlpha
        linePaint.strokeWidth = r * 0.05f
        for (side in intArrayOf(-1, 1)) {
            trimPath.reset()
            trimPath.moveTo(cx + side * r * 0.72f, cy + r * 0.98f)
            trimPath.quadTo(cx + side * r * 1.10f, cy + r * 1.12f, cx + side * r * 1.08f, cy + r * 1.50f)
            canvas.drawPath(trimPath, linePaint)
        }

        // Glowing chest edge along the bottom of the bust.
        trimPath.reset()
        trimPath.moveTo(cx - r * 0.86f, cy + r * 1.58f)
        trimPath.quadTo(cx, cy + r * 1.98f, cx + r * 0.86f, cy + r * 1.58f)
        linePaint.strokeWidth = r * 0.085f
        linePaint.alpha = 40
        canvas.drawPath(trimPath, linePaint)
        linePaint.strokeWidth = r * 0.05f
        linePaint.alpha = 225
        canvas.drawPath(trimPath, linePaint)
        linePaint.alpha = 255

        // Side ear pods.
        for (side in intArrayOf(-1, 1)) {
            boxRect.set(
                cx + side * r * 1.05f - r * 0.11f,
                cy - r * 0.30f,
                cx + side * r * 1.05f + r * 0.11f,
                cy + r * 0.30f,
            )
            bodyPaint.color = Color.parseColor("#0D110F")
            canvas.drawRoundRect(boxRect, r * 0.11f, r * 0.11f, bodyPaint)
            linePaint.strokeWidth = r * 0.02f
            linePaint.color = Color.argb(58, 255, 255, 255)
            linePaint.alpha = 58
            canvas.drawRoundRect(boxRect, r * 0.11f, r * 0.11f, linePaint)
            linePaint.alpha = 255
        }

        // ---- Head: glossy matte-black sphere ----
        bodyPaint.shader = headShader
        canvas.drawCircle(cx, cy, r, bodyPaint)
        bodyPaint.shader = null

        // Rim light on the upper-left edge.
        linePaint.strokeWidth = r * 0.045f
        linePaint.color = Color.argb(72, 255, 255, 255)
        linePaint.alpha = 72
        boxRect.set(cx - r * 0.93f, cy - r * 0.93f, cx + r * 0.93f, cy + r * 0.93f)
        canvas.drawArc(boxRect, 195f, 70f, false, linePaint)
        linePaint.alpha = 255

        // Green seam lines on the helmet crown, running into the visor.
        linePaint.color = mainColor
        linePaint.alpha = seamAlpha
        linePaint.strokeWidth = r * 0.05f
        for (side in intArrayOf(-1, 1)) {
            trimPath.reset()
            trimPath.moveTo(cx + side * r * 0.40f, cy - r * 0.90f)
            trimPath.quadTo(cx + side * r * 0.53f, cy - r * 0.64f, cx + side * r * 0.52f, cy - r * 0.36f)
            canvas.drawPath(trimPath, linePaint)
        }

        // Chin seam wrapping under the mouth.
        trimPath.reset()
        trimPath.moveTo(cx - r * 0.52f, cy + r * 0.22f)
        trimPath.lineTo(cx - r * 0.54f, cy + r * 0.46f)
        trimPath.quadTo(cx - r * 0.50f, cy + r * 0.70f, cx, cy + r * 0.76f)
        trimPath.quadTo(cx + r * 0.50f, cy + r * 0.70f, cx + r * 0.54f, cy + r * 0.46f)
        trimPath.lineTo(cx + r * 0.52f, cy + r * 0.22f)
        linePaint.strokeWidth = r * 0.045f
        linePaint.alpha = (seamAlpha * 0.85f).toInt()
        canvas.drawPath(trimPath, linePaint)
        linePaint.alpha = 255

        // Embossed crown emblem on the forehead.
        val kw = r * 0.21f
        val ky = cy - r * 0.63f
        val kh = r * 0.12f
        crownPath.reset()
        crownPath.moveTo(cx - kw, ky + kh)
        crownPath.lineTo(cx - kw, ky - kh * 0.30f)
        crownPath.lineTo(cx - kw * 0.46f, ky + kh * 0.28f)
        crownPath.lineTo(cx, ky - kh)
        crownPath.lineTo(cx + kw * 0.46f, ky + kh * 0.28f)
        crownPath.lineTo(cx + kw, ky - kh * 0.30f)
        crownPath.lineTo(cx + kw, ky + kh)
        crownPath.close()
        linePaint.strokeWidth = r * 0.03f
        linePaint.color = Color.argb(130, 200, 220, 200)
        linePaint.alpha = 130
        canvas.drawPath(crownPath, linePaint)
        linePaint.alpha = 255

        // ---- Recessed visor band ----
        boxRect.set(cx - r * 0.84f, cy - r * 0.34f, cx + r * 0.84f, cy + r * 0.22f)
        bodyPaint.color = Color.parseColor("#040607")
        canvas.drawRoundRect(boxRect, r * 0.30f, r * 0.30f, bodyPaint)
        linePaint.strokeWidth = r * 0.022f
        linePaint.color = Color.argb(34, 255, 255, 255)
        linePaint.alpha = 34
        canvas.drawRoundRect(boxRect, r * 0.30f, r * 0.30f, linePaint)
        linePaint.alpha = 255

        // ---- Eyes: glowing happy arc crescents ----
        val blinkCycle = t % 4.2f
        val blinkOpen = if (blinkCycle > 4.02f) 0.12f else 1f
        var eyeScale = 1f
        var lx = 0f
        var ly = 0f
        when (mode) {
            Mode.LISTENING -> eyeScale = 1.10f + 0.05f * sin(t * 5f)
            Mode.THINKING -> {
                lx = sin(t * 2.6f) * r * 0.06f
                ly = sin(t * 3.7f) * r * 0.03f
                eyeScale = 0.9f
            }
            Mode.SPEAKING -> eyeScale = 1f + 0.05f * sin(t * 6f)
            Mode.ERROR -> eyeScale = 0.92f
            Mode.IDLE -> eyeScale = 1f
        }
        val ex = r * 0.34f
        val ey = cy - r * 0.05f
        val erx = r * 0.18f * eyeScale
        val ery = r * 0.145f * eyeScale * blinkOpen
        drawHappyEye(canvas, cx - ex + lx, ey + ly, erx, ery, mainColor, brightColor)
        drawHappyEye(canvas, cx + ex + lx, ey + ly, erx, ery, mainColor, brightColor)

        if (errorMode) {
            // Subtle warning brows.
            linePaint.strokeWidth = r * 0.05f
            linePaint.color = warn
            linePaint.alpha = 220
            canvas.drawLine(cx - ex - erx * 0.8f, ey - r * 0.30f, cx - ex + erx * 0.4f, ey - r * 0.21f, linePaint)
            canvas.drawLine(cx + ex + erx * 0.8f, ey - r * 0.30f, cx + ex - erx * 0.4f, ey - r * 0.21f, linePaint)
            linePaint.alpha = 255
        }

        // ---- Mouth ----
        val my = cy + r * 0.43f
        val mw = r * 0.19f
        when (mode) {
            Mode.IDLE -> {
                mouthRect.set(cx - mw, my - mw * 0.55f, cx + mw, my + mw * 0.55f)
                drawGlowingArc(canvas, mouthRect, 25f, 130f, r * 0.075f, mainColor, coreColor)
            }
            Mode.LISTENING -> {
                // Small attentive o that breathes gently.
                val pulse = 0.85f + 0.15f * sin(t * 4.5f)
                bodyPaint.color = mainColor
                canvas.drawCircle(cx, my + r * 0.03f, r * 0.062f * pulse, bodyPaint)
                glowPaint.color = Color.argb(70, Color.red(mainColor), Color.green(mainColor), Color.blue(mainColor))
                canvas.drawCircle(cx, my + r * 0.03f, r * 0.13f * pulse, glowPaint)
            }
            Mode.THINKING -> {
                // Short flat line with a tiny center dot: pondering.
                linePaint.color = mainColor
                linePaint.alpha = 235
                linePaint.strokeWidth = r * 0.07f
                canvas.drawLine(cx - mw * 0.7f, my, cx + mw * 0.7f, my, linePaint)
                linePaint.alpha = 255
            }
            Mode.SPEAKING -> {
                // Animated talking mouth: open/close oval that follows the voice rhythm.
                val open = 0.35f + 0.65f * (0.5f + 0.5f * sin(t * 13f))
                bodyPaint.color = mainColor
                mouthRect.set(cx - mw * 0.78f, my - r * 0.03f, cx + mw * 0.78f, my + r * 0.14f * open)
                canvas.drawRoundRect(mouthRect, r * 0.08f, r * 0.08f, bodyPaint)
            }
            Mode.ERROR -> {
                // Small worried frown.
                mouthRect.set(cx - mw * 0.8f, my + mw * 0.1f, cx + mw * 0.8f, my + mw * 1.2f)
                drawGlowingArc(canvas, mouthRect, 205f, 130f, r * 0.07f, warn, warnCore)
            }
        }

        // Thinking orbit dots around the head.
        if (mode == Mode.THINKING) {
            val orbitR = r * 1.24f
            val base = t * 2.8f
            for (i in 0 until 3) {
                val a = base + i * (Math.PI * 2.0 / 3.0).toFloat()
                val px = cx + cos(a) * orbitR
                val py = cy - r * 0.55f + sin(a) * orbitR * 0.32f
                glowPaint.color = accent
                glowPaint.alpha = 235 - i * 60
                canvas.drawCircle(px, py, r * 0.085f, glowPaint)
                glowPaint.color = accentBright
                glowPaint.alpha = 200 - i * 55
                canvas.drawCircle(px, py, r * 0.035f, glowPaint)
            }
            glowPaint.alpha = 255
        }

        // Listening rings radiating outward.
        if (mode == Mode.LISTENING) {
            for (i in 0 until 2) {
                val p = ((t * 0.9f) + i * 0.5f) % 1f
                linePaint.strokeWidth = r * 0.055f
                linePaint.color = accent
                linePaint.alpha = ((1f - p) * 140f).toInt().coerceIn(0, 255)
                canvas.drawCircle(cx, cy, r * (1.06f + p * 0.5f), linePaint)
            }
            linePaint.alpha = 255
        }

        canvas.restore()
    }

    private fun drawHappyEye(
        canvas: Canvas,
        x: Float,
        y: Float,
        rx: Float,
        ry: Float,
        color: Int,
        brightColor: Int,
    ) {
        val red = Color.red(color)
        val green = Color.green(color)
        val blue = Color.blue(color)
        // Soft glow bloom behind the eye.
        glowPaint.color = Color.argb(24, red, green, blue)
        canvas.drawCircle(x, y - ry * 0.15f, rx * 1.35f, glowPaint)
        glowPaint.color = Color.argb(38, red, green, blue)
        canvas.drawCircle(x, y - ry * 0.15f, rx * 0.9f, glowPaint)

        // Happy upward crescent arc, like the reference robot.
        eyeRect.set(x - rx, y - ry, x + rx, y + ry)
        linePaint.color = color
        linePaint.alpha = 34
        linePaint.strokeWidth = ry * 1.0f
        canvas.drawArc(eyeRect, 200f, 140f, false, linePaint)
        linePaint.alpha = 76
        linePaint.strokeWidth = ry * 0.72f
        canvas.drawArc(eyeRect, 200f, 140f, false, linePaint)
        linePaint.alpha = 255
        linePaint.strokeWidth = ry * 0.46f
        canvas.drawArc(eyeRect, 200f, 140f, false, linePaint)
        linePaint.color = brightColor
        linePaint.alpha = 220
        linePaint.strokeWidth = ry * 0.16f
        canvas.drawArc(eyeRect, 204f, 132f, false, linePaint)
        linePaint.alpha = 255
    }

    private fun drawGlowingArc(
        canvas: Canvas,
        rect: RectF,
        start: Float,
        sweep: Float,
        width: Float,
        color: Int,
        coreColor: Int,
    ) {
        linePaint.color = color
        linePaint.alpha = 55
        linePaint.strokeWidth = width * 2.1f
        canvas.drawArc(rect, start, sweep, false, linePaint)
        linePaint.alpha = 130
        linePaint.strokeWidth = width * 1.4f
        canvas.drawArc(rect, start, sweep, false, linePaint)
        linePaint.alpha = 255
        linePaint.strokeWidth = width
        canvas.drawArc(rect, start, sweep, false, linePaint)
        linePaint.color = coreColor
        linePaint.alpha = 230
        linePaint.strokeWidth = width * 0.45f
        canvas.drawArc(rect, start, sweep, false, linePaint)
        linePaint.alpha = 255
    }
}
