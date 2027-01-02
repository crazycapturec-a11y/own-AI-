// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// LUNA fork: ORION companion state and movement tests

package io.luna.android

import io.luna.android.overlay.OrionBallView
import io.luna.android.overlay.orionModeFor
import io.luna.android.overlay.orionPerchFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrionCompanionTest {
    private fun mode(status: String, speaking: Boolean = false) = orionModeFor(
        status = status,
        speaking = speaking,
        connectingLabel = "Connecting…",
        listeningLabel = "Listening…",
        workingLabel = "Working…",
    )

    @Test
    fun `maps live assistant states to ORION expressions`() {
        assertEquals(OrionBallView.Mode.LISTENING, mode("Listening…"))
        assertEquals(OrionBallView.Mode.THINKING, mode("Connecting…"))
        assertEquals(OrionBallView.Mode.ACTING, mode("Working…"))
        assertEquals(OrionBallView.Mode.ACTING, mode("Acting…"))
        assertEquals(OrionBallView.Mode.ACTING, mode("⚡ Instant…"))
        assertEquals(OrionBallView.Mode.ERROR, mode("Provider error: network"))
        assertEquals(OrionBallView.Mode.ERROR, mode("Startup failed: permission"))
        assertEquals(OrionBallView.Mode.IDLE, mode("Stopped"))
    }

    @Test
    fun `speaking overrides status until audio stops`() {
        assertEquals(OrionBallView.Mode.SPEAKING, mode("Listening…", speaking = true))
        assertEquals(OrionBallView.Mode.SPEAKING, mode("Working…", speaking = true))
    }

    @Test
    fun `orion perch stays in bounds and never covers the action point`() {
        val size = 264
        val width = 1080
        val height = 2400
        val minY = 72
        val maxY = height - size - 72
        val margin = 36
        val targets = listOf(
            540f to 1200f,
            80f to 120f,
            1020f to 2300f,
            540f to 90f,
            60f to 1300f,
            1020f to 800f,
        )
        for ((tx, ty) in targets) {
            val perch = orionPerchFor(tx, ty, size, width, height, minY, maxY, margin)
            assertTrue("x in bounds for $tx,$ty: ${perch.x}", perch.x in 0..(width - size))
            assertTrue("y in bounds for $tx,$ty: ${perch.y}", perch.y in minY..maxY)
            val coversPoint = tx >= perch.x && tx <= perch.x + size &&
                ty >= perch.y && ty <= perch.y + size
            assertFalse("ORION covers target $tx,$ty at ${perch.x},${perch.y}", coversPoint)
        }
    }
}
