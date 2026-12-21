/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime

import androidx.test.platform.app.InstrumentationRegistry
import online.rayf.nonaime.engine.NonaEngineManager
import online.rayf.nonaime.engine.NonaInputMode
import online.rayf.nonaime.engine.OpenCcModeOption
import online.rayf.nonaime.engine.ShuangpinSchemeOption
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

class NonaAppTest {

    companion object {
        @BeforeClass
        @JvmStatic
        fun setup() {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            assertTrue(
                "NonaEngineManager must initialize cleanly from APK mmap assets",
                NonaEngineManager.ensureInitialized(context)
            )
        }
    }

    @Test
    fun testT9PinyinDecodeAndSelect() {
        NonaEngineManager.updateConfig(
            inputMode = NonaInputMode.T9,
            openCcMode = OpenCcModeOption.Off,
            enableLearning = false
        )
        NonaEngineManager.reset()
        var snap = NonaEngineManager.reset()
        for (ch in "64426") {
            snap = NonaEngineManager.pushChar(ch)
        }
        assertTrue(snap.composing)
        assertTrue(
            "Expected 你好 in T9 64426 candidates, got ${snap.candidates.map { it.display }}",
            snap.candidates.any { it.display == "你好" }
        )
        val idx = snap.candidates.indexOfFirst { it.display == "你好" }
        val after = NonaEngineManager.selectCandidate(idx)
        assertTrue(after.commitText.contains("你好"))
        NonaEngineManager.reset()
    }

    @Test
    fun testQwertyPinyinSentence() {
        NonaEngineManager.updateConfig(
            inputMode = NonaInputMode.Qwerty,
            openCcMode = OpenCcModeOption.Off,
            enableLearning = false
        )
        NonaEngineManager.reset()
        var snap = NonaEngineManager.reset()
        for (ch in "nihaoshijie") {
            snap = NonaEngineManager.pushChar(ch)
        }
        assertTrue(snap.composing)
        assertTrue(
            "Expected 你好世界 in QWERTY candidates, got ${snap.candidates.map { it.display }}",
            snap.candidates.any { it.display == "你好世界" }
        )
        NonaEngineManager.reset()
    }

    @Test
    fun testSogouShuangpinUmlautAndReset() {
        NonaEngineManager.updateConfig(
            inputMode = NonaInputMode.Shuangpin,
            shuangpinScheme = ShuangpinSchemeOption.Sogou,
            openCcMode = OpenCcModeOption.Off,
            enableLearning = false
        )
        NonaEngineManager.reset()
        NonaEngineManager.pushChar('n')
        val snap = NonaEngineManager.pushChar('y')
        assertTrue(snap.composing)
        assertTrue(
            "Expected 女 in Sogou Shuangpin 'ny' candidates, got ${snap.candidates.map { it.display }}",
            snap.candidates.any { it.display == "女" }
        )
        val cleared = NonaEngineManager.reset()
        assertFalse(cleared.composing)
    }
}
