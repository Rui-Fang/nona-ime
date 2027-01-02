package online.rayf.nonaime.input.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CandidateLayoutTest {
    @Test
    fun smallestSpanFitsTextAndPadding() {
        for (phone in listOf(360, 412)) for (fraction in listOf(0.66f, 0.825f)) {
            val width = (phone * fraction).toInt()
            for (font in 18..24) for (chars in listOf(1, 2, 3, 4, 5, 8)) {
                val needed = (font * chars + 16).toFloat()
                for (spans in listOf(listOf(2, 3, 4, 6, 12), listOf(2, 4, 8, 16))) {
                    val total = spans.last()
                    val actual = chooseGridSpan(needed, width, total)
                    assertTrue(actual in spans)
                    assertTrue(actual == total || width * actual >= needed * total)
                    assertTrue(spans.filter { it < actual }.all { width * it < needed * total })
                    if (chars == 4 && total == 12 && needed > width / 3f) assertTrue(actual >= 6)
                }
            }
        }
        assertEquals(12, chooseGridSpan(300f, 240, 12))
    }

    @Test
    fun clippedTrailingPaddingStillCountsVisibleText() {
        val density = 2f
        val right = 738f
        assertTrue(candidateTextFits(right - 13f * density, 720, density))
        assertTrue(candidateTextFits(722f, 720, density))
        assertFalse(candidateTextFits(723f, 720, density))
    }
}
