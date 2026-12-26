package online.rayf.nonaime.input.keyboard

import org.junit.Assert.assertEquals
import org.junit.Test

class FlickUpGestureTest {

    // 3x density phone, standard T9 key 84dp x 52dp
    private val density = 3f
    private val touchSlop = 8f * density
    private val t9W = 84f * density
    private val t9H = 52f * density

    @Test
    fun shortThumbLiftOffRollDoesNotTriggerFlickUp() {
        // 24dp and 36dp upward rolls (which previously triggered at 22dp) stay in CORRIDOR, never ACTIVE
        val r24 = FlickUpGesture.evaluate(
            downX = 300f, downY = 300f,
            curX = 300f, curY = 300f - 24f * density,
            keyWidthPx = t9W, keyHeightPx = t9H,
            density = density, touchSlopPx = touchSlop,
            wasActive = false, hasDriftedKey = false
        )
        assertEquals(FlickUpGesture.Result.CORRIDOR, r24)

        val r36 = FlickUpGesture.evaluate(
            downX = 300f, downY = 300f,
            curX = 300f, curY = 300f - 36f * density,
            keyWidthPx = t9W, keyHeightPx = t9H,
            density = density, touchSlopPx = touchSlop,
            wasActive = false, hasDriftedKey = false
        )
        assertEquals(FlickUpGesture.Result.CORRIDOR, r36)
    }

    @Test
    fun diagonalSlideDoesNotTriggerFlickUp() {
        // 48dp up + 30dp sideways (~32 deg off vertical) rejected as OUTSIDE
        val diag = FlickUpGesture.evaluate(
            downX = 300f, downY = 300f,
            curX = 300f + 30f * density, curY = 300f - 48f * density,
            keyWidthPx = t9W, keyHeightPx = t9H,
            density = density, touchSlopPx = touchSlop,
            wasActive = false, hasDriftedKey = false
        )
        assertEquals(FlickUpGesture.Result.OUTSIDE, diag)
    }

    @Test
    fun deliberateVerticalFlickActivatesAndCancelsWithHysteresis() {
        // 46dp straight up exceeds max(42dp, 0.85 * 52dp = 44.2dp) -> ACTIVE
        val active = FlickUpGesture.evaluate(
            downX = 300f, downY = 300f,
            curX = 300f + 8f * density, curY = 300f - 46f * density,
            keyWidthPx = t9W, keyHeightPx = t9H,
            density = density, touchSlopPx = touchSlop,
            wasActive = false, hasDriftedKey = false
        )
        assertEquals(FlickUpGesture.Result.ACTIVE, active)

        // Slight pullback to 34dp stays ACTIVE (above 44.2 * 0.65 = 28.7dp hysteresis)
        val held = FlickUpGesture.evaluate(
            downX = 300f, downY = 300f,
            curX = 300f + 8f * density, curY = 300f - 34f * density,
            keyWidthPx = t9W, keyHeightPx = t9H,
            density = density, touchSlopPx = touchSlop,
            wasActive = true, hasDriftedKey = false
        )
        assertEquals(FlickUpGesture.Result.ACTIVE, held)

        // Pulling back down to 22dp cancels back to OUTSIDE
        val cancelled = FlickUpGesture.evaluate(
            downX = 300f, downY = 300f,
            curX = 300f, curY = 300f - 22f * density,
            keyWidthPx = t9W, keyHeightPx = t9H,
            density = density, touchSlopPx = touchSlop,
            wasActive = true, hasDriftedKey = false
        )
        assertEquals(FlickUpGesture.Result.OUTSIDE, cancelled)
    }

    @Test
    fun driftedPointerCannotTriggerFlickUp() {
        val res = FlickUpGesture.evaluate(
            downX = 300f, downY = 300f,
            curX = 300f, curY = 300f - 60f * density,
            keyWidthPx = t9W, keyHeightPx = t9H,
            density = density, touchSlopPx = touchSlop,
            wasActive = false, hasDriftedKey = true
        )
        assertEquals(FlickUpGesture.Result.OUTSIDE, res)
    }
}
