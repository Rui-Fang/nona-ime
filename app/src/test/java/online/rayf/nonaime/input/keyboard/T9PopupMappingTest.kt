package online.rayf.nonaime.input.keyboard

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class T9PopupMappingTest {

    @Test
    fun key1MapsToSingleRowQuickSymbols() {
        val spec = T9PopupMapping.specForDigit('1')
        assertNotNull(spec)
        spec!!
        assertArrayEquals(arrayOf("1", "@", ".", "/", ":"), spec.row)
        assertEquals(0, spec.initialFocusColumn)
    }

    @Test
    fun keys2Through9MapToSingleRowWithCenteredDigit() {
        val expectedLetters = mapOf(
            '2' to "abc", '3' to "def", '4' to "ghi", '5' to "jkl",
            '6' to "mno", '7' to "pqrs", '8' to "tuv", '9' to "wxyz"
        )
        for ((digit, letters) in expectedLetters) {
            val spec = T9PopupMapping.specForDigit(digit)
            assertNotNull("Expected spec for $digit", spec)
            spec!!
            val row = spec.row
            assertEquals(letters.length * 2 + 1, row.size)
            val centerIdx = letters.length
            assertEquals(digit.toString(), row[centerIdx])
            for (i in letters.indices) {
                assertEquals(letters[i].toString(), row[i])
                assertEquals(letters[i].uppercaseChar().toString(), row[centerIdx + 1 + i])
            }
            assertEquals(centerIdx, spec.initialFocusColumn)
        }
    }

    @Test
    fun invalidDigitReturnsNull() {
        assertNull(T9PopupMapping.specForDigit('0'))
        assertNull(T9PopupMapping.specForDigit('*'))
    }

    @Test
    fun resolveSlideIndexIgnoresMicroJitterAndTracksRelativeOffset() {
        val spec2 = T9PopupMapping.specForDigit('2')!!
        // Small thumb jitter (< 18px threshold) stays locked on '2' (index 3) and does not jump to 'A'
        val (idxJitter, unlockedJitter) = T9PopupMapping.resolveSlideIndex(
            spec = spec2, dxPx = 12f, cellWidthPx = 90f, unlockThresholdPx = 18f, alreadyUnlocked = false
        )
        assertEquals(3, idxJitter)
        assertEquals("2", spec2.row[idxJitter])
        assertEquals(false, unlockedJitter)

        // Intentional rightward slide by 1 cell selects 'A' (index 4)
        val (idxRight, unlockedRight) = T9PopupMapping.resolveSlideIndex(
            spec = spec2, dxPx = 92f, cellWidthPx = 90f, unlockThresholdPx = 18f, alreadyUnlocked = false
        )
        assertEquals(4, idxRight)
        assertEquals("A", spec2.row[idxRight])
        assertEquals(true, unlockedRight)

        // Key '1' jitter stays on '1' (index 0); sliding right 1 cell selects '@' (index 1)
        val spec1 = T9PopupMapping.specForDigit('1')!!
        val (idx1Jitter, _) = T9PopupMapping.resolveSlideIndex(
            spec = spec1, dxPx = 10f, cellWidthPx = 90f, unlockThresholdPx = 18f, alreadyUnlocked = false
        )
        assertEquals("1", spec1.row[idx1Jitter])
        val (idx1Right, _) = T9PopupMapping.resolveSlideIndex(
            spec = spec1, dxPx = 88f, cellWidthPx = 90f, unlockThresholdPx = 18f, alreadyUnlocked = false
        )
        assertEquals("@", spec1.row[idx1Right])
    }
}
