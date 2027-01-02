package online.rayf.nonaime.data

import android.content.Context
import android.os.Looper
import android.os.Process
import androidx.core.os.UserManagerCompat
import online.rayf.nonaime.data.prefs.NonaPrefs
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

internal fun elapsedMs(startNs: Long) = (System.nanoTime() - startNs) / 1_000_000.0

internal object LocalDiagLogger : DiagLog(
    perfEnabled = { NonaPrefs.getInstance().internal.diagPerfLog.getValue() },
    replayEnabled = { NonaPrefs.getInstance().internal.diagInputReplay.getValue() },
    onUi = { Looper.myLooper() == Looper.getMainLooper() }
) {
    fun init(appCtx: Context) {
        if (!UserManagerCompat.isUserUnlocked(appCtx)) return
        start {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            File(appCtx.filesDir, "nona_diag")
        }
    }
}

internal data class DiagStats(val fileCount: Int, val perfBytes: Long, val replayBytes: Long) {
    val totalBytes get() = perfBytes + replayBytes
}

// Only the writer and background settings actions acquire filesLock.
internal open class DiagLog(
    private val perfEnabled: () -> Boolean,
    private val replayEnabled: () -> Boolean,
    private val onUi: () -> Boolean
) {
    private companion object {
        const val PERF = "perf_log.jsonl"
        const val REPLAY = "input_replay.jsonl"
        const val LIMIT = 4 * 1024 * 1024
        val reasons = setOf("init", "start_input", "finish_input", "shutdown", "destroy", "trim_memory", "backup")
    }

    private class WriteItem(
        val name: String, val event: String, val duration: Double,
        val fields: Array<out Pair<String, Any?>>, val ui: Boolean = false,
        val barrier: CountDownLatch? = null, val timestamp: Long = System.currentTimeMillis()
    )

    private val queue = ArrayBlockingQueue<WriteItem>(2048)
    private val filesLock = Any()
    private lateinit var dir: File
    @Volatile private var writer: Thread? = null

    fun start(directory: () -> File) {
        writer = thread(name = "nona-diag-io", isDaemon = true) {
            dir = directory()
            while (true) {
                val item = try {
                    queue.take()
                } catch (_: InterruptedException) {
                    return@thread
                }
                if (item.barrier != null) {
                    item.barrier.countDown()
                    continue
                }
                try {
                    val line = encode(item).toByteArray()
                    if (line.size <= LIMIT) synchronized(filesLock) {
                        dir.mkdirs()
                        val file = File(dir, item.name)
                        if (file.length() + line.size > LIMIT) {
                            val old = File(dir, item.name + ".1")
                            if (old.exists() && !old.delete()) throw IOException("Diagnostic rotation failed")
                            if (!file.renameTo(old)) throw IOException("Diagnostic rotation failed")
                        }
                        file.appendBytes(line)
                    }
                } catch (_: IOException) {
                    // Diagnostics are best effort, including when storage is full.
                }
            }
        }
    }

    fun close() {
        writer?.interrupt()
        writer?.join()
        writer = null
    }

    private fun enqueue(item: WriteItem) {
        if (!queue.offer(item)) {
            // Never evict an export/clear fence.
            val oldest = queue.peek()
            if (oldest != null && oldest.barrier == null && queue.remove(oldest)) queue.offer(item)
        }
    }

    fun logPerf(event: String, durMs: Double = -1.0, vararg fields: Pair<String, Any?>) {
        if (writer == null || !perfEnabled()) return
        val ui = onUi()
        if (ui && durMs >= 16.0) Timber.w("SLOW_IME %s %.1fms", event, durMs)
        enqueue(WriteItem(PERF, event, durMs, fields, ui))
    }

    fun canReplay(sensitive: Boolean) = !sensitive && writer != null && replayEnabled()

    fun logReplay(sensitive: Boolean, event: String, vararg fields: Pair<String, Any?>) {
        if (!canReplay(sensitive)) return
        enqueue(WriteItem(REPLAY, event, -1.0, fields))
    }

    private fun StringBuilder.quoted(s: String) {
        append('"')
        for (ch in s) when (ch) {
            '\\', '"' -> append('\\').append(ch)
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (ch < ' ') append("\\u").append(ch.code.toString(16).padStart(4, '0')) else append(ch)
        }
        append('"')
    }

    private fun encode(item: WriteItem) = buildString {
        append("{\"ts_ms\":").append(item.timestamp).append(",\"ev\":")
        quoted(item.event)
        if (item.name == PERF) append(",\"ui\":").append(item.ui)
        if (item.duration >= 0) append(",\"dur_ms\":").append(item.duration)
        for ((key, value) in item.fields) {
            // Only numeric values and structural labels cross into the performance trace.
            if (item.name == PERF && value !is Number && value !is Boolean &&
                value !is Enum<*> && !(key == "reason" && value is String && value in reasons)
            ) continue
            append(',')
            quoted(key)
            append(':')
            when (value) {
                null, is Number, is Boolean -> append(value)
                is Enum<*> -> quoted(value.name)
                is List<*> -> {
                    append('[')
                    value.forEachIndexed { i, v ->
                        if (i > 0) append(',')
                        quoted(v.toString())
                    }
                    append(']')
                }
                else -> quoted(value.toString())
            }
        }
        append("}\n")
    }

    // Blocking APIs below are for background settings jobs only.
    fun flushSync(timeoutMs: Long = 500L): Boolean {
        if (writer == null) return false
        val done = CountDownLatch(1)
        val fence = WriteItem("", "", -1.0, emptyArray(), barrier = done)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        return queue.offer(fence, timeoutMs, TimeUnit.MILLISECONDS) &&
            done.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
    }

    private fun files() = listOf("$PERF.1", PERF, "$REPLAY.1", REPLAY)
        .map { File(dir, it) }.filter { it.isFile }

    fun stats(): DiagStats {
        if (!flushSync()) return DiagStats(0, 0, 0)
        return synchronized(filesLock) {
            val files = files()
            val (perf, replay) = files.partition { it.name.startsWith(PERF) }
            DiagStats(files.size, perf.sumOf { it.length() }, replay.sumOf { it.length() })
        }
    }

    fun exportZip(outStream: OutputStream, metaJson: String): Int {
        if (!flushSync(5000)) throw IOException("Diagnostic writer unavailable")
        return synchronized(filesLock) {
            ZipOutputStream(outStream.buffered()).use { zip ->
                zip.putNextEntry(ZipEntry("device_meta.json"))
                zip.write(metaJson.toByteArray())
                zip.closeEntry()
                val files = files()
                for (file in files) {
                    zip.putNextEntry(ZipEntry(file.name))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
                files.size
            }
        }
    }

    fun clearAll(): Boolean {
        if (!flushSync(5000)) return false
        return synchronized(filesLock) {
            !dir.exists() || dir.listFiles()?.map { it.delete() }?.all { it } == true
        }
    }
}
