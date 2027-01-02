/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Nona IME Contributors
 */
package online.rayf.nonaime.engine

import kotlin.math.roundToLong

/** Wait past the next expected key during a burst, then rescore once at the pause. */
class AdaptiveRescoreCadence {

    var emaInterKeyMs: Float = DEFAULT_EMA_MS
        private set
    private var lastKeyUptimeMs: Long = 0L
    private var burstDelayMs = 0L

    fun onKeystroke(uptimeMs: Long) {
        burstDelayMs = 0L
        if (lastKeyUptimeMs > 0L) {
            val dt = uptimeMs - lastKeyUptimeMs
            // A 115 ms timer alone would fire between normal 130–180 ms keystrokes.
            if (dt in 1L..180L) burstDelayMs = if (dt < 130L) 155L else 195L
            if (dt in MIN_INTERVAL_MS..MAX_INTERVAL_MS) {
                emaInterKeyMs = emaInterKeyMs * (1f - EMA_ALPHA) + dt * EMA_ALPHA
            }
        }
        lastKeyUptimeMs = uptimeMs
    }

    fun resetBurst() {
        lastKeyUptimeMs = 0L
        burstDelayMs = 0L
    }

    fun computeDelayMs(): Long = maxOf(burstDelayMs, computeDelayMs(emaInterKeyMs))

    companion object {
        const val DEFAULT_EMA_MS = 140f
        private const val MIN_INTERVAL_MS = 35L
        private const val MAX_INTERVAL_MS = 450L
        private const val EMA_ALPHA = 0.22f

        @JvmStatic
        fun computeDelayMs(emaMs: Float): Long {
            val clamped = emaMs.coerceIn(60f, 300f)
            return when {
                clamped < 130f -> (115f + (130f - clamped) * 4f / 7f).roundToLong()
                clamped > 180f -> (115f - (clamped - 180f) * 0.25f).roundToLong().coerceAtLeast(95L)
                else -> 115L
            }
        }
    }
}
