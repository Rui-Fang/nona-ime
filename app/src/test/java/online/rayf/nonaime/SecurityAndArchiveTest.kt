/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Nona IME Contributors
 */
package online.rayf.nonaime

import online.rayf.nonaime.data.theme.ThemeFilesManager
import online.rayf.nonaime.engine.NonaEngineManager
import online.rayf.nonaime.input.voice.VoiceHotwordManager
import online.rayf.nonaime.input.voice.VoiceModelImporter
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SecurityAndArchiveTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun themeFilesManagerRejectsPathTraversalNamesAndPaths() {
        val baseDir = tmp.newFolder("theme")
        val siblingDir = tmp.newFolder("theme_evil")

        assertTrue(ThemeFilesManager.isSafeFileName("my-custom-theme_01.json"))
        assertFalse(ThemeFilesManager.isSafeFileName(""))
        assertFalse(ThemeFilesManager.isSafeFileName("."))
        assertFalse(ThemeFilesManager.isSafeFileName(".."))
        assertFalse(ThemeFilesManager.isSafeFileName("../shared_prefs/prefs.xml"))
        assertFalse(ThemeFilesManager.isSafeFileName("a/b.json"))
        assertFalse(ThemeFilesManager.isSafeFileName("a\\b.json"))
        assertFalse(ThemeFilesManager.isSafeFileName("bad\u0000name"))
        assertFalse(ThemeFilesManager.isSafeFileName("bad\nname"))

        val resolved = ThemeFilesManager.resolveInside(baseDir, "valid.json")
        assertTrue(ThemeFilesManager.isPathInsideDir(baseDir, resolved.absolutePath))

        // Sibling prefix directory (/theme_evil) must NOT pass prefix check for /theme
        val siblingFile = File(siblingDir, "evil.png")
        assertFalse(ThemeFilesManager.isPathInsideDir(baseDir, siblingFile.absolutePath))

        assertThrows(SecurityException::class.java) {
            ThemeFilesManager.resolveInside(baseDir, "../evil.json")
        }
    }

    @Test
    fun voiceModelImporterExtractsZipAndTarBz2AndTarGz() {
        // 1) .zip archive
        val zipBytes = ByteArrayOutputStream().use { bos ->
            ZipOutputStream(bos).use { zos ->
                zos.putNextEntry(ZipEntry("refine/tokens.txt"))
                zos.write("a 0\n".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("refine/model.int8.onnx"))
                zos.write("onnx-data".toByteArray())
                zos.closeEntry()
            }
            bos.toByteArray()
        }
        val zipOut = tmp.newFolder("out_zip")
        VoiceModelImporter.extractArchiveTo(ByteArrayInputStream(zipBytes), zipOut)
        assertNotNull(VoiceModelImporter.detectModelDirs(zipOut).refineDir)

        // 2) .tar.bz2 archive (official sherpa-onnx release format)
        val tbz2Bytes = ByteArrayOutputStream().use { bos ->
            BZip2CompressorOutputStream(bos).use { bzos ->
                TarArchiveOutputStream(bzos).use { tos ->
                    val dirEntry = TarArchiveEntry("sherpa-onnx-sense-voice/")
                    tos.putArchiveEntry(dirEntry)
                    tos.closeArchiveEntry()

                    fun putFile(path: String, content: String) {
                        val bytes = content.toByteArray()
                        val e = TarArchiveEntry(path).apply { size = bytes.size.toLong() }
                        tos.putArchiveEntry(e)
                        tos.write(bytes)
                        tos.closeArchiveEntry()
                    }
                    putFile("sherpa-onnx-sense-voice/tokens.txt", "a 0\n")
                    putFile("sherpa-onnx-sense-voice/model.int8.onnx", "sensevoice-onnx")

                    // Symlink entries must be safely ignored rather than created
                    val sym = TarArchiveEntry("sherpa-onnx-sense-voice/evil_link", TarConstants.LF_SYMLINK)
                    sym.linkName = "/etc/passwd"
                    tos.putArchiveEntry(sym)
                    tos.closeArchiveEntry()
                }
            }
            bos.toByteArray()
        }
        val tbz2Out = tmp.newFolder("out_tbz2")
        VoiceModelImporter.extractArchiveTo(ByteArrayInputStream(tbz2Bytes), tbz2Out)
        val detected = VoiceModelImporter.detectModelDirs(tbz2Out)
        assertNotNull(detected.refineDir)
        assertFalse(File(tbz2Out, "sherpa-onnx-sense-voice/evil_link").exists())

        // 3) .tar.gz archive
        val tgzBytes = ByteArrayOutputStream().use { bos ->
            GZIPOutputStream(bos).use { gzos ->
                TarArchiveOutputStream(gzos).use { tos ->
                    val bytes = "a 0\n".toByteArray()
                    tos.putArchiveEntry(TarArchiveEntry("streaming/tokens.txt").apply { size = bytes.size.toLong() })
                    tos.write(bytes)
                    tos.closeArchiveEntry()
                    for (name in listOf("encoder.int8.onnx", "decoder.onnx", "joiner.int8.onnx")) {
                        val payload = name.toByteArray()
                        tos.putArchiveEntry(TarArchiveEntry("streaming/$name").apply { size = payload.size.toLong() })
                        tos.write(payload)
                        tos.closeArchiveEntry()
                    }
                }
            }
            bos.toByteArray()
        }
        val tgzOut = tmp.newFolder("out_tgz")
        VoiceModelImporter.extractArchiveTo(ByteArrayInputStream(tgzBytes), tgzOut)
        assertNotNull(VoiceModelImporter.detectModelDirs(tgzOut).streamingDir)
    }

    @Test
    fun voiceModelImporterRejectsTarSlipAndOversizedArchives() {
        val tarSlipBytes = ByteArrayOutputStream().use { bos ->
            TarArchiveOutputStream(bos).use { tos ->
                val payload = "pwn".toByteArray()
                val entry = TarArchiveEntry("../../escape.txt").apply { size = payload.size.toLong() }
                tos.putArchiveEntry(entry)
                tos.write(payload)
                tos.closeArchiveEntry()
            }
            bos.toByteArray()
        }
        val outDir = tmp.newFolder("out_slip")
        assertThrows(SecurityException::class.java) {
            VoiceModelImporter.extractArchiveTo(ByteArrayInputStream(tarSlipBytes), outDir)
        }

        val bigTarBytes = ByteArrayOutputStream().use { bos ->
            TarArchiveOutputStream(bos).use { tos ->
                val payload = ByteArray(2048) { 0x41 }
                val entry = TarArchiveEntry("model.onnx").apply { size = payload.size.toLong() }
                tos.putArchiveEntry(entry)
                tos.write(payload)
                tos.closeArchiveEntry()
            }
            bos.toByteArray()
        }
        val capDir = tmp.newFolder("out_cap")
        assertThrows(SecurityException::class.java) {
            VoiceModelImporter.extractArchiveTo(ByteArrayInputStream(bigTarBytes), capDir, maxTotalBytes = 1024L)
        }
    }

    @Test
    fun voiceHotwordManagerUsesGreedyLongestPrefixBpeForLatin() {
        val tokenSet = setOf(
            "▁打", "▁开",
            "▁CHAT", "▁GIT", "HUB", "G", "P", "T", "GP"
        )
        assertEquals(
            "▁CHAT GP T",
            VoiceHotwordManager.encodePhraseToTokens("ChatGPT", tokenSet)
        )
        assertEquals(
            "▁打 ▁开 ▁GIT HUB",
            VoiceHotwordManager.encodePhraseToTokens("打开GitHub", tokenSet)
        )
    }

    @Test
    fun tsvEscapeRoundTripPreservesLiteralBackslashesAndNewlines() {
        val original = "C:\\new\\tab\tline1\nline2\r\n\\\\end"
        val escaped = NonaEngineManager.escapeTsvField(original)
        assertFalse(escaped.contains('\n'))
        assertFalse(escaped.contains('\r'))
        assertFalse(escaped.contains('\t'))
        assertEquals(original, NonaEngineManager.unescapeTsvField(escaped))
    }
}
