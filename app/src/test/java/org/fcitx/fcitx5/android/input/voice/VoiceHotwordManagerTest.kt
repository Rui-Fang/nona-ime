/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 T9 Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VoiceHotwordManagerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun encodesSentencePiecePrefixedChineseTokensAndSkipsOov() {
        val tokens = tmp.newFile("tokens.txt").apply {
            writeText(
                """
                <blk> 0
                ▁小 1
                ▁企 2
                ▁鹅 3
                ▁九 4
                ▁键 5
                ▁app 6
                """.trimIndent()
            )
        }
        val lines = VoiceHotwordManager.encodeTokenLines(
            tokens,
            listOf("小企鹅", "小企鹅", "不存在词", "九键", "小")
        )
        assertEquals(listOf("▁小 ▁企 ▁鹅", "▁九 ▁键"), lines)
    }

    @Test
    fun encodesPlainCjkTokensAndPreparesStableHotwordsFile() {
        val tokens = tmp.newFile("plain_tokens.txt").apply {
            writeText("小 1\n企 2\n鹅 3\n")
        }
        val cacheDir = tmp.newFolder("cache")
        val first = VoiceHotwordManager.prepareHotwordsFile(cacheDir, tokens.absolutePath, listOf("小企鹅"))
        assertNotNull(first)
        assertEquals(1, first!!.count)
        assertEquals("小 企 鹅\n", first.file.readText())

        val second = VoiceHotwordManager.prepareHotwordsFile(cacheDir, tokens.absolutePath, listOf("小企鹅"))
        assertEquals(first.fingerprint, second?.fingerprint)

        val empty = VoiceHotwordManager.prepareHotwordsFile(cacheDir, tokens.absolutePath, emptyList())
        assertNull(empty)
    }
}
