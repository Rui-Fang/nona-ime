/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Nona IME Contributors
 */
package online.rayf.nonaime.engine

import kotlin.math.roundToLong

/**
 * Cadence-adaptive debounce timer centered around ~80 ms for background neural sentence rescoring.
 *
 * - Normal typing cadence (130–180 ms/key): 80 ms debounce.
 * - Rapid typing burst (<130 ms/key): smoothly extends up to 115 ms so consecutive keystrokes
 *   supersede intermediate timers and run the neural model once at the end of a burst.
 * - Slower deliberate typing (>180 ms/key): trims down toward 70 ms for prompt candidate updates.
 */
class AdaptiveRescoreCadence {

    var emaInterKeyMs: Float = DEFAULT_EMA_MS
        private set
    private var lastKeyUptimeMs: Long = 0L

    fun onKeystroke(uptimeMs: Long) {
        if (lastKeyUptimeMs > 0L) {
            val dt = uptimeMs - lastKeyUptimeMs
            if (dt in MIN_INTERVAL_MS..MAX_INTERVAL_MS) {
                emaInterKeyMs = emaInterKeyMs * (1f - EMA_ALPHA) + dt * EMA_ALPHA
            }
        }
        lastKeyUptimeMs = uptimeMs
    }

    fun resetBurst() {
        lastKeyUptimeMs = 0L
    }

    fun computeDelayMs(): Long = computeDelayMs(emaInterKeyMs)

    companion object {
        const val DEFAULT_EMA_MS = 140f
        private const val MIN_INTERVAL_MS = 35L
        private const val MAX_INTERVAL_MS = 450L
        private const val EMA_ALPHA = 0.22f

        @JvmStatic
        fun computeDelayMs(emaMs: Float): Long {
            val clamped = emaMs.coerceIn(60f, 300f)
            return when {
                clamped < 130f -> (80f + (130f - clamped) * 0.50f).roundToLong().coerceIn(80L, 115L)
                clamped > 180f -> (80f - (clamped - 180f) * 0.10f).roundToLong().coerceIn(70L, 80L)
                else -> 80L
            }
        }
    }
}
