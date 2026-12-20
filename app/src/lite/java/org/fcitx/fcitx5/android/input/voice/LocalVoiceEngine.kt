package org.fcitx.fcitx5.android.input.voice

import android.content.Context
import org.fcitx.fcitx5.android.R

/**
 * Lite flavor stub: no sherpa-onnx AAR or native ASR runtime bundled.
 */
object LocalVoiceEngine {
    const val SAMPLE_RATE = 16000
    const val MAX_RECORD_SECONDS = 60

    fun hasRecordPermission(context: Context): Boolean = false
    fun cachedModels(): VoiceModelInventory? = null
    fun invalidateModelCache() {}
    fun inspectModels(context: Context): VoiceModelInventory =
        VoiceModelInventory(context.filesDir, null, null)

    fun formatHomeSummary(context: Context, inventory: VoiceModelInventory? = null): String =
        context.getString(R.string.voice_lite_unavailable)

    fun formatDetailedStatus(context: Context, inventory: VoiceModelInventory? = null): String =
        context.getString(R.string.voice_lite_unavailable)

    fun resolveRunMode(inventory: VoiceModelInventory, enableRefinePass: Boolean): VoiceRunMode =
        VoiceRunMode.Unavailable

    fun hasSpeechEnergy(sessionId: Long): Boolean = false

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
        onStage(VoiceEngineStage.Error)
        onError(context.getString(R.string.voice_lite_unavailable))
        return -1L
    }

    suspend fun finishSession(sessionId: Long): VoiceSessionResult? = null
    fun cancelSession(sessionId: Long? = null) {}
    fun unloadOfflineIfIdle(reason: String) {}
    fun unloadIfIdle(reason: String) {}
    fun unloadAllNow(reason: String) {}
}
