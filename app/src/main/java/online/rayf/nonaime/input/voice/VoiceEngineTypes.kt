package online.rayf.nonaime.input.voice

enum class VoiceEngineStage {
    Idle,
    LoadingModel,
    Listening,
    Refining,
    Error
}

enum class VoiceRunMode {
    Unavailable,
    StreamingOnly,
    RefineOnly,
    TwoPass
}

data class VoiceSessionResult(
    val finalText: String,
    val pass1Text: String,
    val usedRefinePass: Boolean,
    val refineLatencyMs: Long
)
