/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2025-2026 Nona IME Contributors
 */

package online.rayf.nonaime.input.popup

import android.annotation.SuppressLint
import android.icu.text.UnicodeSet
import android.os.Build
import android.text.TextPaint

object EmojiModifier {

    private val DefaultTextPaint by lazy {
        TextPaint()
    }

    private val RGIEmojiSet by lazy {
        @SuppressLint("NewApi")
        UnicodeSet("[:RGI_Emoji:]").freeze()
    }

    fun isValidEmoji(emoji: String): Boolean {
        // UProperty.RGI_EMOJI is available on API 34+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (!RGIEmojiSet.contains(emoji)) return false
        }
        return DefaultTextPaint.hasGlyph(emoji)
    }
}
