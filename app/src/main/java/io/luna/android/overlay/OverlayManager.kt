// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package io.luna.android.overlay

import android.animation.ValueAnimator
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
import android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
import android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
import android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
import android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
import android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
import android.view.animation.Interpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import io.luna.android.R
import io.luna.android.service.ControlAccessibilityService
import io.luna.android.ui.MainActivity
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Coordinates LUNA's Accessibility overlay windows:
 * - the single persistent ORION floating robot (the only touchable overlay),
 * - transient ink highlights and status banners,
 * - opt-in draggable OLED Answer Card and confirmation card.
 *
 * There is no separate cursor window: ORION itself glides to a safe perch near each
 * tap/swipe, looks toward the action point and reacts while the gesture runs.
 */
class OverlayManager(
    private val service: ControlAccessibilityService,
    announcementMs: Long = 3500L,
    private val useAnswerCard: Boolean = false,
    private val onStopRequested: () -> Unit = {},
) : AutoCloseable {
    private val windowMgr = service.getSystemService(WindowManager::class.java)!!
    private val density = service.resources.displayMetrics.density
    private fun px(dp: Int): Int = (dp * density).roundToInt()

    private val screenWidth = windowMgr.maximumWindowMetrics.bounds.width()
    private val screenHeight = windowMgr.maximumWindowMetrics.bounds.height()
    private val safeTop = windowMgr.maximumWindowMetrics.windowInsets
        .getInsetsIgnoringVisibility(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout())
        .top
    private val safeBottom = maxOf(px(24), windowMgr.maximumWindowMetrics.windowInsets
        .getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())
        .bottom + px(8))
    private val orionSize = px(88)
    private val maxOrionX = (screenWidth - orionSize).coerceAtLeast(0).toFloat()
    private val minOrionY = safeTop.toFloat()
    private val maxOrionY = (screenHeight - orionSize - safeBottom).coerceAtLeast(safeTop).toFloat()
    private val perchMargin = px(12)

    private val fluidEase: Interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)

    private val inkCanvas = InkView(service)
    private val statusBanner = BannerView(service, displayDurationMs = announcementMs)
    val confirm = ConfirmOverlay(service)

    private var orionPressed = false
    private var orionX = 0f
    private var orionY = 0f
    private var orionMotion: ValueAnimator? = null

    private val orion = OrionBallView(service).apply {
        setListener(object : OrionBallView.Listener {
            override fun onTap() {
                openVoiceAssistant()
            }

            override fun onDragStart() {
                orionMotion?.cancel()
            }

            override fun onDragBy(dx: Float, dy: Float) {
                moveOrionBy(dx, dy)
            }

            override fun onDragEnd(velocityX: Float, velocityY: Float) {
                settleOrionAfterDrag(velocityX, velocityY)
            }

            override fun onPressChanged(pressed: Boolean) {
                orionPressed = pressed
                if (pressed) orionMotion?.cancel()
            }
        })
    }
    private var orionParams: WindowManager.LayoutParams? = null

    private var answerCard: AnswerCardView? = null
    private var answerCardParams: WindowManager.LayoutParams? = null

    private val passthroughRoot = FrameLayout(service).apply {
        clipChildren = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(inkCanvas, MATCH_PARENT, MATCH_PARENT)
        addView(
            statusBanner,
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                setMargins(px(16), safeTop + px(58), px(16), px(48))
            },
        )
    }

    init {
        // Window 1: ink highlights & status banner (non-touchable).
        windowMgr.addView(passthroughRoot, makeParams(MATCH_PARENT, MATCH_PARENT, FLAG_NOT_TOUCHABLE or FLAG_KEEP_SCREEN_ON))
        // Window 2: ORION floating robot (the only persistent floating control; touchable for tap + drag).
        val params = makeParams(orionSize, orionSize, 0).apply {
            gravity = Gravity.TOP or Gravity.START
            x = maxOrionX.roundToInt()
            y = ((screenHeight * 0.62f).toInt() - orionSize / 2)
                .coerceIn(minOrionY.toInt() + px(32), maxOrionY.toInt().coerceAtLeast(minOrionY.toInt() + px(32)))
        }
        orionParams = params
        orionX = params.x.toFloat()
        orionY = params.y.toFloat()
        runCatching { windowMgr.addView(orion, params) }
    }

    internal fun setOrionMode(mode: OrionBallView.Mode) {
        orion.setMode(mode)
    }

    internal fun isOrionPressed(): Boolean = orionPressed

    private fun clampOrionX(value: Float): Float = value.coerceIn(0f, maxOrionX)

    private fun clampOrionY(value: Float): Float = value.coerceIn(minOrionY, maxOrionY)

    private fun applyOrionPosition() {
        val p = orionParams ?: return
        val nx = orionX.roundToInt()
        val ny = orionY.roundToInt()
        if (p.x == nx && p.y == ny) return
        p.x = nx
        p.y = ny
        if (orion.parent != null) {
            runCatching { windowMgr.updateViewLayout(orion, p) }
        }
    }

    private fun animateOrionTo(targetX: Float, targetY: Float, durationMs: Long, interpolator: Interpolator) {
        val ex = clampOrionX(targetX)
        val ey = clampOrionY(targetY)
        orionMotion?.cancel()
        val sx = orionX
        val sy = orionY
        if (!ValueAnimator.areAnimatorsEnabled() || durationMs <= 0L || (abs(ex - sx) < 0.5f && abs(ey - sy) < 0.5f)) {
            orionX = ex
            orionY = ey
            applyOrionPosition()
            return
        }
        orionMotion = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            this.interpolator = interpolator
            addUpdateListener {
                val f = it.animatedValue as Float
                orionX = sx + (ex - sx) * f
                orionY = sy + (ey - sy) * f
                applyOrionPosition()
            }
            start()
        }
    }

    private fun moveOrionBy(dx: Float, dy: Float) {
        orionX = clampOrionX(orionX + dx)
        orionY = clampOrionY(orionY + dy)
        applyOrionPosition()
    }

    private fun settleOrionAfterDrag(velocityX: Float, velocityY: Float) {
        val predictedCenterX = orionX + orionSize / 2f + velocityX.coerceIn(-5000f, 5000f) * 0.08f
        val targetX = if (predictedCenterX < screenWidth / 2f) 0f else maxOrionX
        val targetY = clampOrionY(orionY + velocityY.coerceIn(-4000f, 4000f) * 0.06f)
        animateOrionTo(targetX, targetY, 320L, fluidEase)
    }

    /** Returns true while the user is actively pressing or dragging the ORION robot. */
    fun isRobotPressed(): Boolean = orionPressed

    fun setPillState(@Suppress("UNUSED_PARAMETER") label: String, accentColor: Int = 0xff39ff14.toInt()) {
        orion.setTint(accentColor)
    }

    /** Yields to a human touch: ORION settles on the nearest screen edge without jumping on top of the user. */
    fun onHumanTouch() {
        if (orionPressed) return
        val centerX = orionX + orionSize / 2f
        val targetX = if (centerX < screenWidth / 2f) 0f else maxOrionX
        animateOrionTo(targetX, clampOrionY(orionY), 300L, fluidEase)
        orion.clearGaze()
    }

    private fun openVoiceAssistant() {
        // Show the listening animation right away, then open the voice assistant interface.
        orion.setMode(OrionBallView.Mode.LISTENING)
        orion.pulseReaction(1f)
        runCatching {
            val intent = Intent(service, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_OPEN_VOICE, true)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION,
                )
            service.startActivity(intent)
        }
    }

    fun connected(@Suppress("UNUSED_PARAMETER") voice: Boolean) {
        orion.setTint(0xff39ff14.toInt())
    }

    fun announce(message: String): Boolean {
        val cleaned = message.trim()
        if (cleaned.isEmpty()) return false
        if (useAnswerCard) {
            return showAnswer("", cleaned)
        }
        return statusBanner.show(cleaned)
    }

    fun showAnswer(title: String, text: String): Boolean {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return false
        if (!useAnswerCard) {
            val combined = if (title.isNotBlank()) "$title: $cleaned" else cleaned
            return statusBanner.show(combined)
        }
        statusBanner.dismiss()
        val existing = answerCard
        if (existing != null && existing.parent != null) {
            existing.setContent(title, cleaned)
            return true
        }
        val cardWidth = (windowMgr.maximumWindowMetrics.bounds.width() - px(32)).coerceIn(px(260), px(420))
        val params = makeParams(cardWidth, WRAP_CONTENT, 0).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = safeTop + px(62)
        }
        val card = AnswerCardView(
            context = service,
            onDragDeltaY = { dy ->
                val p = answerCardParams ?: return@AnswerCardView
                val maxY = (screenHeight - px(160)).coerceAtLeast(safeTop + px(62))
                p.y = (p.y + dy).coerceIn(safeTop + px(56), maxY)
                answerCard?.takeIf { it.parent != null }?.let { v ->
                    runCatching { windowMgr.updateViewLayout(v, p) }
                }
            },
            onDismissRequested = { dismissAnswerCard() },
        )
        card.setContent(title, cleaned)
        answerCard = card
        answerCardParams = params
        return runCatching {
            windowMgr.addView(card, params)
            true
        }.getOrDefault(false)
    }

    fun dismissAnswerCard() {
        val card = answerCard ?: return
        answerCard = null
        answerCardParams = null
        if (card.parent != null) {
            runCatching { windowMgr.removeViewImmediate(card) }
        }
    }

    fun highlight(x: Float, y: Float, radius: Float = 36f, label: String = "", colorHex: String = "#39ff14"): Boolean {
        if (!passthroughRoot.isAttachedToWindow) return false
        val cx = orionX + orionSize / 2f
        val cy = orionY + orionSize * 0.48f
        orion.focusOn((x - cx) / (orionSize * 0.5f), (y - cy) / (orionSize * 0.5f), holdMs = 1500L)
        return inkCanvas.addHighlight(x, y, radius, label, colorHex)
    }

    fun clearInk() {
        inkCanvas.clear()
        statusBanner.dismiss()
    }

    /** Glides ORION to a safe perch near a tap point and makes it look at the target. */
    fun point(x: Float, y: Float, press: Boolean, travelMs: Long = 65L) {
        if (orion.parent == null) return
        val perch = orionPerchFor(
            targetX = x,
            targetY = y,
            orionSize = orionSize,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            minY = minOrionY.toInt(),
            maxY = maxOrionY.toInt(),
            marginPx = perchMargin,
        )
        val duration = maxOf(travelMs, if (press) 190L else 150L).coerceIn(140L, 380L)
        animateOrionTo(perch.x.toFloat(), perch.y.toFloat(), duration, fluidEase)
        val cx = perch.x + orionSize / 2f
        val cy = perch.y + orionSize * 0.48f
        orion.focusOn((x - cx) / (orionSize * 0.5f), (y - cy) / (orionSize * 0.5f), holdMs = 1500L)
        orion.pulseReaction(if (press) 0.9f else 0.4f)
    }

    /** Glides ORION near the end of a swipe and keeps its eyes on the motion target. */
    fun drag(fromX: Float, fromY: Float, toX: Float, toY: Float, durationMs: Long = 200L) {
        if (orion.parent == null) return
        val perch = orionPerchFor(
            targetX = toX,
            targetY = toY,
            orionSize = orionSize,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            minY = minOrionY.toInt(),
            maxY = maxOrionY.toInt(),
            marginPx = perchMargin,
        )
        val duration = (durationMs + 120L).coerceIn(180L, 420L)
        animateOrionTo(perch.x.toFloat(), perch.y.toFloat(), duration, fluidEase)
        val cx = perch.x + orionSize / 2f
        val cy = perch.y + orionSize * 0.48f
        orion.focusOn((toX - cx) / (orionSize * 0.5f), (toY - cy) / (orionSize * 0.5f), holdMs = 1500L)
        orion.pulseReaction(0.55f)
    }

    fun targetChanged(available: Boolean) {
        inkCanvas.clear()
        statusBanner.dismiss()
        if (!available) orion.clearGaze()
    }

    fun showEndPill(message: String): Boolean {
        if (ControlAccessibilityService.instance !== service || passthroughRoot.parent == null) return false
        close()
        val glider = service.getDrawable(R.drawable.ic_luna_mark)?.apply { setBounds(0, 0, px(18), px(18)) }
        val pill = TextView(service).apply {
            text = message
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(0xe60a0f0a.toInt())
                cornerRadius = px(999).toFloat()
                setStroke(maxOf(1, px(1)), 0x33ffffff)
            }
            if (glider != null) setCompoundDrawables(glider, null, null, null)
            compoundDrawablePadding = px(8)
            setPadding(px(16), px(9), px(16), px(9))
        }
        windowMgr.addView(
            pill,
            makeParams(WRAP_CONTENT, WRAP_CONTENT, FLAG_NOT_TOUCHABLE).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = safeTop + px(8)
            },
        )
        service.keepEndPill(pill, 4200L)
        return true
    }

    override fun close() {
        orionMotion?.cancel()
        orionMotion = null
        orionPressed = false
        runCatching { confirm.dismiss() }
        if (orion.parent != null) {
            runCatching { windowMgr.removeViewImmediate(orion) }
        }
        dismissAnswerCard()
        VoiceLevels.reset()
        inkCanvas.clear()
        statusBanner.dismiss()
        if (passthroughRoot.parent != null) {
            runCatching { windowMgr.removeViewImmediate(passthroughRoot) }
        }
    }

    private fun makeParams(w: Int, h: Int, extraFlags: Int): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            w,
            h,
            TYPE_ACCESSIBILITY_OVERLAY,
            FLAG_NOT_FOCUSABLE or FLAG_LAYOUT_IN_SCREEN or extraFlags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
}
