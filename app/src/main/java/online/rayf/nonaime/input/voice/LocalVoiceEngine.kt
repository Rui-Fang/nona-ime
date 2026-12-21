/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package online.rayf.nonaime.input.voice

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineFireRedAsrCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.rayf.nonaime.R
import online.rayf.nonaime.data.prefs.NonaPrefs
import timber.log.Timber
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min
import kotlin.math.sqrt

object LocalVoiceEngine {

    const val SAMPLE_RATE = 16000
    private const val CHUNK_SAMPLES = 1600 // 100 ms
    const val MAX_RECORD_SECONDS = 60
    private const val MAX_RECORD_SAMPLES = SAMPLE_RATE * MAX_RECORD_SECONDS
    private const val MIN_REFINE_SAMPLES = SAMPLE_RATE / 5 // 200 ms
    private const val REFINE_SEGMENT_SAMPLES = SAMPLE_RATE * 25 // 25 s safe window for SenseVoice
    private const val REFINE_SPLIT_MIN_SAMPLES = SAMPLE_RATE * 21 // search quiet pause in [21s..25s]
    private const val MIN_PREWARM_AVAIL_MEM_BYTES = 1_500L * 1024L * 1024L
    private const val MIN_COLD_REFINE_WITH_PASS1_BYTES = 512L * 1024L * 1024L
    private const val MIN_COLD_REFINE_ALONE_BYTES = 256L * 1024L * 1024L

    private val asrDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "sherpa-asr").apply {
            priority = Thread.NORM_PRIORITY
        }
    }.asCoroutineDispatcher()

    private val prewarmDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "sherpa-prewarm").apply {
            priority = Thread.MIN_PRIORITY
        }
    }.asCoroutineDispatcher()

    private val engineScope = CoroutineScope(SupervisorJob() + asrDispatcher)
    private val recordScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prewarmScope = CoroutineScope(SupervisorJob() + prewarmDispatcher)

    private val onlineLoadLock = Any()
    private val offlineLoadLock = Any()
    private val sessionLock = Any()
    private val sessionSeq = AtomicLong(0L)
    private val unloadGeneration = AtomicLong(0L)

    @Volatile
    private var loadedStreamingSpec: StreamingModelSpec? = null

    @Volatile
    private var loadedHotwordsFingerprint: String? = null

    @Volatile
    private var onlineRecognizer: OnlineRecognizer? = null

    @Volatile
    private var loadedRefineSpec: RefineModelSpec? = null

    @Volatile
    private var offlineRecognizer: OfflineRecognizer? = null

    @Volatile
    private var idleUnloadJob: Job? = null

    @Volatile
    private var lastPrewarmJob: Job? = null

    @Volatile
    private var activeSession: ActiveSession? = null

    private class ActiveSession(
        val id: Long,
        val appContext: Context,
        val inventory: VoiceModelInventory,
        val runMode: VoiceRunMode,
        val hotwordPhrases: List<String>,
        val onStage: (VoiceEngineStage) -> Unit,
        val onPartial: (String) -> Unit,
        val onLevel: (Float) -> Unit,
        val onError: (String) -> Unit,
        val onMaxDuration: () -> Unit
    ) {
        val recording = AtomicBoolean(true)
        val canceled = AtomicBoolean(false)
        val audioChannel = Channel<FloatArray>(capacity = 256)
        val recordedChunks = ArrayList<FloatArray>(128)
        var recordedSamples = 0
        @Volatile
        var refineBufferTruncated = false
        @Volatile
        var hasSpeechEnergy = false
        var pass1Committed = StringBuilder()
        var pass1Latest = ""
        var recordJob: Job? = null
        var decodeJob: Job? = null
        var prewarmJob: Job? = null
        var onlineStream: OnlineStream? = null
        val shouldRecordForRefine: Boolean
            get() = runMode == VoiceRunMode.RefineOnly || runMode == VoiceRunMode.TwoPass
    }

    fun hasRecordPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    @Volatile
    private var cachedInventory: VoiceModelInventory? = null

    fun cachedModels(): VoiceModelInventory? = cachedInventory

    fun invalidateModelCache() {
        cachedInventory = null
    }

    fun inspectModels(context: Context): VoiceModelInventory {
        return VoiceModelLocator.inspect(context.applicationContext).also {
            cachedInventory = it
        }
    }

    /**
     * Unified short status label used on Settings Home (covers engine, models, and mic permission).
     */
    fun formatHomeSummary(
        context: Context,
        inventory: VoiceModelInventory? = cachedInventory
    ): String {
        val kb = NonaPrefs.getInstance().keyboard
        if (kb.voiceInputEngine.getValue() == VoiceInputEngine.SystemVoiceIme) {
            return context.getString(R.string.settings_summary_voice_system)
        }
        val inv = inventory ?: return context.getString(R.string.voice_status_loading)
        if (!inv.hasAnyModel) {
            return context.getString(R.string.settings_summary_voice_local_nomodel)
        }
        if (!hasRecordPermission(context)) {
            return context.getString(R.string.settings_summary_voice_local_noperm)
        }
        return context.getString(R.string.settings_summary_voice_local_ready)
    }

    /**
     * Unified detailed status line used on Keyboard & Candidates settings (7 distinct states).
     */
    fun formatDetailedStatus(
        context: Context,
        inventory: VoiceModelInventory? = cachedInventory
    ): String {
        val kb = NonaPrefs.getInstance().keyboard
        if (kb.voiceInputEngine.getValue() == VoiceInputEngine.SystemVoiceIme) {
            return context.getString(R.string.voice_status_system_mode)
        }
        val inv = inventory ?: return context.getString(R.string.voice_status_loading)
        val refineEnabled = kb.voiceTwoPassRefine.getValue()
        val modelDesc = when {
            inv.streaming != null && inv.refine != null && refineEnabled ->
                context.getString(R.string.voice_status_models_twopass, inv.refine.displayName)
            inv.streaming != null && inv.refine != null && !refineEnabled ->
                context.getString(R.string.voice_status_models_twopass_disabled)
            inv.streaming != null ->
                context.getString(R.string.voice_status_models_streaming_only)
            inv.refine != null ->
                context.getString(R.string.voice_status_models_refine_only)
            else ->
                context.getString(R.string.voice_status_models_missing, inv.primaryRoot.absolutePath)
        }
        val permDesc = context.getString(
            if (hasRecordPermission(context)) R.string.voice_status_perm_ok else R.string.voice_status_perm_needed
        )
        return "$modelDesc · $permDesc"
    }

    fun resolveRunMode(inventory: VoiceModelInventory, enableRefinePass: Boolean): VoiceRunMode {
        return when {
            inventory.streaming != null && inventory.refine != null ->
                if (enableRefinePass) VoiceRunMode.TwoPass else VoiceRunMode.StreamingOnly
            inventory.streaming != null -> VoiceRunMode.StreamingOnly
            inventory.refine != null -> VoiceRunMode.RefineOnly
            else -> VoiceRunMode.Unavailable
        }
    }

    fun hasSpeechEnergy(sessionId: Long): Boolean {
        val s = activeSession ?: return false
        return s.id == sessionId && s.hasSpeechEnergy
    }

    private fun optimalThreads(): Int {
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        return min(4, cores)
    }

    private fun availableMemBytes(context: Context): Pair<Boolean, Long> {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false to Long.MAX_VALUE
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        return (am.isLowRamDevice || mi.lowMemory) to mi.availMem
    }

    private fun canPrewarmPass2(context: Context): Boolean {
        if (Runtime.getRuntime().availableProcessors() < 6) return false
        val (low, avail) = availableMemBytes(context)
        return !low && avail >= MIN_PREWARM_AVAIL_MEM_BYTES
    }

    private fun ensureOnlineRecognizer(
        spec: StreamingModelSpec,
        hotwords: EncodedVoiceHotwords? = null
    ): OnlineRecognizer =
        synchronized(onlineLoadLock) {
            val useHotwords = spec is StreamingModelSpec.Transducer &&
                hotwords != null && hotwords.file.isFile && hotwords.count > 0
            val targetFingerprint = if (useHotwords) hotwords.fingerprint else null
            val existing = onlineRecognizer
            if (existing != null &&
                loadedStreamingSpec == spec &&
                loadedHotwordsFingerprint == targetFingerprint
            ) {
                return existing
            }
            existing?.release()
            onlineRecognizer = null
            loadedStreamingSpec = null
            loadedHotwordsFingerprint = null

            val threads = optimalThreads()
            val modelConfig = when (spec) {
                is StreamingModelSpec.Transducer -> OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = spec.encoderPath,
                        decoder = spec.decoderPath,
                        joiner = spec.joinerPath
                    ),
                    tokens = spec.tokensPath,
                    numThreads = threads,
                    debug = false,
                    provider = "cpu"
                )
                is StreamingModelSpec.Paraformer -> OnlineModelConfig(
                    paraformer = OnlineParaformerModelConfig(
                        encoder = spec.encoderPath,
                        decoder = spec.decoderPath
                    ),
                    tokens = spec.tokensPath,
                    numThreads = threads,
                    debug = false,
                    provider = "cpu"
                )
            }

            val endpointConfig = EndpointConfig(
                rule1 = EndpointRule(false, 2.4f, 0f),
                rule2 = EndpointRule(true, 1.4f, 0f),
                rule3 = EndpointRule(false, 0f, 20f)
            )
            val featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80)

            var appliedFingerprint: String? = null
            val t0 = System.nanoTime()
            val recognizer = if (useHotwords) {
                val hotwordsConfig = OnlineRecognizerConfig(
                    featConfig = featConfig,
                    modelConfig = modelConfig,
                    endpointConfig = endpointConfig,
                    enableEndpoint = true,
                    decodingMethod = "modified_beam_search",
                    maxActivePaths = 4,
                    hotwordsFile = hotwords.file.absolutePath,
                    hotwordsScore = 1.5f
                )
                runCatching {
                    OnlineRecognizer(assetManager = null, config = hotwordsConfig).also {
                        appliedFingerprint = hotwords.fingerprint
                    }
                }.onFailure { err ->
                    Timber.w(err, "Failed to initialize streaming ASR with hotwords; falling back to greedy_search")
                }.getOrElse {
                    val fallbackConfig = OnlineRecognizerConfig(
                        featConfig = featConfig,
                        modelConfig = modelConfig,
                        endpointConfig = endpointConfig,
                        enableEndpoint = true,
                        decodingMethod = "greedy_search"
                    )
                    OnlineRecognizer(assetManager = null, config = fallbackConfig)
                }
            } else {
                val config = OnlineRecognizerConfig(
                    featConfig = featConfig,
                    modelConfig = modelConfig,
                    endpointConfig = endpointConfig,
                    enableEndpoint = true,
                    decodingMethod = "greedy_search"
                )
                OnlineRecognizer(assetManager = null, config = config)
            }
            val ms = (System.nanoTime() - t0) / 1_000_000L
            Timber.i(
                "Loaded streaming ASR (${spec.displayName}) in ${ms}ms with $threads threads " +
                    "(hotwords=${if (appliedFingerprint != null) hotwords?.count ?: 0 else 0})"
            )
            onlineRecognizer = recognizer
            loadedStreamingSpec = spec
            loadedHotwordsFingerprint = appliedFingerprint
            recognizer
        }

    private fun ensureOfflineRecognizer(spec: RefineModelSpec): OfflineRecognizer =
        synchronized(offlineLoadLock) {
            val existing = offlineRecognizer
            if (existing != null && loadedRefineSpec == spec) {
                return existing
            }
            existing?.release()
            offlineRecognizer = null
            loadedRefineSpec = null

            val threads = optimalThreads()
            val modelConfig = when (spec) {
                is RefineModelSpec.SenseVoice -> OfflineModelConfig(
                    senseVoice = OfflineSenseVoiceModelConfig(
                        model = spec.modelPath,
                        language = "auto",
                        useInverseTextNormalization = true
                    ),
                    tokens = spec.tokensPath,
                    numThreads = threads,
                    debug = false,
                    provider = "cpu"
                )
                is RefineModelSpec.FireRedCtc -> OfflineModelConfig(
                    fireRedAsrCtc = OfflineFireRedAsrCtcModelConfig(
                        model = spec.modelPath
                    ),
                    tokens = spec.tokensPath,
                    numThreads = threads,
                    debug = false,
                    provider = "cpu"
                )
            }
            val config = OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                modelConfig = modelConfig,
                decodingMethod = "greedy_search"
            )
            val t0 = System.nanoTime()
            val recognizer = OfflineRecognizer(assetManager = null, config = config)
            val ms = (System.nanoTime() - t0) / 1_000_000L
            Timber.i("Loaded refine ASR (${spec.displayName}) in ${ms}ms with $threads threads")
            offlineRecognizer = recognizer
            loadedRefineSpec = spec
            recognizer
        }

    private fun maybePrewarmOfflineRecognizer(session: ActiveSession) {
        if (session.runMode != VoiceRunMode.TwoPass) return
        val spec = session.inventory.refine ?: return
        if (offlineRecognizer != null && loadedRefineSpec == spec) return
        if (!canPrewarmPass2(session.appContext)) return
        val startGen = unloadGeneration.get()
        val job = prewarmScope.launch {
            if (session.canceled.get() || activeSession?.id != session.id ||
                unloadGeneration.get() != startGen
            ) {
                return@launch
            }
            runCatching {
                ensureOfflineRecognizer(spec)
                synchronized(offlineLoadLock) {
                    if (unloadGeneration.get() != startGen ||
                        (session.canceled.get() && activeSession == null)
                    ) {
                        offlineRecognizer?.release()
                        offlineRecognizer = null
                        loadedRefineSpec = null
                    }
                }
            }.onFailure {
                Timber.w(it, "Background Pass 2 prewarm failed")
            }
        }
        session.prewarmJob = job
        lastPrewarmJob = job
    }

    @SuppressLint("MissingPermission")
    fun startSession(
        context: Context,
        enableRefinePass: Boolean,
        preInspectedInventory: VoiceModelInventory? = null,
        hotwordPhrases: List<String> = emptyList(),
        onStage: (VoiceEngineStage) -> Unit,
        onPartial: (String) -> Unit,
        onLevel: (Float) -> Unit,
        onError: (String) -> Unit,
        onMaxDuration: () -> Unit = {}
    ): Long {
        val appCtx = context.applicationContext
        if (VoiceModelImporter.isBusy()) {
            onError(appCtx.getString(R.string.voice_importing))
            return -1L
        }
        if (!hasRecordPermission(appCtx)) {
            onError("missing_permission")
            return -1L
        }
        val inventory = preInspectedInventory ?: inspectModels(appCtx)
        val runMode = resolveRunMode(inventory, enableRefinePass)
        if (runMode == VoiceRunMode.Unavailable) {
            onError("missing_model")
            return -1L
        }

        val session = synchronized(sessionLock) {
            idleUnloadJob?.cancel()
            idleUnloadJob = null
            cancelActiveSessionLocked(null)

            val id = sessionSeq.incrementAndGet()
            ActiveSession(
                id = id,
                appContext = appCtx,
                inventory = inventory,
                runMode = runMode,
                hotwordPhrases = hotwordPhrases,
                onStage = onStage,
                onPartial = onPartial,
                onLevel = onLevel,
                onError = onError,
                onMaxDuration = onMaxDuration
            ).also {
                activeSession = it
            }
        }

        val wantsHotwords = inventory.streaming is StreamingModelSpec.Transducer && hotwordPhrases.isNotEmpty()
        val needColdLoad = when (runMode) {
            VoiceRunMode.StreamingOnly, VoiceRunMode.TwoPass ->
                onlineRecognizer == null ||
                    loadedStreamingSpec != inventory.streaming ||
                    (wantsHotwords != (loadedHotwordsFingerprint != null))
            VoiceRunMode.RefineOnly ->
                offlineRecognizer == null || loadedRefineSpec != inventory.refine
            VoiceRunMode.Unavailable -> false
        }
        onStage(if (needColdLoad) VoiceEngineStage.LoadingModel else VoiceEngineStage.Listening)

        // Start microphone capture immediately so initial syllables are buffered even during cold model load
        session.recordJob = recordScope.launch {
            captureMicrophone(session)
        }

        session.decodeJob = engineScope.launch {
            runStreamingLoop(session)
        }
        return session.id
    }

    @SuppressLint("MissingPermission")
    private suspend fun captureMicrophone(session: ActiveSession) {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(CHUNK_SAMPLES * 4)

        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        } catch (e: Throwable) {
            Timber.e(e, "Failed to construct AudioRecord")
            failSession(session, e.message ?: "AudioRecord init failed")
            return
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            failSession(session, "AudioRecord not initialized")
            return
        }

        val pcm16 = ShortArray(CHUNK_SAMPLES)
        var droppedChunks = 0
        try {
            recorder.startRecording()
            while (session.recording.get() && !session.canceled.get()) {
                val n = recorder.read(pcm16, 0, pcm16.size)
                if (n <= 0) {
                    if (n < 0) {
                        Timber.w("AudioRecord.read returned $n")
                        failSession(session, "AudioRecord read error ($n)")
                        break
                    }
                    continue
                }
                val floats = FloatArray(n)
                var sumSq = 0.0
                for (i in 0 until n) {
                    val v = pcm16[i] / 32768.0f
                    floats[i] = v
                    sumSq += (v * v).toDouble()
                }
                val rms = sqrt(sumSq / n).toFloat()
                if (rms >= 0.012f) {
                    session.hasSpeechEnergy = true
                }
                val level = ((rms - 0.008f) / 0.18f).coerceIn(0f, 1f)
                session.onLevel(level)
                val sendRes = session.audioChannel.trySend(floats)
                if (sendRes.isFailure && !session.canceled.get() && session.recording.get()) {
                    droppedChunks += 1
                    if (droppedChunks == 1 || droppedChunks % 20 == 0) {
                        Timber.w("Voice audio channel backpressure: dropped $droppedChunks chunks")
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Timber.e(e, "Error while recording audio")
            failSession(session, e.message ?: "Recording error")
        } finally {
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
            session.audioChannel.close()
        }
    }

    private fun failSession(session: ActiveSession, message: String) {
        session.recording.set(false)
        session.audioChannel.close()
        if (!session.canceled.getAndSet(true)) {
            session.onStage(VoiceEngineStage.Error)
            session.onError(message)
        }
        synchronized(sessionLock) {
            if (activeSession === session) {
                activeSession = null
            }
        }
        scheduleIdleUnload()
    }

    private suspend fun runStreamingLoop(session: ActiveSession) {
        val streamingSpec = session.inventory.streaming
        var recognizer: OnlineRecognizer? = null
        var stream: OnlineStream? = null
        var lastRawCurrent = ""

        try {
            when (session.runMode) {
                VoiceRunMode.StreamingOnly, VoiceRunMode.TwoPass -> {
                    if (streamingSpec != null) {
                        val hotwords = if (
                            streamingSpec is StreamingModelSpec.Transducer &&
                            session.hotwordPhrases.isNotEmpty()
                        ) {
                            VoiceHotwordManager.prepareHotwordsFile(
                                cacheDir = session.appContext.cacheDir,
                                tokensPath = streamingSpec.tokensPath,
                                phrases = session.hotwordPhrases
                            )
                        } else {
                            null
                        }
                        recognizer = ensureOnlineRecognizer(streamingSpec, hotwords)
                        stream = recognizer.createStream()
                        session.onlineStream = stream
                    }
                    if (session.runMode == VoiceRunMode.TwoPass) {
                        maybePrewarmOfflineRecognizer(session)
                    }
                }
                VoiceRunMode.RefineOnly -> {
                    session.inventory.refine?.let { ensureOfflineRecognizer(it) }
                }
                VoiceRunMode.Unavailable -> return
            }
            if (!session.canceled.get() && session.recording.get()) {
                session.onStage(VoiceEngineStage.Listening)
            }

            for (chunk in session.audioChannel) {
                if (session.canceled.get()) break
                if (session.shouldRecordForRefine) {
                    if (session.recordedSamples < MAX_RECORD_SAMPLES) {
                        session.recordedChunks.add(chunk)
                        session.recordedSamples += chunk.size
                        if (session.recordedSamples >= MAX_RECORD_SAMPLES) {
                            if (session.runMode == VoiceRunMode.RefineOnly) {
                                session.recording.set(false)
                                session.onMaxDuration()
                                break
                            }
                        }
                    } else if (!session.refineBufferTruncated) {
                        session.refineBufferTruncated = true
                        // Release ~3.8 MB PCM buffer immediately once TwoPass exceeds 60s
                        session.recordedChunks.clear()
                    }
                }
                if (recognizer != null && stream != null) {
                    stream.acceptWaveform(chunk, SAMPLE_RATE)
                    while (recognizer.isReady(stream)) {
                        recognizer.decode(stream)
                    }
                    val current = recognizer.getResult(stream).text
                    val isEndpoint = recognizer.isEndpoint(stream)
                    if (isEndpoint && current.isNotBlank()) {
                        if (session.pass1Committed.isNotEmpty()) {
                            session.pass1Committed.append(' ')
                        }
                        session.pass1Committed.append(current)
                        recognizer.reset(stream)
                        lastRawCurrent = ""
                        val combined = VoiceTextNormalizer.normalize(session.pass1Committed.toString())
                        if (combined != session.pass1Latest) {
                            session.pass1Latest = combined
                            session.onPartial(combined)
                        }
                    } else if (current != lastRawCurrent) {
                        lastRawCurrent = current
                        val raw = if (session.pass1Committed.isNotEmpty()) {
                            session.pass1Committed.toString() + " " + current
                        } else {
                            current
                        }
                        val normalized = VoiceTextNormalizer.normalize(raw)
                        if (normalized != session.pass1Latest) {
                            session.pass1Latest = normalized
                            session.onPartial(normalized)
                        }
                    }
                }
            }

            // Flush streaming tail when finishing normally
            if (!session.canceled.get() && recognizer != null && stream != null) {
                val tailSilence = FloatArray((SAMPLE_RATE * 0.48f).toInt())
                stream.acceptWaveform(tailSilence, SAMPLE_RATE)
                stream.inputFinished()
                while (recognizer.isReady(stream)) {
                    recognizer.decode(stream)
                }
                val finalSeg = recognizer.getResult(stream).text
                val raw = if (session.pass1Committed.isNotEmpty()) {
                    session.pass1Committed.toString() + " " + finalSeg
                } else {
                    finalSeg
                }
                val normalized = VoiceTextNormalizer.normalize(raw)
                if (normalized.isNotEmpty()) {
                    session.pass1Latest = normalized
                    session.onPartial(normalized)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Timber.e(e, "Streaming ASR decode error")
            session.recordJob?.cancel()
            failSession(session, e.message ?: "ASR decode failed")
        } finally {
            stream?.release()
            session.onlineStream = null
            if (session.canceled.get()) {
                session.recordedChunks.clear()
            }
        }
    }

    suspend fun finishSession(sessionId: Long): VoiceSessionResult {
        val session = synchronized(sessionLock) {
            activeSession?.takeIf { it.id == sessionId }
        } ?: return VoiceSessionResult("", "", false, 0L)

        session.recording.set(false)
        session.recordJob?.join()
        session.decodeJob?.join()

        val pass1Text = session.pass1Latest
        if (session.canceled.get()) {
            session.recordedChunks.clear()
            synchronized(sessionLock) {
                if (activeSession === session) {
                    activeSession = null
                }
            }
            scheduleIdleUnload()
            return VoiceSessionResult("", "", false, 0L)
        }

        val refineSpec = session.inventory.refine
        // If user spoke >60s in TwoPass mode and the refine buffer was truncated,
        // keep the complete streaming Pass 1 text instead of overwriting with a 60s snippet.
        val allowRefineForSession = when (session.runMode) {
            VoiceRunMode.RefineOnly -> refineSpec != null
            VoiceRunMode.TwoPass -> refineSpec != null && !session.refineBufferTruncated
            else -> false
        }
        val shouldRefine = allowRefineForSession &&
            session.recordedSamples >= MIN_REFINE_SAMPLES &&
            (session.hasSpeechEnergy || pass1Text.isNotBlank())

        val result = if (shouldRefine && refineSpec != null) {
            session.onStage(VoiceEngineStage.Refining)
            withContext(asrDispatcher) {
                if (session.canceled.get()) {
                    return@withContext VoiceSessionResult("", "", false, 0L)
                }
                val needsColdOffline = synchronized(offlineLoadLock) {
                    offlineRecognizer == null || loadedRefineSpec != refineSpec
                }
                if (needsColdOffline) {
                    val (low, avail) = availableMemBytes(session.appContext)
                    if (low || avail < MIN_COLD_REFINE_WITH_PASS1_BYTES) {
                        // Evict Pass 1 recognizer before cold-loading Pass 2 to prevent lmkd OOM kills
                        synchronized(onlineLoadLock) {
                            onlineRecognizer?.release()
                            onlineRecognizer = null
                            loadedStreamingSpec = null
                            loadedHotwordsFingerprint = null
                        }
                        val (stillLow, availAfter) = availableMemBytes(session.appContext)
                        if ((stillLow || availAfter < MIN_COLD_REFINE_ALONE_BYTES) && pass1Text.isNotBlank()) {
                            Timber.w("Skipping Pass 2 refine due to low available memory (%d MB)", availAfter / (1024 * 1024))
                            return@withContext VoiceSessionResult(
                                finalText = pass1Text,
                                pass1Text = pass1Text,
                                usedRefinePass = false,
                                refineLatencyMs = 0L
                            )
                        }
                    }
                }
                val t0 = System.nanoTime()
                val refined = runCatching {
                    runRefinePass(session, refineSpec, session.recordedChunks, session.recordedSamples)
                }.onFailure {
                    Timber.e(it, "Refine pass failed; falling back to streaming pass1")
                }.getOrDefault("")
                if (session.canceled.get()) {
                    return@withContext VoiceSessionResult("", "", false, 0L)
                }
                val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
                val finalText = refined.ifBlank { pass1Text }
                VoiceSessionResult(
                    finalText = finalText,
                    pass1Text = pass1Text,
                    usedRefinePass = refined.isNotBlank(),
                    refineLatencyMs = elapsedMs
                )
            }
        } else {
            VoiceSessionResult(
                finalText = pass1Text,
                pass1Text = pass1Text,
                usedRefinePass = false,
                refineLatencyMs = 0L
            )
        }

        session.recordedChunks.clear()
        synchronized(sessionLock) {
            if (activeSession === session) {
                activeSession = null
            }
        }
        if (session.canceled.get()) {
            scheduleIdleUnload()
            return VoiceSessionResult("", "", false, 0L)
        }
        session.onStage(VoiceEngineStage.Idle)
        scheduleIdleUnload()
        return result
    }

    /**
     * Streams audio directly from [chunks] into <=25s segment buffers without allocating
     * a full 60s merged FloatArray copy, splitting on the quietest 200ms pause in [21s..25s].
     */
    private fun runRefinePass(
        session: ActiveSession,
        spec: RefineModelSpec,
        chunks: List<FloatArray>,
        totalSamples: Int
    ): String {
        if (session.canceled.get()) return ""
        val recognizer = ensureOfflineRecognizer(spec)
        val sb = StringBuilder()
        var chunkIdx = 0
        var chunkOff = 0
        var remaining = totalSamples
        val segBuf = FloatArray(REFINE_SEGMENT_SAMPLES)

        while (remaining > 0 && chunkIdx < chunks.size && !session.canceled.get()) {
            val maxRead = min(REFINE_SEGMENT_SAMPLES, remaining)
            var written = 0
            val savedChunkIdx = chunkIdx
            val savedChunkOff = chunkOff
            while (written < maxRead && chunkIdx < chunks.size) {
                val c = chunks[chunkIdx]
                val avail = c.size - chunkOff
                val toCopy = min(avail, maxRead - written)
                if (toCopy > 0) {
                    System.arraycopy(c, chunkOff, segBuf, written, toCopy)
                    written += toCopy
                    chunkOff += toCopy
                }
                if (chunkOff >= c.size) {
                    chunkIdx += 1
                    chunkOff = 0
                }
            }
            if (written <= 0 || session.canceled.get()) break

            // If more audio follows beyond 25s, pick the lowest-RMS 200ms point in [21s..25s]
            var splitLen = written
            if (remaining > REFINE_SEGMENT_SAMPLES && written > REFINE_SPLIT_MIN_SAMPLES) {
                val winSamples = SAMPLE_RATE / 5 // 200 ms
                var bestPos = written
                var bestEnergy = Double.MAX_VALUE
                var pos = REFINE_SPLIT_MIN_SAMPLES
                while (pos + winSamples <= written) {
                    var sumSq = 0.0
                    for (k in pos until pos + winSamples) {
                        val v = segBuf[k].toDouble()
                        sumSq += v * v
                    }
                    if (sumSq < bestEnergy) {
                        bestEnergy = sumSq
                        bestPos = pos + winSamples / 2
                    }
                    pos += winSamples
                }
                if (bestPos < written) {
                    splitLen = bestPos
                    // Rewind chunk cursor to exact `saved + splitLen`
                    chunkIdx = savedChunkIdx
                    chunkOff = savedChunkOff
                    var skip = splitLen
                    while (skip > 0 && chunkIdx < chunks.size) {
                        val avail = chunks[chunkIdx].size - chunkOff
                        val step = min(avail, skip)
                        chunkOff += step
                        skip -= step
                        if (chunkOff >= chunks[chunkIdx].size) {
                            chunkIdx += 1
                            chunkOff = 0
                        }
                    }
                }
            }

            val input = if (splitLen == segBuf.size) segBuf else segBuf.copyOf(splitLen)
            val stream = recognizer.createStream()
            try {
                stream.acceptWaveform(input, SAMPLE_RATE)
                recognizer.decode(stream)
                if (session.canceled.get()) return ""
                val segText = recognizer.getResult(stream).text
                if (segText.isNotBlank()) {
                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(segText)
                }
            } finally {
                stream.release()
            }
            remaining -= splitLen
        }
        return if (session.canceled.get()) "" else VoiceTextNormalizer.normalize(sb.toString())
    }

    fun cancelSession(sessionId: Long? = null) {
        synchronized(sessionLock) {
            cancelActiveSessionLocked(sessionId)
        }
        scheduleIdleUnload()
    }

    private fun cancelActiveSessionLocked(expectedId: Long?) {
        val session = activeSession ?: return
        if (expectedId != null && session.id != expectedId) return
        activeSession = null
        session.canceled.set(true)
        session.recording.set(false)
        session.audioChannel.close()
        session.recordJob?.cancel()
        session.decodeJob?.cancel()
        session.prewarmJob?.cancel()
        // recordedChunks is cleared safely in runStreamingLoop's finally block once decodeJob exits.
    }

    private fun scheduleIdleUnload() {
        idleUnloadJob?.cancel()
        val minutes = runCatching {
            NonaPrefs.getInstance().keyboard.voiceIdleUnloadMinutes.getValue()
        }.getOrDefault(3)
        if (minutes <= 0) {
            unloadIfIdle("immediate_policy")
            return
        }
        idleUnloadJob = engineScope.launch {
            delay(minutes * 60_000L)
            unloadIfIdle("idle_${minutes}m")
        }
    }

    fun unloadOfflineIfIdle(reason: String) {
        engineScope.launch {
            if (activeSession != null) return@launch
            var released = false
            synchronized(offlineLoadLock) {
                if (activeSession == null && offlineRecognizer != null) {
                    offlineRecognizer?.release()
                    offlineRecognizer = null
                    loadedRefineSpec = null
                    released = true
                }
            }
            if (released) {
                Timber.i("Unloaded offline refine ASR model ($reason)")
            }
        }
    }

    fun unloadIfIdle(reason: String) {
        engineScope.launch {
            if (activeSession != null) return@launch
            var releasedAny = false
            synchronized(offlineLoadLock) {
                if (activeSession == null && offlineRecognizer != null) {
                    offlineRecognizer?.release()
                    offlineRecognizer = null
                    loadedRefineSpec = null
                    releasedAny = true
                }
            }
            synchronized(onlineLoadLock) {
                if (activeSession == null && onlineRecognizer != null) {
                    onlineRecognizer?.release()
                    onlineRecognizer = null
                    loadedStreamingSpec = null
                    loadedHotwordsFingerprint = null
                    releasedAny = true
                }
            }
            if (releasedAny) {
                Timber.i("Unloaded local ASR models ($reason)")
            }
        }
    }

    /**
     * Cancel any active session and synchronously unload both recognizers
     * (used before importing or deleting local model files on disk).
     */
    suspend fun unloadAllNow(reason: String) {
        unloadGeneration.incrementAndGet()
        val (oldSession, pendingPrewarm) = synchronized(sessionLock) {
            idleUnloadJob?.cancel()
            idleUnloadJob = null
            val s = activeSession
            cancelActiveSessionLocked(null)
            val prewarm = lastPrewarmJob
            lastPrewarmJob = null
            s to prewarm
        }
        oldSession?.recordJob?.join()
        oldSession?.decodeJob?.join()
        oldSession?.prewarmJob?.cancel()
        oldSession?.prewarmJob?.join()
        if (pendingPrewarm != null && pendingPrewarm !== oldSession?.prewarmJob) {
            pendingPrewarm.cancel()
            pendingPrewarm.join()
        }
        withContext(asrDispatcher) {
            synchronized(offlineLoadLock) {
                offlineRecognizer?.release()
                offlineRecognizer = null
                loadedRefineSpec = null
            }
            synchronized(onlineLoadLock) {
                onlineRecognizer?.release()
                onlineRecognizer = null
                loadedStreamingSpec = null
                loadedHotwordsFingerprint = null
            }
            Timber.i("Unloaded all local ASR models synchronously ($reason)")
        }
    }
}
