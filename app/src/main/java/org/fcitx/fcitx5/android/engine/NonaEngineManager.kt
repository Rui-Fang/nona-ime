package org.fcitx.fcitx5.android.engine

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.os.ParcelFileDescriptor
import androidx.core.os.UserManagerCompat
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.fcitx.fcitx5.android.utils.extract
import timber.log.Timber
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * Process-wide singleton managing the pure-Rust zero-copy mmap Nona engine,
 * DirectByteBuffer event dispatch, user dictionary WAL, and external `.ndict` slices.
 */
object NonaEngineManager {

    private const val SNAPSHOT_BUF_BYTES = 65536
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    private val lock = Any()
    private var handle: Long = 0L
    private var appFilesDir: File? = null
    private val snapshotBuf: ByteBuffer =
        ByteBuffer.allocateDirect(SNAPSHOT_BUF_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    private val utf8Scratch = ByteArray(4096)

    @Volatile
    var currentInputMode: NonaInputMode = NonaInputMode.T9
        private set

    @Volatile
    var currentOpenCcMode: OpenCcModeOption = OpenCcModeOption.Off
        private set

    @Volatile
    var currentShuangpinScheme: ShuangpinSchemeOption = ShuangpinSchemeOption.Xiaohe
        private set

    @Volatile
    var currentFuzzyBits: Int = 0
        private set

    @Volatile
    var currentEnablePrediction: Boolean = true
        private set

    @Volatile
    var currentEnableT9Mixed: Boolean = true
        private set

    @Volatile
    var currentEnableEnglishComp: Boolean = true
        private set

    @Volatile
    var currentEnableLearning: Boolean = true
        private set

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
            try {
                afd?.close()
            } catch (_: Exception) {
            }
        }
    }

    fun ensureInitialized(context: Context): Boolean {
        synchronized(lock) {
            if (handle != 0L) return true
            NonaEngineBridge.ensureLoaded()
            val t0 = System.nanoTime()
            val unlocked = UserManagerCompat.isUserUnlocked(context)
            val userDirPath = if (unlocked) {
                val filesDir = context.filesDir
                appFilesDir = filesDir
                File(filesDir, "nona_user").apply { mkdirs() }.absolutePath
            } else {
                // Direct Boot lock screen: run strictly in-memory without touching CE storage
                ""
            }

            val bd = openDetachedAssetFd(context, "nona/base.ndict")
            val lm = openDetachedAssetFd(context, "nona/base.nlm")
            val occ = openDetachedAssetFd(context, "nona/opencc.ntab")
            val cz = openDetachedAssetFd(context, "nona/chaizi.ntab")
            val st = openDetachedAssetFd(context, "nona/stroke.ntab")
            val en = openDetachedAssetFd(context, "nona/en_words.ntab")

            handle = NonaEngineBridge.nativeCreateFromAssetFds(
                bd.fd, bd.offset, bd.length,
                lm.fd, lm.offset, lm.length,
                occ.fd, occ.offset, occ.length,
                cz.fd, cz.offset, cz.length,
                st.fd, st.offset, st.length,
                en.fd, en.offset, en.length,
                userDirPath
            )
            if (handle == 0L) {
                Timber.e("Failed to initialize Nona Rust engine from APK asset FDs")
                return false
            }
            applyCurrentConfigLocked()
            remountExternalDictsLocked()
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            Timber.i("Nona v2 Rust engine initialized via zero-copy APK mmap in %.2f ms", elapsedMs)
            return true
        }
    }

    val isReady: Boolean
        get() = synchronized(lock) { handle != 0L }

    fun updateConfig(
        inputMode: NonaInputMode = currentInputMode,
        shuangpinScheme: ShuangpinSchemeOption = currentShuangpinScheme,
        openCcMode: OpenCcModeOption = currentOpenCcMode,
        fuzzyBits: Int = currentFuzzyBits,
        enablePrediction: Boolean = currentEnablePrediction,
        enableT9Mixed: Boolean = currentEnableT9Mixed,
        enableEnglishComp: Boolean = currentEnableEnglishComp,
        enableLearning: Boolean = currentEnableLearning
    ) {
        synchronized(lock) {
            currentInputMode = inputMode
            currentShuangpinScheme = shuangpinScheme
            currentOpenCcMode = openCcMode
            currentFuzzyBits = fuzzyBits
            currentEnablePrediction = enablePrediction
            currentEnableT9Mixed = enableT9Mixed
            currentEnableEnglishComp = enableEnglishComp
            currentEnableLearning = enableLearning
            applyCurrentConfigLocked()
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
            currentEnableLearning
        )
    }

    private fun dispatchEvent(eventCode: Int, arg0: Long = 0L, arg1: Long = 0L, maxCands: Int = 48): EngineSnapshot {
        synchronized(lock) {
            if (handle == 0L) return EngineSnapshot.EMPTY
            val written = NonaEngineBridge.nativeProcessEvent(
                handle,
                eventCode,
                arg0,
                arg1,
                maxCands,
                snapshotBuf
            )
            return NonaEngineBridge.decodeSnapshot(snapshotBuf, written, utf8Scratch)
        }
    }

    fun pushChar(ch: Char, maxCands: Int = 48): EngineSnapshot =
        dispatchEvent(NonaEngineBridge.EVENT_PUSH_CHAR, ch.code.toLong(), 0L, maxCands)

    fun backspace(maxCands: Int = 48): EngineSnapshot =
        dispatchEvent(NonaEngineBridge.EVENT_BACKSPACE, 0L, 0L, maxCands)

    fun selectCandidate(index: Int, maxCands: Int = 48): EngineSnapshot =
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

    fun lockT9Syllable(expectedRevision: Long, opt: T9SyllableOption, maxCands: Int = 48): EngineSnapshot {
        val arg0 = ((opt.begin.toLong() and 0xFFFFL) shl 16) or (opt.end.toLong() and 0xFFFFL)
        val arg1 = ((expectedRevision and 0xFFFFFFFFFFFFL) shl 16) or (opt.sylId.toLong() and 0xFFFFL)
        return dispatchEvent(NonaEngineBridge.EVENT_LOCK_T9_SYLLABLE, arg0, arg1, maxCands)
    }

    fun unlockLastT9Syllable(maxCands: Int = 48): EngineSnapshot =
        dispatchEvent(NonaEngineBridge.EVENT_UNLOCK_LAST_T9, 0L, 0L, maxCands)

    fun pushStrokeFilter(digitChar: Char, maxCands: Int = 120): EngineSnapshot =
        dispatchEvent(NonaEngineBridge.EVENT_PUSH_STROKE, digitChar.code.toLong(), 0L, maxCands)

    fun clearStrokeFilter(maxCands: Int = 120): EngineSnapshot =
        dispatchEvent(NonaEngineBridge.EVENT_CLEAR_STROKE, 0L, 0L, maxCands)

    fun refreshSnapshot(maxCands: Int = 120): EngineSnapshot =
        dispatchEvent(NonaEngineBridge.EVENT_REFRESH, 0L, 0L, maxCands)

    fun forgetCandidate(index: Int, maxCands: Int = 48): EngineSnapshot =
        dispatchEvent(NonaEngineBridge.EVENT_FORGET_CANDIDATE, index.toLong(), 0L, maxCands)

    fun setSurroundingContext(textBefore: String) {
        synchronized(lock) {
            if (handle == 0L) return
            NonaEngineBridge.nativeSetSurroundingContext(handle, textBefore)
        }
    }

    fun flushUserStore() {
        synchronized(lock) {
            if (handle == 0L) return
            NonaEngineBridge.nativeFlushUserStore(handle)
        }
    }

    fun shutdown() {
        synchronized(lock) {
            if (handle != 0L) {
                NonaEngineBridge.nativeDestroy(handle)
                handle = 0L
            }
        }
    }

    // ---- Personal Dictionary & Custom Phrases ----

    fun getUserDictSnapshot(): UserDictSnapshot {
        val tsv = synchronized(lock) {
            if (handle == 0L) return UserDictSnapshot()
            NonaEngineBridge.nativeGetUserDictSnapshotTsv(handle, System.currentTimeMillis())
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

    fun addUserWord(pinyin: String, word: String): Boolean = synchronized(lock) {
        if (handle == 0L) return false
        NonaEngineBridge.nativeUserDictOp(
            handle,
            NonaEngineBridge.USER_OP_ADD_WORD,
            pinyin,
            word,
            System.currentTimeMillis()
        ) > 0
    }

    fun removeUserWord(pinyin: String, word: String): Boolean = synchronized(lock) {
        if (handle == 0L) return false
        NonaEngineBridge.nativeUserDictOp(
            handle,
            NonaEngineBridge.USER_OP_REMOVE_WORD,
            pinyin,
            word,
            0L
        ) > 0
    }

    fun forgetHistoryWord(word: String): Boolean = synchronized(lock) {
        if (handle == 0L) return false
        NonaEngineBridge.nativeUserDictOp(
            handle,
            NonaEngineBridge.USER_OP_FORGET_HISTORY,
            "",
            word,
            0L
        ) > 0
    }

    fun clearRecentLearning(windowMs: Long): Int = synchronized(lock) {
        if (handle == 0L) return 0
        val cutoff = System.currentTimeMillis() - windowMs
        NonaEngineBridge.nativeUserDictOp(
            handle,
            NonaEngineBridge.USER_OP_CLEAR_RECENT,
            "",
            "",
            cutoff
        ).coerceAtLeast(0)
    }

    fun clearUserDict(): Boolean = synchronized(lock) {
        if (handle == 0L) return false
        NonaEngineBridge.nativeUserDictOp(handle, NonaEngineBridge.USER_OP_CLEAR_USER_DICT, "", "", 0L) > 0
    }

    fun clearUserHistory(): Boolean = synchronized(lock) {
        if (handle == 0L) return false
        NonaEngineBridge.nativeUserDictOp(handle, NonaEngineBridge.USER_OP_CLEAR_HISTORY, "", "", 0L) > 0
    }

    fun getCustomPhrases(): List<CustomPhraseItem> {
        val raw = synchronized(lock) {
            if (handle == 0L) return emptyList()
            NonaEngineBridge.nativeGetCustomPhrasesTsv(handle)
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
                    value = cols[3].replace("\\n", "\n")
                )
            }
            .toList()
    }

    fun setCustomPhrases(items: List<CustomPhraseItem>): Boolean {
        val sb = StringBuilder()
        for (item in items) {
            val cleanVal = item.value.replace("\n", "\\n").replace('\t', ' ')
            sb.append(item.key).append('\t')
                .append(item.order).append('\t')
                .append(if (item.enabled) '1' else '0').append('\t')
                .append(cleanVal).append('\n')
        }
        return synchronized(lock) {
            if (handle == 0L) return false
            NonaEngineBridge.nativeSetCustomPhrasesTsv(handle, sb.toString())
        }
    }

    fun exportVoiceHotwords(maxCount: Int = 256): List<String> = synchronized(lock) {
        if (handle == 0L) return emptyList()
        NonaEngineBridge.nativeExportVoiceHotwords(handle, maxCount)?.toList().orEmpty()
    }

    // ---- External `.ndict` Dictionary Manager ----

    private fun dictsDir(context: Context? = null): File {
        val base = appFilesDir ?: context?.filesDir
            ?: throw IllegalStateException("NonaEngineManager filesDir not initialized")
        return File(base, "nona_dicts").apply { mkdirs() }
    }

    private fun manifestFile(context: Context? = null): File = File(dictsDir(context), "dicts.json")

    fun listExternalDicts(context: Context? = null): List<ExternalDictMeta> {
        val mf = manifestFile(context)
        if (!mf.exists()) return emptyList()
        return runCatching {
            json.decodeFromString<List<ExternalDictMeta>>(mf.readText())
        }.getOrElse { emptyList() }
    }

    private fun saveExternalDictsManifest(list: List<ExternalDictMeta>, context: Context? = null) {
        val mf = manifestFile(context)
        val tmp = File(mf.parentFile, "dicts.json.tmp")
        tmp.writeText(json.encodeToString(list))
        tmp.renameTo(mf)
    }

    fun setExternalDictEnabled(context: Context, id: String, enabled: Boolean) {
        synchronized(lock) {
            val updated = listExternalDicts(context).map {
                if (it.id == id) it.copy(enabled = enabled) else it
            }
            saveExternalDictsManifest(updated, context)
            remountExternalDictsLocked()
        }
    }

    fun deleteExternalDict(context: Context, id: String) {
        synchronized(lock) {
            val current = listExternalDicts(context)
            val victim = current.find { it.id == id }
            if (victim != null) {
                File(dictsDir(context), victim.fileName).delete()
            }
            saveExternalDictsManifest(current.filterNot { it.id == id }, context)
            remountExternalDictsLocked()
        }
    }

    /**
     * Import and compile a user dictionary (`.ndict`, `.dict.yaml`, `.zip` containing `.dict.yaml`,
     * `.scel`, `.dict`, or `.txt`/TSV) directly on-device via Rust into an mmap-ready `.ndict` slice.
     */
    fun importExternalDict(
        context: Context,
        displayName: String,
        inputStream: InputStream
    ): Result<ExternalDictMeta> = runCatching {
        ensureInitialized(context)
        val dir = dictsDir(context)
        val id = UUID.randomUUID().toString().take(8)
        val lower = displayName.lowercase()
        val outFileName = "${id}.ndict"
        val outFile = File(dir, outFileName)
        val entryCount: Int

        if (lower.endsWith(".ndict")) {
            outFile.outputStream().use { inputStream.copyTo(it) }
            val inspected = NonaEngineBridge.nativeInspectNdict(outFile.absolutePath)
            if (inspected < 0) {
                outFile.delete()
                throw IllegalArgumentException("Invalid or corrupted .ndict dictionary: $displayName")
            }
            entryCount = inspected
        } else {
            val tmpDir = File(context.cacheDir, "nona_import_$id").apply { mkdirs() }
            try {
                val compileInput: File = if (lower.endsWith(".zip")) {
                    ZipInputStream(inputStream).use { zis ->
                        zis.extract(tmpDir, maxTotalBytes = 256L * 1024L * 1024L)
                    }
                    // Pick top-level .dict.yaml (scanning YAML header line-by-line up to "..." to avoid OOM)
                    val yamls = tmpDir.walkTopDown().filter { it.isFile && it.name.endsWith(".dict.yaml") }.toList()
                    yamls.firstOrNull { yamlHeaderHasImportTables(it) }
                        ?: yamls.minByOrNull { it.relativeTo(tmpDir).path.length }
                        ?: throw IllegalArgumentException("No .dict.yaml found in zip archive")
                } else {
                    val safeName = displayName.substringAfterLast('/').substringAfterLast('\\')
                        .ifBlank { "dict.txt" }
                    File(tmpDir, safeName).also { f ->
                        f.outputStream().use { inputStream.copyTo(it) }
                    }
                }
                entryCount = NonaEngineBridge.nativeCompileDict(compileInput.absolutePath, outFile.absolutePath)
                if (entryCount <= 0 || !outFile.exists()) {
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
        synchronized(lock) {
            val updated = listExternalDicts(context) + meta
            saveExternalDictsManifest(updated, context)
            remountExternalDictsLocked()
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

    private fun remountExternalDictsLocked() {
        if (handle == 0L || appFilesDir == null) return
        val dir = dictsDir()
        val enabled = listExternalDicts().filter { it.enabled && File(dir, it.fileName).exists() }
        val ids = enabled.map { it.id }.toTypedArray()
        val paths = enabled.map { File(dir, it.fileName).absolutePath }.toTypedArray()
        val mounted = NonaEngineBridge.nativeMountExtraDicts(handle, ids, paths)
        Timber.i("Mounted %d external .ndict slices", mounted)
    }
}
