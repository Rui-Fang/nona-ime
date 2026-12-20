/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 T9 Contributors
 */
package org.fcitx.fcitx5.android.input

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
}
