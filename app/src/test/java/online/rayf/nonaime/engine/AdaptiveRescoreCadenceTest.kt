package online.rayf.nonaime.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveRescoreCadenceTest {

    @Test
    fun adaptiveDelayBounds() {
        assertEquals(115L, AdaptiveRescoreCadence().computeDelayMs())
        assertEquals(155L, AdaptiveRescoreCadence.computeDelayMs(60f))
        assertEquals(115L, AdaptiveRescoreCadence.computeDelayMs(140f))
        assertEquals(95L, AdaptiveRescoreCadence.computeDelayMs(260f))
    }

    @Test
    fun consecutiveNormalKeysSupersedeThePendingTimer() {
        val cadence = AdaptiveRescoreCadence()
        var now = 1000L
        cadence.onKeystroke(now)
        for (interval in listOf(130L, 180L, 150L, 175L)) {
            now += interval
            cadence.onKeystroke(now)
            assertTrue(cadence.computeDelayMs() > 180L)
        }
        cadence.resetBurst()
        assertEquals(115L, cadence.computeDelayMs())
    }

    @Test
    fun emaTracksFastTypingAndIgnoresLongPauses() {
        val cadence = AdaptiveRescoreCadence()
        var t = 1000L
        repeat(15) {
            cadence.onKeystroke(t)
            t += 80L
        }
        assertTrue("Expected EMA to converge near 80ms, got ${cadence.emaInterKeyMs}", cadence.emaInterKeyMs < 95f)
        assertTrue("Expected adaptive delay > 95ms during 80ms/key burst", cadence.computeDelayMs() > 95L)

        val beforePause = cadence.emaInterKeyMs
        // Long pause (>450 ms) must not distort typing-burst cadence
        cadence.onKeystroke(t + 2000L)
        assertEquals(beforePause, cadence.emaInterKeyMs, 1e-4f)
    }
}
