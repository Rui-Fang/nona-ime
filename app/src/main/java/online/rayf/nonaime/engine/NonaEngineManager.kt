package online.rayf.nonaime.engine

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import online.rayf.nonaime.data.LocalDiagLogger
import online.rayf.nonaime.data.elapsedMs
import androidx.core.os.UserManagerCompat
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import online.rayf.nonaime.utils.extract
import timber.log.Timber
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantReadWriteLock
import java.util.zip.ZipInputStream
import kotlin.concurrent.read
import kotlin.concurrent.write

object NonaEngineManager {

    private const val SNAPSHOT_BUF_BYTES = 131072
    const val DEFAULT_STRIP_CANDS = 64
    const val UNLIMITED_CANDS = 65535
    private const val MAX_SINGLE_DICT_BYTES = 128L * 1024L * 1024L
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    private val handleRwLock = ReentrantReadWriteLock()
    private val lock = Any()
    private var pendingContext = ""
    private var handle: Long = 0L
    private var initializedUnlocked: Boolean = false
    @Volatile private var appFilesDir: File? = null
    private val snapshotBuf: ByteBuffer =
        ByteBuffer.allocateDirect(SNAPSHOT_BUF_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    private val utf8Scratch = ByteArray(4096)
    private val rescoreExecutor = Executors.newSingleThreadExecutor { r ->
        Thread({
            runCatching {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            }
            r.run()
        }, "nona-nn-rescore").apply { isDaemon = true }
    }

    @Volatile private var latestRescoreRev: Long = -1L

    @Volatile var currentInputMode: NonaInputMode = NonaInputMode.T9; private set
    @Volatile var currentOpenCcMode: OpenCcModeOption = OpenCcModeOption.Off; private set
    @Volatile var currentShuangpinScheme: ShuangpinSchemeOption = ShuangpinSchemeOption.Xiaohe; private set
    @Volatile var currentFuzzyBits: Int = 0; private set
    @Volatile var currentEnablePrediction: Boolean = true; private set
    @Volatile var currentEnableT9Mixed: Boolean = true; private set
    @Volatile var currentEnableEnglishComp: Boolean = true; private set
    @Volatile var currentEnableLearning: Boolean = true; private set
    @Volatile var currentEnableNeuralRescore: Boolean = true; private set

    private data class OpenedAsset(val fd: Int, val offset: Long, val length: Long)

    private fun openDetachedAssetFd(context: Context, assetPath: String): OpenedAsset {
        var afd: AssetFileDescriptor? = null
        return try {
            afd = context.assets.openFd(assetPath)
            val dup = ParcelFileDescriptor.dup(afd.fileDescriptor)
            OpenedAsset(dup.detachFd(), afd.startOffset, afd.length)
        } catch (e: Exception) {
            Timber.w(e, "Optional asset missing or compressed: %s", assetPath)
            OpenedAsset(-1, 0L, 0L)
        } finally {
            runCatching { afd?.close() }
        }
    }

    private val ioExecutor = Executors.newSingleThreadExecutor { task ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            task.run()
        }, "nona-engine-io").apply { isDaemon = true }
    }
    private val warmupGate = Any()
    @Volatile private var lastWarmupUptimeMs = 0L
    @Volatile private var warmupNeeded = true
    @Volatile private var warmupInFlight = false

    fun markWarmupNeeded() { warmupNeeded = true }

    fun lastWarmupAgeMs(): Long {
        val last = lastWarmupUptimeMs
        return if (last == 0L) -1L else SystemClock.elapsedRealtime() - last
    }

    fun isWarmupInFlight() = warmupInFlight

    fun warmupAsync(reason: String, force: Boolean = false) {
        if (!isReady) return
        synchronized(warmupGate) {
            if (warmupInFlight || (!force && !warmupNeeded && lastWarmupAgeMs() < 45_000L)) return
            warmupNeeded = false
            warmupInFlight = true
        }
        ioExecutor.execute {
            try {
                val start = System.nanoTime()
                val bytes = handleRwLock.read {
                    if (handle == 0L) return@execute
                    NonaEngineBridge.nativeWarmupPages(handle)
                }
                lastWarmupUptimeMs = SystemClock.elapsedRealtime()
                LocalDiagLogger.logPerf("warmup_mmap", elapsedMs(start), "reason" to reason,
                    "advised_mb" to bytes / 1048576.0)
            } finally {
                warmupInFlight = false
            }
        }
    }

    // Activity startup may race the application's background initialization.
    // UI callers get current readiness without waiting for the lifecycle monitor.
    fun ensureInitialized(context: Context): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) return initialize(context)
        if (isReady) return true
        val app = context.applicationContext
        ioExecutor.execute { initialize(app) }
        return false
    }

    // Serialize lifecycle changes separately. Only publishing a fully constructed handle
    // needs the write lock shared with the keyboard.
    @Synchronized
    private fun initialize(context: Context): Boolean {
        val start = System.nanoTime()
        val unlocked = UserManagerCompat.isUserUnlocked(context)
        if (isReady && (initializedUnlocked || !unlocked)) return true
        if (isReady) shutdown(flush = false)
        NonaEngineBridge.ensureLoaded()
        val userDirPath = if (unlocked) {
            val filesDir = context.filesDir
            appFilesDir = filesDir
            File(filesDir, "nona_user").apply { mkdirs() }.absolutePath
        } else {
            ""
        }

        val bd = openDetachedAssetFd(context, "nona/base.ndict")
        val lm = openDetachedAssetFd(context, "nona/base.nlm")
        val occ = openDetachedAssetFd(context, "nona/opencc.ntab")
        val cz = openDetachedAssetFd(context, "nona/chaizi.ntab")
        val st = openDetachedAssetFd(context, "nona/stroke.ntab")
        val en = openDetachedAssetFd(context, "nona/en_words.ntab")
        val tw = openDetachedAssetFd(context, "nona/tw_extra.ndict")
        val hk = openDetachedAssetFd(context, "nona/hk_extra.ndict")
        val nn = openDetachedAssetFd(context, "nona/base.nnlm")

        val created = NonaEngineBridge.nativeCreateFromAssetFds(
            bd.fd, bd.offset, bd.length,
            lm.fd, lm.offset, lm.length,
            occ.fd, occ.offset, occ.length,
            cz.fd, cz.offset, cz.length,
            st.fd, st.offset, st.length,
            en.fd, en.offset, en.length,
            tw.fd, tw.offset, tw.length,
            hk.fd, hk.offset, hk.length,
            nn.fd, nn.offset, nn.length,
            userDirPath
        )
        if (created == 0L) {
            Timber.e("Failed to initialize Nona Rust engine from APK asset FDs")
            return false
        }
        val mounted = if (unlocked) {
            val dir = dictsDir(context)
            val enabled = listExternalDictsLocked(context).filter { it.enabled && File(dir, it.fileName).exists() }
            if (enabled.isEmpty()) 0 else NonaEngineBridge.nativeMountExtraDicts(
                created, enabled.map { it.id }.toTypedArray(),
                enabled.map { File(dir, it.fileName).absolutePath }.toTypedArray()
            )
        } else 0
        handleRwLock.write {
            handle = created
            initializedUnlocked = unlocked
            applyCurrentConfigLocked()
            if (pendingContext.isNotEmpty()) {
                NonaEngineBridge.nativeSetSurroundingContext(handle, pendingContext)
                pendingContext = ""
            }
        }
        warmupAsync("init", force = true)
        LocalDiagLogger.logPerf("engine_init", elapsedMs(start), "unlocked" to unlocked,
            "nnlm" to (nn.fd >= 0), "extra_dicts" to mounted)
        return true
    }

    val isReady: Boolean
        get() = handleRwLock.read { handle != 0L }

    fun updateConfig(
        inputMode: NonaInputMode = currentInputMode,
        shuangpinScheme: ShuangpinSchemeOption = currentShuangpinScheme,
        openCcMode: OpenCcModeOption = currentOpenCcMode,
        fuzzyBits: Int = currentFuzzyBits,
        enablePrediction: Boolean = currentEnablePrediction,
        enableT9Mixed: Boolean = currentEnableT9Mixed,
        enableEnglishComp: Boolean = currentEnableEnglishComp,
        enableLearning: Boolean = currentEnableLearning,
        enableNeuralRescore: Boolean = currentEnableNeuralRescore
    ) {
        handleRwLock.read {
            synchronized(lock) {
                currentInputMode = inputMode
                currentShuangpinScheme = shuangpinScheme
                currentOpenCcMode = openCcMode
                currentFuzzyBits = fuzzyBits
                currentEnablePrediction = enablePrediction
                currentEnableT9Mixed = enableT9Mixed
                currentEnableEnglishComp = enableEnglishComp
                currentEnableLearning = enableLearning
                currentEnableNeuralRescore = enableNeuralRescore
                applyCurrentConfigLocked()
            }
        }
    }

    private fun applyCurrentConfigLocked() {
        if (handle == 0L) return
        NonaEngineBridge.nativeUpdateConfig(
            handle,
            currentInputMode.code,
            currentShuangpinScheme.code,
            currentOpenCcMode.code,
            currentFuzzyBits,
            currentEnablePrediction,
            currentEnableT9Mixed,
            currentEnableEnglishComp,
            currentEnableLearning,
            currentEnableNeuralRescore
        )
    }

    private fun dispatchEvent(eventCode: Int, arg0: Long = 0L, arg1: Long = 0L, maxCands: Int = 48): EngineSnapshot {
        return handleRwLock.read {
            synchronized(lock) {
                if (handle == 0L) return@read EngineSnapshot.EMPTY
                val written = NonaEngineBridge.nativeProcessEvent(
                    handle, eventCode, arg0, arg1, maxCands, snapshotBuf
                )
                NonaEngineBridge.decodeSnapshot(snapshotBuf, written, utf8Scratch)
            }
        }
    }

    // Inference stages scores only. The UI decides when it is safe to change slot indices.
    fun submitNeuralRescore(expectedRevision: Long, inputLen: Int, onReady: () -> Unit) {
        latestRescoreRev = expectedRevision
        val mode = currentInputMode
        rescoreExecutor.execute {
            val start = System.nanoTime()
            val ready = expectedRevision == latestRescoreRev && handleRwLock.read {
                handle != 0L && currentEnableNeuralRescore &&
                    NonaEngineBridge.nativeRescoreAsync(handle, expectedRevision) != 0
            }
            val ms = elapsedMs(start)
            val stale = expectedRevision != latestRescoreRev
            LocalDiagLogger.logPerf("neural_rescore", ms, "input_len" to inputLen, "mode" to mode,
                "jni_ms" to ms, "ready" to ready, "stale" to stale)
            if (ready && !stale) onReady()
        }
    }

    fun applyNeuralRescore(expectedRevision: Long, maxCands: Int): EngineSnapshot? {
        if (!currentEnableNeuralRescore || expectedRevision != latestRescoreRev) return null
        return dispatchEvent(NonaEngineBridge.EVENT_APPLY_RESCORE, expectedRevision, maxCands = maxCands)
            .takeIf { it.composing && it.revision == expectedRevision }
    }

    fun pushChar(ch: Char, altsPacked: Long = 0L, maxCands: Int = DEFAULT_STRIP_CANDS): EngineSnapshot =
        dispatchEvent(NonaEngineBridge.EVENT_PUSH_CHAR, ch.code.toLong(), altsPacked, maxCands)

    fun backspace(maxCands: Int = DEFAULT_STRIP_CANDS): EngineSnapshot =
        dispatchEvent(NonaEngineBridge.EVENT_BACKSPACE, 0L, 0L, maxCands)

    fun selectCandidate(index: Int, maxCands: Int = DEFAULT_STRIP_CANDS): EngineSnapshot =
        dispatchEvent(
            NonaEngineBridge.EVENT_SELECT_CANDIDATE,
            index.toLong(),
            System.currentTimeMillis(),
            maxCands
        )

    fun reset(): EngineSnapshot =
        dispatchEvent(NonaEngineBridge.EVENT_RESET, 0L, 0L, 16)

    fun commitRawInput(): EngineSnapshot =
        dispatchEvent(NonaEngineBridge.EVENT_COMMIT_RAW, 0L, 0L, 16)

    fun lockT9Syllable(expectedRevision: Long, opt: T9SyllableOption, maxCands: Int = DEFAULT_STRIP_CANDS): EngineSnapshot {
        val arg0 = ((opt.begin.toLong() and 0xFFFFL) shl 16) or (opt.end.toLong() and 0xFFFFL)
        val arg1 = ((expectedRevision and 0xFFFFFFFFFFFFL) shl 16) or (opt.sylId.toLong() and 0xFFFFL)
        return dispatchEvent(NonaEngineBridge.EVENT_LOCK_T9_SYLLABLE, arg0, arg1, maxCands)
    }

    fun unlockLastT9Syllable(maxCands: Int = DEFAULT_STRIP_CANDS): EngineSnapshot =
        dispatchEvent(NonaEngineBridge.EVENT_UNLOCK_LAST_T9, 0L, 0L, maxCands)

    fun pushStrokeFilter(digitChar: Char, maxCands: Int = UNLIMITED_CANDS): EngineSnapshot =
        dispatchEvent(NonaEngineBridge.EVENT_PUSH_STROKE, digitChar.code.toLong(), 0L, maxCands)

    fun clearStrokeFilter(maxCands: Int = UNLIMITED_CANDS): EngineSnapshot =
        dispatchEvent(NonaEngineBridge.EVENT_CLEAR_STROKE, 0L, 0L, maxCands)

    fun refreshSnapshot(maxCands: Int = UNLIMITED_CANDS): EngineSnapshot =
        dispatchEvent(NonaEngineBridge.EVENT_REFRESH, 0L, 0L, maxCands)

    fun forgetCandidate(index: Int, maxCands: Int = DEFAULT_STRIP_CANDS): EngineSnapshot =
        dispatchEvent(NonaEngineBridge.EVENT_FORGET_CANDIDATE, index.toLong(), 0L, maxCands)

    fun setSurroundingContext(textBefore: String) {
        handleRwLock.read {
            synchronized(lock) {
                if (handle == 0L) pendingContext = textBefore
                else NonaEngineBridge.nativeSetSurroundingContext(handle, textBefore)
            }
        }
    }

    fun resolvePendingLearning(confirm: Boolean) {
        handleRwLock.read {
            synchronized(lock) {
                if (handle == 0L) return
                NonaEngineBridge.nativeResolvePendingLearning(handle, confirm)
            }
        }
    }

    /**
     * Converts text (such as offline ASR partial/final output) using the engine's active
     * OpenCC Simplified/Traditional mode and regional variant (`S2T`, `S2TW`, `S2TWP`, `S2HK`, `T2S`, `Off`).
     */
    fun convertOpenCc(text: String): String {
        if (text.isEmpty() || currentOpenCcMode == OpenCcModeOption.Off) return text
        return handleRwLock.read {
            synchronized(lock) {
                if (handle == 0L) text else NonaEngineBridge.nativeConvertOpenCc(handle, text) ?: text
            }
        }
    }

    fun flushUserStoreAsync(reason: String) {
        ioExecutor.execute { flushUserStore(reason, async = true) }
    }

    // Existing backup UI asks for an early flush before opening the document picker.
    fun flushUserStore() {
        if (Looper.myLooper() == Looper.getMainLooper()) flushUserStoreAsync("backup")
        else flushUserStore("backup")
    }

    fun flushUserStore(reason: String, async: Boolean = false) {
        val start = System.nanoTime()
        handleRwLock.read {
            if (handle == 0L) return
            NonaEngineBridge.nativeFlushUserStore(handle)
        }
        LocalDiagLogger.logPerf("flush_user_store", elapsedMs(start), "reason" to reason, "async" to async)
    }

    @Synchronized
    fun shutdown(flush: Boolean = true) {
        handleRwLock.write {
            synchronized(lock) {
                if (handle != 0L) {
                    NonaEngineBridge.nativeDestroy(handle, flush)
                    handle = 0L
                    initializedUnlocked = false
                }
            }
        }
    }

    /** Reload from disk after restoring a backup without flushing stale in-memory UserStore over restored files. */
    fun reloadFromDisk(context: Context): Boolean {
        shutdown(flush = false)
        return ensureInitialized(context)
    }

    /** Run an export block while holding engine lock after flushing WAL to snapshot. */
    fun <T> withFlushedUserStore(block: () -> T): T = handleRwLock.read {
        synchronized(lock) {
            flushUserStore("backup")
            block()
        }
    }

    fun getUserDictSnapshot(): UserDictSnapshot {
        val tsv = handleRwLock.read {
            synchronized(lock) {
                if (handle == 0L) return UserDictSnapshot()
                NonaEngineBridge.nativeGetUserDictSnapshotTsv(handle, System.currentTimeMillis())
            }
        } ?: return UserDictSnapshot()

        var stats = UserDictStats()
        val entries = ArrayList<UserDictEntry>()
        for (line in tsv.lineSequence()) {
            if (line.isEmpty()) continue
            val cols = line.split('\t')
            if (cols[0] == "STATS" && cols.size >= 6) {
                stats = UserDictStats(
                    totalUserWords = cols[1].toIntOrNull() ?: 0,
                    totalBoostedWords = cols[2].toIntOrNull() ?: 0,
                    count1h = cols[3].toIntOrNull() ?: 0,
                    count24h = cols[4].toIntOrNull() ?: 0,
                    count7d = cols[5].toIntOrNull() ?: 0
                )
            } else if (cols[0] == "E" && cols.size >= 7) {
                entries.add(
                    UserDictEntry(
                        word = cols[1],
                        pinyin = cols[2],
                        frequency = cols[3].toIntOrNull() ?: 0,
                        isUserWord = cols[4] == "1",
                        scoreBoostQ1000 = cols[5].toIntOrNull() ?: 0,
                        lastUsedMs = cols[6].toLongOrNull() ?: 0L
                    )
                )
            }
        }
        return UserDictSnapshot(stats, entries)
    }

    fun addUserWord(pinyin: String, word: String): Boolean = handleRwLock.read {
        synchronized(lock) {
            if (handle == 0L) return false
            NonaEngineBridge.nativeUserDictOp(
                handle, NonaEngineBridge.USER_OP_ADD_WORD, pinyin, word, System.currentTimeMillis()
            ) > 0
        }
    }

    fun removeUserWord(pinyin: String, word: String): Boolean = handleRwLock.read {
        synchronized(lock) {
            if (handle == 0L) return false
            NonaEngineBridge.nativeUserDictOp(
                handle, NonaEngineBridge.USER_OP_REMOVE_WORD, pinyin, word, 0L
            ) > 0
        }
    }

    fun forgetHistoryWord(word: String): Boolean = handleRwLock.read {
        synchronized(lock) {
            if (handle == 0L) return false
            NonaEngineBridge.nativeUserDictOp(
                handle, NonaEngineBridge.USER_OP_FORGET_HISTORY, "", word, 0L
            ) > 0
        }
    }

    fun clearRecentLearning(windowMs: Long): Int = handleRwLock.read {
        synchronized(lock) {
            if (handle == 0L) return 0
            val cutoff = System.currentTimeMillis() - windowMs
            NonaEngineBridge.nativeUserDictOp(
                handle, NonaEngineBridge.USER_OP_CLEAR_RECENT, "", "", cutoff
            ).coerceAtLeast(0)
        }
    }

    fun clearUserDict(): Boolean = handleRwLock.read {
        synchronized(lock) {
            if (handle == 0L) return false
            NonaEngineBridge.nativeUserDictOp(handle, NonaEngineBridge.USER_OP_CLEAR_USER_DICT, "", "", 0L) > 0
        }
    }

    fun clearUserHistory(): Boolean = handleRwLock.read {
        synchronized(lock) {
            if (handle == 0L) return false
            NonaEngineBridge.nativeUserDictOp(handle, NonaEngineBridge.USER_OP_CLEAR_HISTORY, "", "", 0L) > 0
        }
    }

    internal fun escapeTsvField(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    internal fun unescapeTsvField(escaped: String): String {
        val sb = StringBuilder(escaped.length)
        var i = 0
        while (i < escaped.length) {
            val ch = escaped[i]
            if (ch == '\\' && i + 1 < escaped.length) {
                when (val next = escaped[i + 1]) {
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    '\\' -> { sb.append('\\'); i += 2 }
                    else -> { sb.append('\\').append(next); i += 2 }
                }
            } else {
                sb.append(ch)
                i += 1
            }
        }
        return sb.toString()
    }

    fun getCustomPhrases(): List<CustomPhraseItem> {
        val raw = handleRwLock.read {
            synchronized(lock) {
                if (handle == 0L) return emptyList()
                NonaEngineBridge.nativeGetCustomPhrasesTsv(handle)
            }
        } ?: return emptyList()
        return raw.lineSequence()
            .filter { it.isNotEmpty() }
            .mapNotNull { line ->
                val cols = line.split('\t')
                if (cols.size < 4) return@mapNotNull null
                CustomPhraseItem(
                    key = cols[0],
                    order = cols[1].toIntOrNull() ?: 1,
                    enabled = cols[2] != "0",
                    value = unescapeTsvField(cols[3])
                )
            }
            .toList()
    }

    fun setCustomPhrases(items: List<CustomPhraseItem>): Boolean {
        val sb = StringBuilder()
        for (item in items) {
            val cleanKey = item.key.filter { !it.isWhitespace() && it != '\t' && it != '\n' && it != '\r' }
            if (cleanKey.isEmpty() || item.value.isEmpty()) continue
            val cleanVal = escapeTsvField(item.value)
            sb.append(cleanKey).append('\t')
                .append(item.order).append('\t')
                .append(if (item.enabled) '1' else '0').append('\t')
                .append(cleanVal).append('\n')
        }
        return handleRwLock.read {
            synchronized(lock) {
                if (handle == 0L) return false
                NonaEngineBridge.nativeSetCustomPhrasesTsv(handle, sb.toString())
            }
        }
    }

    fun exportVoiceHotwords(maxCount: Int = 256): List<String> = handleRwLock.read {
        synchronized(lock) {
            if (handle == 0L) return emptyList()
            NonaEngineBridge.nativeExportVoiceHotwords(handle, maxCount)?.toList().orEmpty()
        }
    }

    private fun dictsDir(context: Context? = null): File {
        val base = appFilesDir ?: context?.filesDir
            ?: throw IllegalStateException("NonaEngineManager filesDir not initialized")
        return File(base, "nona_dicts").apply { mkdirs() }
    }

    private fun manifestFile(context: Context? = null): File = File(dictsDir(context), "dicts.json")

    fun listExternalDicts(context: Context? = null): List<ExternalDictMeta> = synchronized(lock) {
        listExternalDictsLocked(context)
    }

    private fun listExternalDictsLocked(context: Context? = null): List<ExternalDictMeta> {
        val mf = manifestFile(context)
        if (!mf.exists()) return emptyList()
        return runCatching {
            json.decodeFromString<List<ExternalDictMeta>>(mf.readText())
        }.getOrElse { emptyList() }
    }

    private fun saveExternalDictsManifestLocked(list: List<ExternalDictMeta>, context: Context? = null) {
        val mf = manifestFile(context)
        val tmp = File(mf.parentFile, "dicts.json.tmp")
        tmp.writeText(json.encodeToString(list))
        if (!tmp.renameTo(mf)) {
            tmp.copyTo(mf, overwrite = true)
            tmp.delete()
        }
    }

    fun setExternalDictEnabled(context: Context, id: String, enabled: Boolean) {
        val mountInfo = synchronized(lock) {
            val updated = listExternalDictsLocked(context).map {
                if (it.id == id) it.copy(enabled = enabled) else it
            }
            saveExternalDictsManifestLocked(updated, context)
            collectEnabledExternalDictsLocked(context)
        }
        mountInfo?.let { (h, ids, paths) ->
            handleRwLock.read {
                if (handle == h && h != 0L) {
                    val mounted = NonaEngineBridge.nativeMountExtraDicts(h, ids, paths)
                    Timber.i("Mounted %d external .ndict slices", mounted)
                }
            }
        }
    }

    fun deleteExternalDict(context: Context, id: String) {
        val mountInfo = synchronized(lock) {
            val current = listExternalDictsLocked(context)
            val victim = current.find { it.id == id }
            if (victim != null) File(dictsDir(context), victim.fileName).delete()
            saveExternalDictsManifestLocked(current.filterNot { it.id == id }, context)
            collectEnabledExternalDictsLocked(context)
        }
        mountInfo?.let { (h, ids, paths) ->
            handleRwLock.read {
                if (handle == h && h != 0L) {
                    val mounted = NonaEngineBridge.nativeMountExtraDicts(h, ids, paths)
                    Timber.i("Mounted %d external .ndict slices", mounted)
                }
            }
        }
    }

    private fun copyStreamBounded(src: InputStream, dest: File, maxBytes: Long) {
        var total = 0L
        val buf = ByteArray(16 * 1024)
        dest.outputStream().use { out ->
            while (true) {
                val n = src.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    throw IllegalArgumentException("Dictionary file exceeds ${maxBytes / (1024 * 1024)} MB limit")
                }
                out.write(buf, 0, n)
            }
        }
    }

    fun importExternalDict(
        context: Context,
        displayName: String,
        inputStream: InputStream
    ): Result<ExternalDictMeta> = runCatching {
        ensureInitialized(context)
        val dir = dictsDir(context)
        val id = UUID.randomUUID().toString().take(8)
        val lower = displayName.lowercase()
        val outFileName = "$id.ndict"
        val outFile = File(dir, outFileName)
        val entryCount: Int

        if (lower.endsWith(".ndict")) {
            try {
                copyStreamBounded(inputStream, outFile, MAX_SINGLE_DICT_BYTES)
                val inspected = NonaEngineBridge.nativeInspectNdict(outFile.absolutePath)
                if (inspected < 0) {
                    throw IllegalArgumentException("Invalid or corrupted .ndict dictionary: $displayName")
                }
                entryCount = inspected
            } catch (t: Throwable) {
                outFile.delete()
                throw t
            }
        } else {
            val tmpDir = File(context.cacheDir, "nona_import_$id").apply { mkdirs() }
            try {
                val compileInput: File = if (lower.endsWith(".zip")) {
                    ZipInputStream(inputStream).use { zis ->
                        zis.extract(tmpDir, maxTotalBytes = 256L * 1024L * 1024L)
                    }
                    val yamls = tmpDir.walkTopDown().filter { it.isFile && it.name.endsWith(".dict.yaml") }.toList()
                    yamls.firstOrNull { yamlHeaderHasImportTables(it) }
                        ?: yamls.minByOrNull { it.relativeTo(tmpDir).path.length }
                        ?: throw IllegalArgumentException("No .dict.yaml found in zip archive")
                } else {
                    val safeName = displayName.substringAfterLast('/').substringAfterLast('\\')
                        .ifBlank { "dict.txt" }
                    File(tmpDir, safeName).also { f -> copyStreamBounded(inputStream, f, MAX_SINGLE_DICT_BYTES) }
                }
                entryCount = handleRwLock.read {
                    val h = handle
                    NonaEngineBridge.nativeCompileDict(h, compileInput.absolutePath, outFile.absolutePath)
                }
                if (entryCount <= 0 || !outFile.exists()) {
                    outFile.delete()
                    throw IllegalStateException("Failed to compile dictionary: $displayName")
                }
            } finally {
                tmpDir.deleteRecursively()
            }
        }

        val cleanName = displayName
            .removeSuffix(".dict.yaml")
            .removeSuffix(".yaml")
            .removeSuffix(".ndict")
            .removeSuffix(".scel")
            .removeSuffix(".dict")
            .removeSuffix(".zip")
            .removeSuffix(".txt")
            .ifBlank { displayName }

        val meta = ExternalDictMeta(
            id = id,
            name = cleanName,
            fileName = outFileName,
            enabled = true,
            entryCount = entryCount,
            sizeBytes = outFile.length()
        )
        val mountInfo = synchronized(lock) {
            val updated = listExternalDictsLocked(context) + meta
            saveExternalDictsManifestLocked(updated, context)
            collectEnabledExternalDictsLocked(context)
        }
        mountInfo?.let { (h, ids, paths) ->
            handleRwLock.read {
                if (handle == h && h != 0L) {
                    val mounted = NonaEngineBridge.nativeMountExtraDicts(h, ids, paths)
                    Timber.i("Mounted %d external .ndict slices", mounted)
                }
            }
        }
        meta
    }

    private fun yamlHeaderHasImportTables(file: File): Boolean = runCatching {
        file.bufferedReader().use { br ->
            var lines = 0
            while (lines < 64) {
                val line = br.readLine() ?: break
                lines++
                val trimmed = line.trim()
                if (trimmed == "...") break
                if (trimmed.startsWith("import_tables:")) return@use true
            }
            false
        }
    }.getOrDefault(false)

    private fun collectEnabledExternalDictsLocked(context: Context? = null): Triple<Long, Array<String>, Array<String>>? {
        if (handle == 0L || (appFilesDir == null && context == null)) return null
        val dir = dictsDir(context)
        val enabled = listExternalDictsLocked(context).filter { it.enabled && File(dir, it.fileName).exists() }
        val ids = enabled.map { it.id }.toTypedArray()
        val paths = enabled.map { File(dir, it.fileName).absolutePath }.toTypedArray()
        return Triple(handle, ids, paths)
    }
}
