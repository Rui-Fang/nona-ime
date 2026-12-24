package online.rayf.nonaime.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveRescoreCadenceTest {

    @Test
    fun defaultCadenceTargets80ms() {
        val cadence = AdaptiveRescoreCadence()
        assertEquals(80L, cadence.computeDelayMs())
    }

    @Test
    fun fastBurstExtendsDebounceAboveInterKeyIntervalAndSlowTypingStaysSnappy() {
        // Fast burst (~75 ms/key) extends delay above 100 ms to suppress mid-burst neural runs
        val fastDelay = AdaptiveRescoreCadence.computeDelayMs(75f)
        assertTrue("Expected fast burst delay in 100..115ms, got $fastDelay", fastDelay in 100L..115L)

        // Normal cadence (140 ms/key) stays right at 80 ms
        assertEquals(80L, AdaptiveRescoreCadence.computeDelayMs(140f))

        // Deliberate slow typing (260 ms/key) trims slightly for snappy feedback
        val slowDelay = AdaptiveRescoreCadence.computeDelayMs(260f)
        assertTrue("Expected slow typing delay in 70..75ms, got $slowDelay", slowDelay in 70L..75L)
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
