// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// LUNA fork: ORION companion state bridge

package io.luna.android.overlay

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
        s.equals(listeningLabel, ignoreCase = true) || s.equals("Listening…", ignoreCase = true) ->
            OrionBallView.Mode.LISTENING
        s.equals(connectingLabel, ignoreCase = true) || s.equals("Connecting…", ignoreCase = true) ->
            OrionBallView.Mode.THINKING
        s.equals(workingLabel, ignoreCase = true) || s.startsWith("Working", ignoreCase = true) ||
            s.startsWith("Acting", ignoreCase = true) || s.startsWith("⚡", ignoreCase = false) ->
            OrionBallView.Mode.THINKING
        s.startsWith("Provider error", ignoreCase = true) || s.startsWith("Startup failed", ignoreCase = true) ||
            s.startsWith("Re-enable", ignoreCase = true) || s.startsWith("Reached max", ignoreCase = true) ||
            s.contains("error", ignoreCase = true) || s.contains("failed", ignoreCase = true) ->
            OrionBallView.Mode.ERROR
        else -> OrionBallView.Mode.IDLE
    }
}
