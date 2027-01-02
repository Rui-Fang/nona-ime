package online.rayf.nonaime.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream

class LocalDiagLoggerTest {
    @get:Rule val temp = TemporaryFolder()
    private var enabled = true
    private val log = DiagLog({ true }, { enabled }, { false })

    @Before fun start() = log.start { temp.root }
    @After fun stop() = log.close()

    @Test fun escapesAndRoundTripsJson() {
        val text = "汉字😀\\\"\n\r\t\u0000\u001f"
        log.logReplay(false, "candidate_select", "selected_text" to text, "top8" to listOf(text))
        assertTrue(log.flushSync())
        val line = File(temp.root, "input_replay.jsonl").readLines().single()
        val parsed = Json.parseToJsonElement(line).jsonObject
        assertEquals(text, parsed.getValue("selected_text").jsonPrimitive.content)
        assertEquals(parsed.getValue("selected_text"), parsed.getValue("top8").jsonArray.single())
    }

    @Test fun rejectsSensitiveAndDisabledReplayBeforeWriting() {
        log.logReplay(true, "key_push", "key" to "secret")
        enabled = false
        log.logReplay(false, "commit", "committed_text" to "secret")
        log.logPerf("key_push", 2.0, "key" to "secret", "raw_input" to "secret", "key_idx" to 1)
        assertTrue(log.flushSync())
        assertFalse(File(temp.root, "input_replay.jsonl").exists())
        assertFalse(File(temp.root, "perf_log.jsonl").readText().contains("secret"))
    }

    @Test fun rotatesBothFilesAtFourMiB() {
        for (name in listOf("perf_log.jsonl", "input_replay.jsonl")) {
            File(temp.root, name).writeBytes(ByteArray(4 * 1024 * 1024))
            File(temp.root, "$name.1").writeText("older")
        }
        log.logPerf("app_create", 1.0)
        log.logReplay(false, "commit")
        assertTrue(log.flushSync())
        for (name in listOf("perf_log.jsonl", "input_replay.jsonl")) {
            assertEquals(4194304L, File(temp.root, "$name.1").length())
            assertTrue(File(temp.root, name).length() in 1L..1024L)
        }
        assertEquals(4, log.stats().fileCount)
    }

    @Test fun exportDrainsQueueAndClearRemovesAllLogs() {
        val out = ByteArrayOutputStream()
        val meta = """{"versionName":"0.6.3"}"""
        log.logPerf("start_input", 5.0)
        log.logReplay(false, "commit", "committed_text" to "你好")
        assertEquals(2, log.exportZip(out, meta))
        val entries = mutableMapOf<String, String>()
        ZipInputStream(out.toByteArray().inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes().decodeToString()
            }
        }
        assertEquals(meta, entries["device_meta.json"])
        assertTrue(entries.getValue("perf_log.jsonl").contains("start_input"))
        assertTrue(entries.getValue("input_replay.jsonl").contains("你好"))
        assertTrue(log.clearAll())
        assertEquals(0L, log.stats().totalBytes)
    }
}
