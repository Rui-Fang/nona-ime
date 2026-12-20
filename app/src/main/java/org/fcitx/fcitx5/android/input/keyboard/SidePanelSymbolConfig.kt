/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 T9 Contributors
 */
package org.fcitx.fcitx5.android.input.keyboard

import org.fcitx.fcitx5.android.data.prefs.ManagedPreference
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Recognizes paired delimiters whose cursor should be placed between the opening
 * and closing symbol after commit (e.g. `“”`, `（）`, `【】`, `《》`, `()`).
 */
object PairedSymbols {

    private val PAIRS: Set<String> = setOf(
        "“”",
        "‘’",
        "（）",
        "《》",
        "【】",
        "〔〕",
        "「」",
        "『』",
        "〈〉",
        "［］",
        "｛｝",
        "\"\"",
        "''",
        "()",
        "[]",
        "{}",
        "<>"
    )

    fun isPaired(text: String): Boolean = text in PAIRS

    /**
     * Returns the UTF-16 cursor offset inside [text] for paired symbols, or `-1`
     * to keep the cursor at the end of the committed text.
     */
    fun cursorOffset(text: String): Int = if (isPaired(text)) text.length / 2 else -1
}

object SidePanelSymbolConfig {

    val DEFAULT_T9_SYMBOLS: List<String> = listOf(
        ",", ".", "?", "!", "\\", ":", ";", "~"
    )

    val DEFAULT_NUMBER_SYMBOLS: List<String> = listOf(
        "+", "-", "*", "/", ":", "%", "=", "(", ")", "@", "#", ","
    )

    val T9_PRESET_SYMBOLS: List<String> = listOf(
        ",", ".", "?", "!", "\\", ":", ";", "~",
        "@", "…", "—", "·", "/", "#", "%", "&",
        "“”", "（）", "【】", "《》", "「」", "()", "[]", "\"\""
    )

    val NUMBER_PRESET_SYMBOLS: List<String> = listOf(
        "+", "-", "*", "/", ":", "%", "=", "(", ")", "@", "#", ",",
        "×", "÷", "±", "$", "¥", "_", "~", "()", "[]"
    )

    /**
     * Percent-encoded comma-separated list codec so any literal symbol
     * (including `,`, `\`, `"`, newlines, and paired brackets) round-trips
     * losslessly through SharedPreferences.
     */
    object ListCodec : ManagedPreference.StringLikeCodec<List<String>> {
        override fun encode(x: List<String>): String =
            x.asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .joinToString(",") { URLEncoder.encode(it, "UTF-8") }

        override fun decode(raw: String): List<String>? {
            if (raw.isEmpty()) return emptyList()
            val out = LinkedHashSet<String>()
            raw.split(',').forEach { token ->
                if (token.isEmpty()) return@forEach
                val decoded = runCatching { URLDecoder.decode(token, "UTF-8") }.getOrNull()
                    ?.trim()
                    .orEmpty()
                if (decoded.isNotEmpty()) {
                    out.add(decoded)
                }
            }
            return out.toList()
        }
    }
}
