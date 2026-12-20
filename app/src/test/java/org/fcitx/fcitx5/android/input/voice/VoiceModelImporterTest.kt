/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 T9 Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VoiceModelImporterTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun populateStreaming(dir: File) {
        dir.mkdirs()
        File(dir, "tokens.txt").writeText("a 0\n")
        File(dir, "encoder.int8.onnx").writeText("enc")
        File(dir, "decoder.onnx").writeText("dec")
        File(dir, "joiner.int8.onnx").writeText("joi")
    }

    private fun populateRefine(dir: File) {
        dir.mkdirs()
        File(dir, "tokens.txt").writeText("a 0\n")
        File(dir, "model.int8.onnx").writeText("mod")
    }

    @Test
    fun detectsCombinedWrappedAndSingleModelLayouts() {
        val wrapped = tmp.newFolder("wrapped_root")
        File(wrapped, "__MACOSX").mkdirs()
        val inner = File(wrapped, "voice_bundle")
        populateStreaming(File(inner, "streaming"))
        populateRefine(File(inner, "refine"))
        val resWrapped = VoiceModelImporter.detectModelDirs(wrapped)
        assertNotNull(resWrapped.streamingDir)
        assertNotNull(resWrapped.refineDir)

        val singleStreaming = tmp.newFolder("single_streaming")
        populateStreaming(singleStreaming)
        val resStream = VoiceModelImporter.detectModelDirs(singleStreaming)
        assertNotNull(resStream.streamingDir)
        assertNull(resStream.refineDir)

        val singleRefine = tmp.newFolder("single_refine")
        populateRefine(singleRefine)
        val resRefine = VoiceModelImporter.detectModelDirs(singleRefine)
        assertNull(resRefine.streamingDir)
        assertNotNull(resRefine.refineDir)
    }

    @Test
    fun rejectsArchiveWithoutValidModels() {
        val empty = tmp.newFolder("invalid_root")
        File(empty, "readme.txt").writeText("not a model")
        val res = VoiceModelImporter.detectModelDirs(empty)
        assertFalse(res.hasAny)
        assertTrue(res.streamingDir == null && res.refineDir == null)
    }
}
