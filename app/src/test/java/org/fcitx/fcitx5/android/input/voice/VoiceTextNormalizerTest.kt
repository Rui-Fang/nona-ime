/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceTextNormalizerTest {

    @Test
    fun normalizesCjkAndBilingualSpacing() {
        assertEquals(
            "今天天气很好，我们去开个 meeting。",
            VoiceTextNormalizer.normalize("▁今天▁天气▁很▁好▁，▁我们▁去▁开▁个▁meeting▁。")
        )
        assertEquals(
            "明天下午 3 点开会，请准备 demo！",
            VoiceTextNormalizer.normalize("<|zh|><|NEUTRAL|><|Speech|><|withitn|> 明天 下午 3 点 开会 ， 请 准备 demo ！")
        )
        assertEquals(
            "Hello, world!",
            VoiceTextNormalizer.normalize("  Hello ,   world !  ")
        )
        assertEquals("", VoiceTextNormalizer.normalize("<|zh|><|NEUTRAL|>   "))
    }
}
