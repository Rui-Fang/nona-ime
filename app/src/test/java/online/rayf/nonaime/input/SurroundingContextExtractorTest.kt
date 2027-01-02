/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 T9 Contributors
 */
package online.rayf.nonaime.input

import org.junit.Assert.assertEquals
import org.junit.Test

class SurroundingContextExtractorTest {

    @Test
    fun extractsTrailingHanClauseAndStopsAtPunctuation() {
        assertEquals("今天天气", SurroundingContextExtractor.extract("你好，今天天气"))
        assertEquals("北京", SurroundingContextExtractor.extract("Hello 北京"))
        assertEquals("测试", SurroundingContextExtractor.extract("第一行\n测试"))
    }

    @Test
    fun resetsAtClauseBoundaryPunctuationOrWhitespace() {
        assertEquals("", SurroundingContextExtractor.extract("今天天气不错。"))
        assertEquals("", SurroundingContextExtractor.extract("今天天气不错，"))
        assertEquals("", SurroundingContextExtractor.extract("今天天气不错 "))
        assertEquals("", SurroundingContextExtractor.extract("abc"))
        assertEquals("", SurroundingContextExtractor.extract(null))
    }

    @Test
    fun capsLengthAndIgnoresZeroWidthChars() {
        assertEquals(
            "二三四五六七八九",
            SurroundingContextExtractor.extract("零一二三四五六七八九", maxChars = 8)
        )
        assertEquals(
            "小企鹅",
            SurroundingContextExtractor.extract("小\u200B企鹅\uFEFF")
        )
    }

    @Test
    fun extractContextPreservesPunctuationDigitsAndStopsAtNewline() {
        assertEquals(
            "今天买了3个，非常好吃",
            SurroundingContextExtractor.extractContext("上一段话\n今天买了3个，非常好吃")
        )
        assertEquals(
            "虽然有点累，",
            SurroundingContextExtractor.extractContext("  虽然有点累，\u200B")
        )
        assertEquals(
            "使用Rust重写了IME引擎",
            SurroundingContextExtractor.extractContext("第一行\r\n使用Rust重写了IME引擎")
        )
    }

    @Test
    fun committedTailTracksLocalPunctuationAndParagraphChanges() {
        val before = "文".repeat(40)
        val tail = SurroundingContextExtractor.committedTail(before, "3。")
        assertEquals("文".repeat(38) + "3。", tail)
        assertEquals(SurroundingContextExtractor.committedTail(before + "3。"), tail)
        assertEquals("下一行", SurroundingContextExtractor.committedTail(tail, "\n下一行"))
    }

    @Test
    fun extractContextBoundsToMaxChars() {
        val longLine = "一二三四五六七八九十一二三四五六七八九十一二三四五六七八九十甲乙丙丁"
        val res = SurroundingContextExtractor.extractContext(longLine, maxChars = 10)
        assertEquals(10, res.length)
        assertEquals("五六七八九十甲乙丙丁", res)
    }

    @Test
    fun extractContextHandlesUnicodeLineSeparatorsTabsAndSurrogatePairs() {
        // Unicode line/paragraph separators stop backward scanning
        assertEquals("下一段", SurroundingContextExtractor.extractContext("前文\u2028下一段"))
        assertEquals("新段落", SurroundingContextExtractor.extractContext("前文\u2029新段落"))
        // Tabs are normalized to spaces instead of silently gluing tokens together
        assertEquals("hello world", SurroundingContextExtractor.extractContext("hello\tworld"))
        // Slicing mid-surrogate pair must drop the orphan low surrogate rather than emit invalid UTF-16
        val withEmoji = "前\uD83D\uDE00测试" // 1 + 2 + 2 = 5 UTF-16 chars; maxChars=3 lands on low surrogate \uDE00
        val sliced = SurroundingContextExtractor.extractContext(withEmoji, maxChars = 3)
        assertEquals("测试", sliced)
        assertEquals(false, sliced.any { Character.isSurrogate(it) })
    }
}
