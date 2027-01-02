// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// LUNA fork: ORION companion state bridge and movement geometry

package io.luna.android.overlay

import kotlin.math.max
import kotlin.math.roundToInt

/** Top-left position for the ORION floating window, in screen pixels. */
internal data class OrionPoint(val x: Int, val y: Int)

/**
 * Maps the live assistant session state to an ORION expression.
 * Pure function so it stays unit-testable and cheap on the main thread.
 */
internal fun orionModeFor(
    status: String,
    speaking: Boolean,
    connectingLabel: String,
    listeningLabel: String,
    workingLabel: String,
): OrionBallView.Mode {
    if (speaking) return OrionBallView.Mode.SPEAKING
    val s = status.trim()
    return when {
        s.equals(listeningLabel, ignoreCase = true) ||
            s.equals("Listening…", ignoreCase = true) ||
            s.equals("Listening...", ignoreCase = true) ->
            OrionBallView.Mode.LISTENING
        s.equals(connectingLabel, ignoreCase = true) ||
            s.equals("Connecting…", ignoreCase = true) ||
            s.equals("Connecting...", ignoreCase = true) ||
            s.startsWith("Connecting", ignoreCase = true) ||
            s.startsWith("Reconnecting", ignoreCase = true) ->
            OrionBallView.Mode.THINKING
        s.startsWith("Provider error", ignoreCase = true) ||
            s.startsWith("Startup failed", ignoreCase = true) ||
            s.startsWith("Re-enable", ignoreCase = true) ||
            s.startsWith("Reached max", ignoreCase = true) ||
            s.contains("error", ignoreCase = true) ||
            s.contains("failed", ignoreCase = true) ->
            OrionBallView.Mode.ERROR
        s.equals(workingLabel, ignoreCase = true) ||
            s.startsWith("Working", ignoreCase = true) ||
            s.startsWith("Acting", ignoreCase = true) ||
            s.startsWith("Executing", ignoreCase = true) ||
            s.startsWith("Running", ignoreCase = true) ||
            s.startsWith("Switching", ignoreCase = true) ||
            s.startsWith("Turbo switch", ignoreCase = true) ||
            s.startsWith("⚡", ignoreCase = false) ||
            s.contains("Instant", ignoreCase = true) ->
            OrionBallView.Mode.ACTING
        else -> OrionBallView.Mode.IDLE
    }
}

/**
 * Picks a perch for ORION near a screen action point without covering the point.
 * Chooses the side (left, right, above or below) with the most free space so the
 * touchable robot window never intercepts the accessibility gesture it accompanies.
 */
internal fun orionPerchFor(
    targetX: Float,
    targetY: Float,
    orionSize: Int,
    screenWidth: Int,
    screenHeight: Int,
    minY: Int,
    maxY: Int,
    marginPx: Int,
): OrionPoint {
    val size = orionSize.coerceAtLeast(1)
    val maxX = (screenWidth - size).coerceAtLeast(0)
    val topLimit = minY.coerceIn(0, (screenHeight - size).coerceAtLeast(0))
    val bottomLimit = maxY.coerceIn(topLimit, (screenHeight - size).coerceAtLeast(topLimit))
    val tx = targetX.coerceIn(0f, screenWidth.toFloat())
    val ty = targetY.coerceIn(0f, screenHeight.toFloat())

    val spaceRight = screenWidth - tx - marginPx - size
    val spaceLeft = tx - marginPx - size
    val spaceBelow = screenHeight - ty - marginPx - size
    val spaceAbove = ty - marginPx - size
    val best = max(max(spaceRight, spaceLeft), max(spaceBelow, spaceAbove))

    val centeredY = (ty - size / 2f).roundToInt().coerceIn(topLimit, bottomLimit)
    val centeredX = (tx - size / 2f).roundToInt().coerceIn(0, maxX)
    return when {
        best == spaceRight -> OrionPoint(
            x = (tx + marginPx).roundToInt().coerceIn(0, maxX),
            y = centeredY,
        )
        best == spaceLeft -> OrionPoint(
            x = (tx - marginPx - size).roundToInt().coerceIn(0, maxX),
            y = centeredY,
        )
        best == spaceBelow -> OrionPoint(
            x = centeredX,
            y = (ty + marginPx).roundToInt().coerceIn(topLimit, bottomLimit),
        )
        else -> OrionPoint(
            x = centeredX,
            y = (ty - marginPx - size).roundToInt().coerceIn(topLimit, bottomLimit),
        )
    }
}
