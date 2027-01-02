package online.rayf.nonaime.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

object NonaEngineBridge {

    @Volatile
    private var loaded = false

    fun ensureLoaded() {
        if (!loaded) {
            synchronized(this) {
                if (!loaded) {
                    System.loadLibrary("nona_engine")
                    loaded = true
                }
            }
        }
    }

    const val SNAPSHOT_MAGIC = 0x4E4F4E41
    const val FLAG_COMPOSING = 1 shl 0
    const val FLAG_HAS_LOCKS = 1 shl 1
    const val FLAG_IS_CHAIZI = 1 shl 2
    const val FLAG_HAS_COMMIT = 1 shl 3
    const val FLAG_NEURAL_ELIGIBLE = 1 shl 4

    const val EVENT_PUSH_CHAR = 1
    const val EVENT_BACKSPACE = 2
    const val EVENT_SELECT_CANDIDATE = 3
    const val EVENT_RESET = 4
    const val EVENT_COMMIT_RAW = 5
    const val EVENT_LOCK_T9_SYLLABLE = 6
    const val EVENT_UNLOCK_LAST_T9 = 7
    const val EVENT_PUSH_STROKE = 8
    const val EVENT_CLEAR_STROKE = 9
    const val EVENT_REFRESH = 10
    const val EVENT_FORGET_CANDIDATE = 11
    const val EVENT_APPLY_RESCORE = 12

    const val USER_OP_ADD_WORD = 1
    const val USER_OP_REMOVE_WORD = 2
    const val USER_OP_FORGET_HISTORY = 3
    const val USER_OP_CLEAR_RECENT = 4
    const val USER_OP_CLEAR_USER_DICT = 5
    const val USER_OP_CLEAR_HISTORY = 6

    @JvmStatic
    external fun nativeCreateFromPaths(
        baseDictPath: String,
        lmPath: String,
        openccPath: String,
        chaiziPath: String,
        strokePath: String,
        englishPath: String,
        userDir: String
    ): Long

    @JvmStatic
    external fun nativeCreateFromAssetFds(
        bdFd: Int, bdOff: Long, bdLen: Long,
        lmFd: Int, lmOff: Long, lmLen: Long,
        occFd: Int, occOff: Long, occLen: Long,
        czFd: Int, czOff: Long, czLen: Long,
        stFd: Int, stOff: Long, stLen: Long,
        enFd: Int, enOff: Long, enLen: Long,
        twFd: Int, twOff: Long, twLen: Long,
        hkFd: Int, hkOff: Long, hkLen: Long,
        nnFd: Int, nnOff: Long, nnLen: Long,
        userDir: String
    ): Long

    @JvmStatic
    external fun nativeDestroy(handle: Long, flushBeforeDestroy: Boolean = true)

    @JvmStatic
    external fun nativeProcessEvent(
        handle: Long,
        eventCode: Int,
        arg0: Long,
        arg1: Long,
        maxCands: Int,
        outBuf: ByteBuffer
    ): Int

    @JvmStatic
    external fun nativeRescoreAsync(handle: Long, expectedRev: Long): Int

    @JvmStatic
    external fun nativeUpdateConfig(
        handle: Long,
        inputMode: Int,
        shuangpinScheme: Int,
        openccMode: Int,
        fuzzyBits: Int,
        enablePrediction: Boolean,
        enableT9Mixed: Boolean,
        enableEnComp: Boolean,
        enableLearning: Boolean,
        enableNeuralRescore: Boolean
    )

    @JvmStatic
    external fun nativeSetSurroundingContext(handle: Long, textBefore: String)

    @JvmStatic
    external fun nativeResolvePendingLearning(handle: Long, confirm: Boolean)

    @JvmStatic
    external fun nativeConvertOpenCc(handle: Long, text: String): String?

    @JvmStatic
    external fun nativeWarmupPages(handle: Long): Long

    @JvmStatic
    external fun nativeFlushUserStore(handle: Long)

    @JvmStatic
    external fun nativeCompileDict(handle: Long, inputPath: String, outputPath: String): Int

    @JvmStatic
    external fun nativeInspectNdict(path: String): Int

    @JvmStatic
    external fun nativeMountExtraDicts(
        handle: Long,
        ids: Array<String>,
        paths: Array<String>
    ): Int

    @JvmStatic
    external fun nativeUserDictOp(
        handle: Long,
        op: Int,
        argA: String,
        argB: String,
        tsMs: Long
    ): Int

    @JvmStatic
    external fun nativeGetUserDictSnapshotTsv(handle: Long, nowMs: Long): String?

    @JvmStatic
    external fun nativeSetCustomPhrasesTsv(handle: Long, tsv: String): Boolean

    @JvmStatic
    external fun nativeGetCustomPhrasesTsv(handle: Long): String?

    @JvmStatic
    external fun nativeExportVoiceHotwords(handle: Long, maxCount: Int): Array<String>?

    fun decodeSnapshot(buf: ByteBuffer, writtenBytes: Int, scratchBytes: ByteArray): EngineSnapshot {
        if (writtenBytes < 32 || writtenBytes > buf.capacity()) return EngineSnapshot.EMPTY
        buf.clear()
        buf.limit(writtenBytes)
        buf.order(ByteOrder.LITTLE_ENDIAN)
        val magic = buf.int
        if (magic != SNAPSHOT_MAGIC) return EngineSnapshot.EMPTY
        val flags = buf.int
        val revision = buf.long
        val candCount = buf.short.toInt() and 0xFFFF
        val preeditCount = buf.short.toInt() and 0xFFFF
        val t9Count = buf.short.toInt() and 0xFFFF
        val strokeLen = buf.short.toInt() and 0xFFFF
        val commitLen = buf.int
        val totalBytes = buf.int
        if (totalBytes < 32 || totalBytes > writtenBytes || commitLen < 0) return EngineSnapshot.EMPTY
        buf.limit(totalBytes)

        fun readUtf8(len: Int): String {
            if (len <= 0) return ""
            if (len > buf.remaining()) throw java.nio.BufferUnderflowException()
            return if (len <= scratchBytes.size) {
                buf.get(scratchBytes, 0, len)
                String(scratchBytes, 0, len, StandardCharsets.UTF_8)
            } else {
                val arr = ByteArray(len)
                buf.get(arr)
                String(arr, StandardCharsets.UTF_8)
            }
        }

        return runCatching {
            val commitText = readUtf8(commitLen)
            val strokeFilter = readUtf8(strokeLen)

            val preeditSpans = if (preeditCount == 0) emptyList() else ArrayList<PreeditSpan>(preeditCount).apply {
                repeat(preeditCount) {
                    val locked = buf.get().toInt() != 0
                    val len = buf.short.toInt() and 0xFFFF
                    add(PreeditSpan(readUtf8(len), locked))
                }
            }

            val t9Options = if (t9Count == 0) emptyList() else ArrayList<T9SyllableOption>(t9Count).apply {
                repeat(t9Count) {
                    val begin = buf.short.toInt() and 0xFFFF
                    val end = buf.short.toInt() and 0xFFFF
                    val sylId = buf.short.toInt() and 0xFFFF
                    val len = buf.get().toInt() and 0xFF
                    add(T9SyllableOption(begin, end, sylId, readUtf8(len)))
                }
            }

            val candidates = if (candCount == 0) emptyList() else ArrayList<EngineCandidate>(candCount).apply {
                repeat(candCount) {
                    val source = buf.get().toInt() and 0xFF
                    val dLen = buf.short.toInt() and 0xFFFF
                    val cLen = buf.short.toInt() and 0xFFFF
                    val display = readUtf8(dLen)
                    val comment = readUtf8(cLen)
                    add(EngineCandidate(display, comment, source))
                }
            }

            EngineSnapshot(
                neuralEligible = (flags and FLAG_NEURAL_ELIGIBLE) != 0,
                composing = (flags and FLAG_COMPOSING) != 0,
                hasLocks = (flags and FLAG_HAS_LOCKS) != 0,
                isChaizi = (flags and FLAG_IS_CHAIZI) != 0,
                revision = revision,
                commitText = commitText,
                strokeFilter = strokeFilter,
                preeditSpans = preeditSpans,
                t9Options = t9Options,
                candidates = candidates
            )
        }.getOrDefault(EngineSnapshot.EMPTY)
    }
}
