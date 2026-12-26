package online.rayf.nonaime.input

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class SmartPunctuationTest {

    @Test
    fun convertsPeriodAndColonAfterAsciiDigitsOrLettersWhenEnabled() {
        assertEquals(".", SmartPunctuation.transform("。", '3', enabled = true))
        assertEquals(":", SmartPunctuation.transform("：", '2', enabled = true))
        assertEquals(".", SmartPunctuation.transform("。", 'b', enabled = true))
        assertEquals(":", SmartPunctuation.transform("：", 'Z', enabled = true))

        // Unchanged after Chinese, spaces, null, or when disabled
        assertEquals("。", SmartPunctuation.transform("。", '好', enabled = true))
        assertEquals("：", SmartPunctuation.transform("：", ' ', enabled = true))
        assertEquals("。", SmartPunctuation.transform("。", null, enabled = true))
        assertEquals("。", SmartPunctuation.transform("。", '3', enabled = false))
        assertEquals("，", SmartPunctuation.transform("，", '3', enabled = true))
    }

    @Test
    fun computesBackwardDeletionStepsForEnglishCjkEmojiAndNewlines() {
        // English words with spaces: "hello world " -> ["world " (6), "hello world " (12)]
        val enSteps = SmartPunctuation.computeBackwardDeletionSteps("hello world ")
        assertArrayEquals(intArrayOf(6, 12), enSteps)

        // CJK chunks (2 chars per step) stopping cleanly at punctuation: "你好，世界和平" -> "和平"(2), "世界"(4), "，"(5), "你好"(7)
        val zhSteps = SmartPunctuation.computeBackwardDeletionSteps("你好，世界和平")
        assertArrayEquals(intArrayOf(2, 4, 5, 7), zhSteps)

        // Surrogate-pair emoji treated as a single UTF-16 step (2 code units)
        val emojiSteps = SmartPunctuation.computeBackwardDeletionSteps("hi😊")
        assertArrayEquals(intArrayOf(2, 4), emojiSteps)

        // Multi-codepoint emojis (variation selector ❤️, ZWJ 🧑‍💻, regional flag 🇨🇳) deleted atomically
        val heart = "a❤️" // 'a' (1) + U+2764 U+FE0F (2) = len 3
        assertArrayEquals(intArrayOf(2, 3), SmartPunctuation.computeBackwardDeletionSteps(heart))

        val flag = "go🇨🇳🇺🇸" // "go" (2) + 🇨🇳 (4) + 🇺🇸 (4) = len 10
        assertArrayEquals(intArrayOf(4, 8, 10), SmartPunctuation.computeBackwardDeletionSteps(flag))

        val zwj = "ok🧑‍💻" // "ok" (2) + 🧑‍💻 (5 UTF-16 code units) = len 7
        assertArrayEquals(intArrayOf(5, 7), SmartPunctuation.computeBackwardDeletionSteps(zwj))

        val skinTone = "hi👍🏽" // "hi" (2) + 👍🏽 (4 UTF-16 code units) = len 6
        assertArrayEquals(intArrayOf(4, 6), SmartPunctuation.computeBackwardDeletionSteps(skinTone))

        // CRLF deleted atomically
        val crlfSteps = SmartPunctuation.computeBackwardDeletionSteps("a\r\n")
        assertArrayEquals(intArrayOf(2, 3), crlfSteps)
    }
}
