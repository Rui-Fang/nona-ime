package org.fcitx.fcitx5.android.input.keyboard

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
}
