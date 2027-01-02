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
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import io.luna.android.R
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/**
 * ORION: the LUNA floating robotic companion, drawn with a lightweight custom canvas.
 * No 3D engine and no extra assets, so it stays smooth on low-RAM devices like Galaxy A07.
 *
 * Visual language: glossy matte-black spherical helmet, recessed glass visor with glowing
 * lime arc eyes, expressive mouth, green seam trim, embossed crown, shoulder bust with a
 * pulsing chest edge and soft underglow.
 *
 * Motion is frame-rate independent and smoothed, so state changes blend cleanly instead of
 * snapping. Expressions react to assistant state, live voice level, taps, drags and gaze.
 */
internal class OrionBallView(context: Context) : View(context) {
    sealed interface Mode {
        data object IDLE : Mode
        data object LISTENING : Mode
        data object THINKING : Mode
        data object ACTING : Mode
        data object SPEAKING : Mode
        data object ERROR : Mode
    }

    interface Listener {
        fun onTap()
        fun onDragBy(dx: Float, dy: Float)
        fun onDragStart()
        fun onDragEnd(velocityX: Float, velocityY: Float)
        fun onPressChanged(pressed: Boolean)
    }

    companion object {
        private val TAU = (PI * 2.0).toFloat()
        private val SIDES = intArrayOf(-1, 1)
    }

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    private val accentBase = Color.parseColor("#9DFF45")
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
    private val visorRect = RectF()
    private val eyeRect = RectF()
    private val mouthRect = RectF()
    private val glossRect = RectF()

    private var shaderKey = 0f
    private var headShader: Shader? = null
    private var torsoShader: Shader? = null
    private var groundShader: Shader? = null
    private var haloShader: Shader? = null
    private var warnGroundShader: Shader? = null
    private var warnHaloShader: Shader? = null
    private var visorShader: Shader? = null

    private var mode: Mode = Mode.IDLE
    private var listener: Listener? = null

    // Smoothed animation state.
    private var tintTarget = accentBase
    private var tintCurrent = accentBase
    private var worry = 0f
    private var eyeOpen = 1f
    private var blinkOpen = 1f
    private var lookX = 0f
    private var lookY = 0f
    private var speech = 0f
    private var audioLevel = 0f
    private var scaleCurrent = 0.92f
    private var energyCurrent = 0.85f
    private var squash = 0f
    private var pulseBoost = 0f
    private var reaction = 0f
    private var lastFrameMs = 0L

    // Gaze focus set by screen actions.
    private var focusUntilMs = 0L
    private var focusX = 0f
    private var focusY = 0f

    // Touch tracking.
    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var pointerDown = false
    private var dragged = false
    private var pressed = false
    private var dragDirX = 0f
    private var velocityTracker: VelocityTracker? = null

    private val frameAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1000L
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener {
            if (isAttachedToWindow) invalidate()
        }
    }

    init {
        isClickable = true
        contentDescription = context.getString(R.string.orion_companion_desc)
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    fun setListener(l: Listener?) {
        listener = l
    }

    fun setMode(newMode: Mode) {
        if (mode == newMode) return
        mode = newMode
        pulseBoost = maxOf(pulseBoost, 0.22f)
        invalidate()
    }

    fun currentMode(): Mode = mode

    /** Sets the accent tint, e.g. amber while the assistant switches provider. */
    fun setTint(color: Int) {
        if (color == tintTarget) return
        tintTarget = color
        invalidate()
    }

    /** Makes ORION look toward a screen point given as normalized -1..1 offsets. */
    fun focusOn(normalizedX: Float, normalizedY: Float, holdMs: Long = 1500L) {
        focusX = normalizedX.coerceIn(-1f, 1f)
        focusY = normalizedY.coerceIn(-1f, 1f)
        focusUntilMs = SystemClock.uptimeMillis() + holdMs.coerceAtLeast(250L)
        invalidate()
    }

    fun clearGaze() {
        focusUntilMs = 0L
    }

    fun pulseReaction(strength: Float = 1f) {
        reaction = maxOf(reaction, strength.coerceIn(0.2f, 1f))
        pulseBoost = maxOf(pulseBoost, 0.4f * strength.coerceIn(0.2f, 1f))
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (ValueAnimator.areAnimatorsEnabled() && !frameAnimator.isRunning) frameAnimator.start()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible && ValueAnimator.areAnimatorsEnabled()) {
            if (!frameAnimator.isRunning) frameAnimator.start()
        } else {
            frameAnimator.cancel()
        }
    }

    override fun onDetachedFromWindow() {
        frameAnimator.cancel()
        recycleVelocityTracker()
        listener = null
        super.onDetachedFromWindow()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointerDown = true
                dragged = false
                pressed = true
                downRawX = event.rawX
                downRawY = event.rawY
                lastRawX = event.rawX
                lastRawY = event.rawY
                dragDirX = 0f
                recycleVelocityTracker()
                velocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                pulseBoost = maxOf(pulseBoost, 0.38f)
                listener?.onPressChanged(true)
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!pointerDown) return false
                val vt = velocityTracker ?: VelocityTracker.obtain().also { velocityTracker = it }
                vt.addMovement(event)
                if (!dragged) {
                    val dxTotal = event.rawX - downRawX
                    val dyTotal = event.rawY - downRawY
                    if (dxTotal * dxTotal + dyTotal * dyTotal > touchSlop * touchSlop) {
                        dragged = true
                        listener?.onDragStart()
                    }
                }
                if (dragged) {
                    val dx = event.rawX - lastRawX
                    val dy = event.rawY - lastRawY
                    if (dx != 0f || dy != 0f) {
                        listener?.onDragBy(dx, dy)
                        dragDirX = (dragDirX * 0.8f + dx).coerceIn(-30f, 30f)
                    }
                }
                lastRawX = event.rawX
                lastRawY = event.rawY
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                val wasDown = pointerDown
                pointerDown = false
                pressed = false
                listener?.onPressChanged(false)
                if (wasDown && dragged) {
                    var vx = 0f
                    var vy = 0f
                    velocityTracker?.let { vt ->
                        vt.addMovement(event)
                        vt.computeCurrentVelocity(1000)
                        vx = vt.xVelocity
                        vy = vt.yVelocity
                    }
                    recycleVelocityTracker()
                    pulseBoost = maxOf(pulseBoost, 0.3f)
                    listener?.onDragEnd(vx, vy)
                } else {
                    recycleVelocityTracker()
                    if (wasDown) {
                        performClick()
                        listener?.onTap()
                        pulseReaction(0.9f)
                    }
                }
                dragged = false
                dragDirX = 0f
                invalidate()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                pointerDown = false
                dragged = false
                pressed = false
                dragDirX = 0f
                recycleVelocityTracker()
                listener?.onPressChanged(false)
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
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
        warnGroundShader = RadialGradient(
            cx, groundY, r * 1.45f,
            intArrayOf(Color.argb(150, 255, 176, 32), Color.argb(70, 255, 176, 32), Color.TRANSPARENT),
            floatArrayOf(0f, 0.4f, 1f),
            Shader.TileMode.CLAMP,
        )
        haloShader = RadialGradient(
            cx, cy, r * 2.0f,
            intArrayOf(Color.argb(46, 157, 255, 69), Color.argb(14, 157, 255, 69), Color.TRANSPARENT),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        warnHaloShader = RadialGradient(
            cx, cy, r * 2.0f,
            intArrayOf(Color.argb(56, 255, 176, 32), Color.argb(18, 255, 176, 32), Color.TRANSPARENT),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        visorShader = LinearGradient(
            cx, cy - r * 0.34f, cx, cy + r * 0.22f,
            intArrayOf(Color.parseColor("#0B120E"), Color.parseColor("#030505"), Color.parseColor("#010202")),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val now = SystemClock.uptimeMillis()
        val realDt = if (lastFrameMs == 0L) 0.016f else ((now - lastFrameMs) / 1000f).coerceIn(0.001f, 0.05f)
        lastFrameMs = now
        val snap = !ValueAnimator.areAnimatorsEnabled()
        fun animate(cur: Float, target: Float, speed: Float): Float =
            if (snap) target else cur + (target - cur) * (1f - exp(-speed * realDt))

        val t = now / 1000f
        val u = min(w, h)
        val r = u * 0.255f
        val cx = w / 2f
        val cy = h * 0.385f

        ensureShaders(w, h)

        // Smooth state transitions.
        worry = animate(worry, if (mode == Mode.ERROR) 1f else 0f, 10f)
        tintCurrent = mixColor(tintCurrent, tintTarget, if (snap) 1f else 1f - exp(-5f * realDt))

        val targetScale = when (mode) {
            Mode.IDLE -> 0.92f
            Mode.LISTENING -> 1.03f
            Mode.SPEAKING -> 1.02f
            Mode.THINKING, Mode.ACTING -> 1f
            Mode.ERROR -> 0.97f
        }
        val targetEnergy = when (mode) {
            Mode.IDLE -> 0.78f
            Mode.LISTENING -> 0.98f
            Mode.SPEAKING -> 1f
            Mode.THINKING -> 0.88f
            Mode.ACTING -> 1f
            Mode.ERROR -> 0.78f
        }
        scaleCurrent = animate(scaleCurrent, targetScale, 8f)
        energyCurrent = animate(energyCurrent, targetEnergy, 7f)
        squash = animate(squash, if (pressed && !dragged) 1f else if (dragged) 0.28f else 0f, 18f)

        pulseBoost = (pulseBoost - realDt * 2.6f).coerceAtLeast(0f)
        reaction = (reaction - realDt * 1.9f).coerceAtLeast(0f)

        val bands = VoiceLevels.bands.value
        var avg = 0f
        for (i in bands.indices) avg += bands[i]
        avg = if (bands.isEmpty()) 0f else (avg / bands.size).coerceIn(0f, 1f)
        audioLevel = animate(audioLevel, if (mode == Mode.LISTENING || mode == Mode.SPEAKING) avg else 0f, 10f)
        val speechTarget = when (mode) {
            Mode.SPEAKING -> maxOf(avg, 0.28f + 0.12f * (0.5f + 0.5f * sin(t * 9f)))
            else -> 0f
        }
        speech = animate(speech, speechTarget.coerceIn(0f, 1f), 14f)

        val targetEyeOpen = when (mode) {
            Mode.IDLE -> 1f
            Mode.LISTENING -> 1.10f
            Mode.THINKING -> 0.90f
            Mode.ACTING -> 0.84f
            Mode.SPEAKING -> 1.04f
            Mode.ERROR -> 0.96f
        }
        eyeOpen = animate(eyeOpen, targetEyeOpen, 9f)
        blinkOpen = animate(blinkOpen, blinkTarget(now), 26f)

        val focused = now < focusUntilMs
        val targetLookX = when {
            focused -> focusX
            mode == Mode.THINKING -> sin(t * 1.7f) * 0.55f
            mode == Mode.ACTING -> sin(t * 1.1f) * 0.28f
            mode == Mode.LISTENING -> sin(t * 0.9f) * 0.20f
            mode == Mode.ERROR -> 0f
            else -> sin(t * 0.55f) * 0.34f + sin(t * 0.23f + 1.1f) * 0.12f
        }
        val targetLookY = when {
            focused -> focusY
            mode == Mode.THINKING -> -0.26f + sin(t * 2.2f) * 0.12f
            mode == Mode.ACTING -> 0.08f
            mode == Mode.ERROR -> 0.14f
            else -> sin(t * 0.47f + 0.8f) * 0.14f
        }
        lookX = animate(lookX, targetLookX.coerceIn(-1f, 1f), 9f)
        lookY = animate(lookY, targetLookY.coerceIn(-1f, 1f), 9f)

        val mainColor = mixColor(tintCurrent, warn, worry)
        val coreColor = mixColor(lighten(tintCurrent, 0.35f), warnCore, worry)
        val brightColor = mixColor(lighten(tintCurrent, 0.65f), Color.WHITE, worry * 0.55f)
        val seamAlpha = (100 + 140 * energyCurrent).toInt().coerceIn(0, 255)

        // Soft aura behind the robot.
        glowPaint.shader = haloShader
        glowPaint.alpha = (235f * energyCurrent * (1f - worry)).toInt().coerceIn(0, 255)
        canvas.drawCircle(cx, cy, r * 2.0f, glowPaint)
        if (worry > 0.01f) {
            glowPaint.shader = warnHaloShader
            glowPaint.alpha = (245f * energyCurrent * worry).toInt().coerceIn(0, 255)
            canvas.drawCircle(cx, cy, r * 2.0f, glowPaint)
        }
        glowPaint.alpha = 255
        glowPaint.shader = null

        // Ground glow under the bust.
        val gy = cy + r * 1.93f
        canvas.save()
        canvas.scale(1f, 0.36f, cx, gy)
        glowPaint.shader = groundShader
        glowPaint.alpha = (225f * energyCurrent * (1f - worry)).toInt().coerceIn(0, 255)
        canvas.drawCircle(cx, gy, r * 1.45f, glowPaint)
        if (worry > 0.01f) {
            glowPaint.shader = warnGroundShader
            glowPaint.alpha = (230f * energyCurrent * worry).toInt().coerceIn(0, 255)
            canvas.drawCircle(cx, gy, r * 1.45f, glowPaint)
        }
        glowPaint.alpha = 255
        glowPaint.shader = null
        canvas.restore()

        val bob = sin(t * 2.1f) * r * 0.055f + sin(t * 1.3f + 0.7f) * r * 0.02f
        val idleTilt = when (mode) {
            Mode.IDLE -> sin(t * 1.05f) * 2.0f
            Mode.THINKING -> sin(t * 1.4f) * 3.5f - 2.2f
            Mode.LISTENING -> sin(t * 1.8f) * 1.8f
            Mode.ACTING -> lookX * 3.2f
            Mode.SPEAKING -> sin(t * 2.4f) * 1.6f
            Mode.ERROR -> sin(t * 34f) * 1.4f
        }
        val shakeX = if (worry > 0.35f) sin(t * 42f) * r * 0.045f * worry else 0f
        val scaleX = scaleCurrent * (1f + 0.05f * squash + 0.04f * pulseBoost)
        val scaleY = scaleCurrent * (1f - 0.065f * squash - 0.03f * pulseBoost + 0.018f * sin(t * 2.6f))

        canvas.save()
        canvas.translate(shakeX, bob)
        canvas.translate(cx, cy)
        canvas.rotate(idleTilt)
        canvas.scale(scaleX, scaleY)
        canvas.translate(-cx, -cy)

        drawBackEffects(canvas, cx, cy, r, t, mainColor, brightColor)

        drawTorso(canvas, cx, cy, r, mainColor, seamAlpha, energyCurrent)
        drawHead(canvas, cx, cy, r, mainColor, coreColor, brightColor, seamAlpha)

        // ---- Visor and face ----
        drawFace(canvas, cx, cy, r, t, mainColor, coreColor, brightColor)

        if (mode == Mode.THINKING && worry < 0.6f) {
            drawThinkingDots(canvas, cx, cy, r, t)
        }

        if (mode == Mode.SPEAKING && worry < 0.5f) {
            drawSpeakingWaves(canvas, cx, cy, r, speech, mainColor)
        }

        // Glass reflection across the visor (drawn last for a clean glassy finish).
        glossRect.set(cx - r * 0.60f, cy - r * 0.33f, cx + r * 0.60f, cy - r * 0.12f)
        linePaint.color = Color.WHITE
        linePaint.alpha = (22 + 10 * energyCurrent).toInt().coerceIn(0, 255)
        linePaint.strokeWidth = r * 0.034f
        canvas.drawArc(glossRect, 202f, 136f, false, linePaint)
        linePaint.alpha = 255

        canvas.restore()
    }

    private fun blinkTarget(now: Long): Float {
        val c = now % 5200L
        return when {
            c in 4360L..4435L -> 0.08f
            c in 4480L..4510L -> 0.55f
            c in 4510L..4555L -> 0.08f
            else -> 1f
        }
    }

    private fun drawBackEffects(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        t: Float,
        mainColor: Int,
        brightColor: Int,
    ) {
        // Tap / action acknowledgement ring.
        if (reaction > 0.01f) {
            val p = 1f - reaction
            val radius = r * (1.42f + p * 0.95f)
            linePaint.color = mainColor
            linePaint.alpha = (reaction * 175f).toInt().coerceIn(0, 255)
            linePaint.strokeWidth = r * 0.055f
            canvas.drawCircle(cx, cy, radius, linePaint)
            linePaint.color = brightColor
            linePaint.alpha = (reaction * 70f).toInt().coerceIn(0, 255)
            linePaint.strokeWidth = r * 0.025f
            canvas.drawCircle(cx, cy, radius * 0.92f, linePaint)
            linePaint.alpha = 255
        }

        // Listening sonar rings, modulated by the microphone level.
        if (mode == Mode.LISTENING && worry < 0.5f) {
            val level = audioLevel.coerceIn(0f, 1f)
            for (i in 0 until 2) {
                val p = (t * (0.55f + 0.25f * level) + i * 0.5f) % 1f
                linePaint.color = mainColor
                linePaint.alpha = ((1f - p) * (90f + 130f * level)).toInt().coerceIn(0, 255)
                linePaint.strokeWidth = r * 0.05f
                canvas.drawCircle(cx, cy, r * (1.12f + p * (0.55f + 0.22f * level)), linePaint)
            }
            linePaint.alpha = 255
        }

        // Focus brackets while executing an action.
        if (mode == Mode.ACTING && worry < 0.5f) {
            linePaint.color = mainColor
            linePaint.alpha = 120
            linePaint.strokeWidth = r * 0.04f
            val orbit = r * 1.28f
            val baseDeg = (t * 95f) % 360f
            canvas.drawArc(cx - orbit, cy - orbit, cx + orbit, cy + orbit, baseDeg, 44f, false, linePaint)
            canvas.drawArc(cx - orbit, cy - orbit, cx + orbit, cy + orbit, baseDeg + 180f, 44f, false, linePaint)
            linePaint.alpha = 255
        }
    }

    private fun drawTorso(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        mainColor: Int,
        seamAlpha: Int,
        energy: Float,
    ) {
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
        linePaint.color = Color.WHITE
        linePaint.alpha = 28
        canvas.drawPath(torsoPath, linePaint)

        // Green seam lines on the shoulders.
        linePaint.color = mainColor
        linePaint.alpha = seamAlpha
        linePaint.strokeWidth = r * 0.05f
        for (side in SIDES) {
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
        linePaint.alpha = (35 + 25 * energy).toInt().coerceIn(0, 255)
        canvas.drawPath(trimPath, linePaint)
        linePaint.strokeWidth = r * 0.05f
        linePaint.alpha = (170 + 70 * energy).toInt().coerceIn(0, 255)
        canvas.drawPath(trimPath, linePaint)

        // Chest status pips: faint idle breath, lively while active.
        val pipY = cy + r * 1.34f
        for (i in 0 until 3) {
            val px = cx + (i - 1) * r * 0.20f
            val wave = 0.5f + 0.5f * sin(modePulsePhase(i))
            val active = when (mode) {
                Mode.IDLE -> 0.22f + 0.18f * wave
                Mode.LISTENING, Mode.SPEAKING, Mode.ACTING -> 0.55f + 0.45f * wave
                Mode.THINKING -> 0.35f + 0.25f * wave
                Mode.ERROR -> 0.5f
            }
            bodyPaint.color = mainColor
            bodyPaint.alpha = (active * 210f * energy).toInt().coerceIn(0, 255)
            canvas.drawCircle(px, pipY, r * 0.035f, bodyPaint)
        }
        bodyPaint.alpha = 255

        // Side ear pods.
        for (side in SIDES) {
            boxRect.set(
                cx + side * r * 1.05f - r * 0.11f,
                cy - r * 0.30f,
                cx + side * r * 1.05f + r * 0.11f,
                cy + r * 0.30f,
            )
            bodyPaint.color = Color.parseColor("#0D110F")
            canvas.drawRoundRect(boxRect, r * 0.11f, r * 0.11f, bodyPaint)
            linePaint.strokeWidth = r * 0.02f
            linePaint.color = Color.WHITE
            linePaint.alpha = 58
            canvas.drawRoundRect(boxRect, r * 0.11f, r * 0.11f, linePaint)
        }
        linePaint.alpha = 255
    }

    private fun modePulsePhase(i: Int): Float {
        val t = SystemClock.uptimeMillis() / 1000f
        val speed = when (mode) {
            Mode.SPEAKING -> 8f
            Mode.LISTENING -> 5f
            Mode.ACTING -> 6f
            Mode.THINKING -> 3.2f
            else -> 1.8f
        }
        return t * speed + i * 1.35f
    }

    private fun drawHead(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        mainColor: Int,
        coreColor: Int,
        brightColor: Int,
        seamAlpha: Int,
    ) {
        bodyPaint.shader = headShader
        canvas.drawCircle(cx, cy, r, bodyPaint)
        bodyPaint.shader = null

        // Rim light on the upper-left edge.
        linePaint.strokeWidth = r * 0.045f
        linePaint.color = Color.WHITE
        linePaint.alpha = 72
        boxRect.set(cx - r * 0.93f, cy - r * 0.93f, cx + r * 0.93f, cy + r * 0.93f)
        canvas.drawArc(boxRect, 195f, 70f, false, linePaint)

        // Small specular droplet on the helmet.
        bodyPaint.color = Color.WHITE
        bodyPaint.alpha = 20
        canvas.drawCircle(cx - r * 0.46f, cy - r * 0.50f, r * 0.075f, bodyPaint)
        bodyPaint.alpha = 255

        // Green seam lines on the helmet crown, running into the visor.
        linePaint.color = mainColor
        linePaint.alpha = seamAlpha
        linePaint.strokeWidth = r * 0.05f
        for (side in SIDES) {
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
        linePaint.alpha = (seamAlpha * 0.85f).toInt().coerceIn(0, 255)
        canvas.drawPath(trimPath, linePaint)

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
        bodyPaint.color = Color.argb(20, 255, 255, 255)
        canvas.drawPath(crownPath, bodyPaint)
        linePaint.strokeWidth = r * 0.03f
        linePaint.color = mixColor(Color.argb(150, 210, 230, 210), brightColor, energyCurrent * 0.25f)
        linePaint.alpha = 150
        canvas.drawPath(crownPath, linePaint)

        // Recessed visor band.
        visorRect.set(cx - r * 0.84f, cy - r * 0.34f, cx + r * 0.84f, cy + r * 0.22f)
        bodyPaint.shader = visorShader
        canvas.drawRoundRect(visorRect, r * 0.30f, r * 0.30f, bodyPaint)
        bodyPaint.shader = null
        linePaint.strokeWidth = r * 0.022f
        linePaint.color = Color.WHITE
        linePaint.alpha = 34
        canvas.drawRoundRect(visorRect, r * 0.30f, r * 0.30f, linePaint)
        linePaint.alpha = 255
    }

    private fun drawFace(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        t: Float,
        mainColor: Int,
        coreColor: Int,
        brightColor: Int,
    ) {
        val gx = lookX * r * 0.075f
        val gy = lookY * r * 0.055f
        val ex = r * 0.34f
        val ey = cy - r * 0.05f
        val open = (eyeOpen * blinkOpen).coerceIn(0.05f, 1.28f)
        val rx = r * 0.18f
        val ry = r * 0.145f

        if (worry < 0.99f) {
            drawHappyEye(canvas, cx - ex + gx, ey + gy, rx, ry, open, mainColor, brightColor, 1f - worry)
            drawHappyEye(canvas, cx + ex + gx, ey + gy, rx, ry, open, mainColor, brightColor, 1f - worry)
        }
        if (worry > 0.01f) {
            drawWorriedEye(canvas, cx - ex + gx, ey + gy, rx, ry, warn, warnCore, worry)
            drawWorriedEye(canvas, cx + ex + gx, ey + gy, rx, ry, warn, warnCore, worry)
            // Subtle worried brows.
            linePaint.strokeWidth = r * 0.042f
            linePaint.color = warn
            linePaint.alpha = (210 * worry).toInt().coerceIn(0, 255)
            canvas.drawLine(cx - ex - rx * 0.85f + gx, ey - r * 0.29f, cx - ex + rx * 0.45f + gx, ey - r * 0.20f, linePaint)
            canvas.drawLine(cx + ex + rx * 0.85f + gx, ey - r * 0.29f, cx + ex - rx * 0.45f + gx, ey - r * 0.20f, linePaint)
            linePaint.alpha = 255
        }

        val my = cy + r * 0.43f
        val mw = r * 0.19f
        if (worry < 0.99f) {
            drawNormalMouth(canvas, cx, my, mw, r, t, mainColor, coreColor, 1f - worry)
        }
        if (worry > 0.01f) {
            mouthRect.set(cx - mw * 0.82f, my + mw * 0.08f, cx + mw * 0.82f, my + mw * 1.20f)
            drawGlowingArc(canvas, mouthRect, 205f, 130f, r * 0.068f, warn, warnCore, worry)
        }
    }

    private fun drawNormalMouth(
        canvas: Canvas,
        cx: Float,
        my: Float,
        mw: Float,
        r: Float,
        t: Float,
        mainColor: Int,
        coreColor: Int,
        alphaMul: Float,
    ) {
        when (mode) {
            Mode.IDLE, Mode.ERROR -> {
                mouthRect.set(cx - mw, my - mw * 0.52f, cx + mw, my + mw * 0.58f)
                drawGlowingArc(canvas, mouthRect, 24f, 132f, r * 0.068f, mainColor, coreColor, alphaMul)
            }
            Mode.LISTENING -> {
                val pulse = 0.90f + 0.10f * sin(t * 4.6f) + 0.16f * audioLevel
                val radius = r * 0.058f * pulse
                glowPaint.color = mainColor
                glowPaint.alpha = (66 * alphaMul).toInt().coerceIn(0, 255)
                canvas.drawCircle(cx, my + r * 0.01f, radius * 2.1f, glowPaint)
                bodyPaint.color = mainColor
                bodyPaint.alpha = (235 * alphaMul).toInt().coerceIn(0, 255)
                canvas.drawCircle(cx, my + r * 0.01f, radius, bodyPaint)
                bodyPaint.color = coreColor
                bodyPaint.alpha = (220 * alphaMul).toInt().coerceIn(0, 255)
                canvas.drawCircle(cx - radius * 0.25f, my - radius * 0.15f, radius * 0.36f, bodyPaint)
                bodyPaint.alpha = 255
                glowPaint.alpha = 255
            }
            Mode.THINKING -> {
                linePaint.color = mainColor
                linePaint.alpha = (220 * alphaMul).toInt().coerceIn(0, 255)
                linePaint.strokeWidth = r * 0.065f
                canvas.drawLine(cx - mw * 0.62f, my, cx + mw * 0.62f, my, linePaint)
                val dotX = cx + sin(t * 2.8f) * mw * 0.52f
                linePaint.color = coreColor
                linePaint.alpha = (240 * alphaMul).toInt().coerceIn(0, 255)
                linePaint.strokeWidth = r * 0.05f
                canvas.drawLine(dotX - mw * 0.05f, my, dotX + mw * 0.05f, my, linePaint)
                linePaint.alpha = 255
            }
            Mode.ACTING -> {
                mouthRect.set(cx - mw * 0.82f, my - mw * 0.45f, cx + mw * 0.82f, my + mw * 0.48f)
                drawGlowingArc(canvas, mouthRect, 30f, 120f, r * 0.060f, mainColor, coreColor, alphaMul)
            }
            Mode.SPEAKING -> {
                val open = (0.22f + 0.78f * speech * (0.55f + 0.45f * sin(t * 13.5f))).coerceIn(0.08f, 1f)
                val halfW = mw * (0.74f + 0.18f * speech)
                val halfH = r * 0.032f + r * 0.135f * open
                glowPaint.color = mainColor
                glowPaint.alpha = (58 * alphaMul).toInt().coerceIn(0, 255)
                canvas.drawRoundRect(cx - halfW * 1.25f, my - halfH * 1.3f, cx + halfW * 1.25f, my + halfH * 1.3f, halfW, halfW, glowPaint)
                mouthRect.set(cx - halfW, my - halfH * 0.55f, cx + halfW, my + halfH * 1.05f)
                bodyPaint.color = mainColor
                bodyPaint.alpha = (240 * alphaMul).toInt().coerceIn(0, 255)
                canvas.drawRoundRect(mouthRect, halfW, halfW, bodyPaint)
                // Bright inner highlight along the top lip.
                bodyPaint.color = coreColor
                bodyPaint.alpha = (210 * alphaMul).toInt().coerceIn(0, 255)
                canvas.drawRoundRect(
                    cx - halfW * 0.62f,
                    my - halfH * 0.30f,
                    cx + halfW * 0.62f,
                    my - halfH * 0.30f + halfH * 0.42f,
                    halfW * 0.62f,
                    halfW * 0.62f,
                    bodyPaint,
                )
                bodyPaint.alpha = 255
                glowPaint.alpha = 255
            }
        }
    }

    private fun drawHappyEye(
        canvas: Canvas,
        x: Float,
        y: Float,
        rx: Float,
        ry: Float,
        open: Float,
        color: Int,
        brightColor: Int,
        alphaMul: Float,
    ) {
        if (alphaMul <= 0.01f) return
        val aMul = alphaMul.coerceIn(0f, 1f)
        val red = Color.red(color)
        val green = Color.green(color)
        val blue = Color.blue(color)

        if (open < 0.17f) {
            // Closed blink line.
            linePaint.color = color
            linePaint.alpha = (210 * aMul).toInt().coerceIn(0, 255)
            linePaint.strokeWidth = ry * 0.40f
            canvas.drawLine(x - rx * 0.75f, y + ry * 0.06f, x + rx * 0.75f, y + ry * 0.06f, linePaint)
            linePaint.color = brightColor
            linePaint.alpha = (180 * aMul).toInt().coerceIn(0, 255)
            linePaint.strokeWidth = ry * 0.14f
            canvas.drawLine(x - rx * 0.58f, y + ry * 0.06f, x + rx * 0.58f, y + ry * 0.06f, linePaint)
            return
        }

        val erx = rx * (0.86f + 0.14f * open)
        val ery = ry * open

        // Soft glow bloom behind the eye.
        glowPaint.color = Color.argb((28 * aMul).toInt(), red, green, blue)
        canvas.drawCircle(x, y - ery * 0.15f, erx * 1.45f, glowPaint)
        glowPaint.color = Color.argb((42 * aMul).toInt(), red, green, blue)
        canvas.drawCircle(x, y - ery * 0.15f, erx * 0.95f, glowPaint)

        // Happy upward crescent arc.
        eyeRect.set(x - erx, y - ery, x + erx, y + ery)
        linePaint.color = color
        linePaint.alpha = (34 * aMul).toInt().coerceIn(0, 255)
        linePaint.strokeWidth = ery * 1.04f
        canvas.drawArc(eyeRect, 200f, 140f, false, linePaint)
        linePaint.alpha = (78 * aMul).toInt().coerceIn(0, 255)
        linePaint.strokeWidth = ery * 0.76f
        canvas.drawArc(eyeRect, 200f, 140f, false, linePaint)
        linePaint.alpha = (255 * aMul).toInt().coerceIn(0, 255)
        linePaint.strokeWidth = ery * 0.48f
        canvas.drawArc(eyeRect, 200f, 140f, false, linePaint)
        linePaint.color = brightColor
        linePaint.alpha = (225 * aMul).toInt().coerceIn(0, 255)
        linePaint.strokeWidth = ery * 0.16f
        canvas.drawArc(eyeRect, 204f, 132f, false, linePaint)
    }

    private fun drawWorriedEye(
        canvas: Canvas,
        x: Float,
        y: Float,
        rx: Float,
        ry: Float,
        color: Int,
        coreColor: Int,
        alphaMul: Float,
    ) {
        val aMul = alphaMul.coerceIn(0f, 1f)
        val red = Color.red(color)
        val green = Color.green(color)
        val blue = Color.blue(color)
        glowPaint.color = Color.argb((36 * aMul).toInt(), red, green, blue)
        canvas.drawCircle(x, y, rx * 1.3f, glowPaint)
        eyeRect.set(x - rx * 0.92f, y - ry * 0.86f, x + rx * 0.92f, y + ry * 0.96f)
        linePaint.color = color
        linePaint.alpha = (112 * aMul).toInt().coerceIn(0, 255)
        linePaint.strokeWidth = ry * 0.70f
        canvas.drawArc(eyeRect, 20f, 140f, false, linePaint)
        linePaint.alpha = (245 * aMul).toInt().coerceIn(0, 255)
        linePaint.strokeWidth = ry * 0.40f
        canvas.drawArc(eyeRect, 20f, 140f, false, linePaint)
        linePaint.color = coreColor
        linePaint.alpha = (220 * aMul).toInt().coerceIn(0, 255)
        linePaint.strokeWidth = ry * 0.14f
        canvas.drawArc(eyeRect, 26f, 128f, false, linePaint)
    }

    private fun drawGlowingArc(
        canvas: Canvas,
        rect: RectF,
        start: Float,
        sweep: Float,
        width: Float,
        color: Int,
        coreColor: Int,
        alphaMul: Float = 1f,
    ) {
        val aMul = alphaMul.coerceIn(0f, 1f)
        linePaint.color = color
        linePaint.alpha = (52 * aMul).toInt().coerceIn(0, 255)
        linePaint.strokeWidth = width * 2.1f
        canvas.drawArc(rect, start, sweep, false, linePaint)
        linePaint.alpha = (130 * aMul).toInt().coerceIn(0, 255)
        linePaint.strokeWidth = width * 1.4f
        canvas.drawArc(rect, start, sweep, false, linePaint)
        linePaint.alpha = (255 * aMul).toInt().coerceIn(0, 255)
        linePaint.strokeWidth = width
        canvas.drawArc(rect, start, sweep, false, linePaint)
        linePaint.color = coreColor
        linePaint.alpha = (230 * aMul).toInt().coerceIn(0, 255)
        linePaint.strokeWidth = width * 0.45f
        canvas.drawArc(rect, start, sweep, false, linePaint)
        linePaint.alpha = 255
    }

    private fun drawThinkingDots(canvas: Canvas, cx: Float, cy: Float, r: Float, t: Float) {
        val orbitR = r * 1.26f
        val base = t * 2.35f
        for (i in 0 until 3) {
            val angle = base + i * (TAU / 3f)
            val px = cx + cos(angle) * orbitR
            val py = cy - r * 0.42f + sin(angle) * orbitR * 0.34f
            val fade = 0.55f + 0.45f * sin(angle + 0.8f)
            glowPaint.color = mixColor(accentBase, Color.WHITE, 0.15f)
            glowPaint.alpha = (200 * fade).toInt().coerceIn(0, 255)
            canvas.drawCircle(px, py, r * 0.075f, glowPaint)
            glowPaint.color = Color.WHITE
            glowPaint.alpha = (180 * fade).toInt().coerceIn(0, 255)
            canvas.drawCircle(px, py, r * 0.030f, glowPaint)
        }
        glowPaint.alpha = 255
    }

    private fun drawSpeakingWaves(canvas: Canvas, cx: Float, cy: Float, r: Float, level: Float, color: Int) {
        if (level <= 0.02f) return
        linePaint.color = color
        linePaint.strokeWidth = r * 0.045f
        for (side in SIDES) {
            for (j in 0 until 2) {
                val radius = r * (1.14f + j * 0.14f)
                val alpha = ((70f - j * 25f) * (0.45f + 0.75f * level)).toInt().coerceIn(0, 255)
                linePaint.alpha = alpha
                val start = if (side > 0) -18f - j * 4f else 162f + j * 4f
                canvas.drawArc(
                    cx - radius, cy - radius, cx + radius, cy + radius,
                    start, 36f, false, linePaint,
                )
            }
        }
        linePaint.alpha = 255
    }

    private fun lighten(color: Int, amount: Float): Int {
        val f = amount.coerceIn(0f, 1f)
        return Color.argb(
            Color.alpha(color),
            (Color.red(color) + (255 - Color.red(color)) * f).toInt().coerceIn(0, 255),
            (Color.green(color) + (255 - Color.green(color)) * f).toInt().coerceIn(0, 255),
            (Color.blue(color) + (255 - Color.blue(color)) * f).toInt().coerceIn(0, 255),
        )
    }

    private fun mixColor(a: Int, b: Int, t: Float): Int {
        val f = t.coerceIn(0f, 1f)
        return Color.argb(
            (Color.alpha(a) + (Color.alpha(b) - Color.alpha(a)) * f).toInt().coerceIn(0, 255),
            (Color.red(a) + (Color.red(b) - Color.red(a)) * f).toInt().coerceIn(0, 255),
            (Color.green(a) + (Color.green(b) - Color.green(a)) * f).toInt().coerceIn(0, 255),
            (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * f).toInt().coerceIn(0, 255),
        )
    }
}
