/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 T9 Contributors
 */
package org.fcitx.fcitx5.android.input.keyboard

import org.junit.Assert.assertEquals
import org.junit.Test

class SidePanelSymbolConfigTest {

    @Test
    fun pairedSymbolsComputeCenterCursorOffset() {
        assertEquals(1, PairedSymbols.cursorOffset("“”"))
        assertEquals(1, PairedSymbols.cursorOffset("（）"))
        assertEquals(1, PairedSymbols.cursorOffset("【】"))
        assertEquals(1, PairedSymbols.cursorOffset("()"))
        assertEquals(1, PairedSymbols.cursorOffset("\"\""))
        assertEquals(-1, PairedSymbols.cursorOffset("，"))
        assertEquals(-1, PairedSymbols.cursorOffset("@"))
        assertEquals(-1, PairedSymbols.cursorOffset("..."))
    }

    @Test
    fun listCodecRoundTripsCommasBackslashesAndPairs() {
        val input = listOf(",", ".", "\\", "“”", "（）", "【】", "@", "…", ",", " ")
        val encoded = SidePanelSymbolConfig.ListCodec.encode(input)
        val decoded = SidePanelSymbolConfig.ListCodec.decode(encoded)
        assertEquals(listOf(",", ".", "\\", "“”", "（）", "【】", "@", "…"), decoded)
    }
}
