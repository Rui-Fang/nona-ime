package online.rayf.nonaime.engine

import androidx.annotation.StringRes
import kotlinx.serialization.Serializable
import online.rayf.nonaime.R
import online.rayf.nonaime.data.prefs.LabeledEnum

enum class NonaInputMode(val code: Int) {
    T9(0),
    Qwerty(1),
    Shuangpin(2),
    English(3)
}

enum class ShuangpinSchemeOption(
    val code: Int,
    @StringRes override val stringRes: Int
) : LabeledEnum {
    Xiaohe(0, R.string.shuangpin_xiaohe),
    Ziranma(1, R.string.shuangpin_ziranma),
    Microsoft(2, R.string.shuangpin_microsoft),
    Sogou(3, R.string.shuangpin_sogou),
    Ziguang(4, R.string.shuangpin_ziguang),
    SmartAbc(5, R.string.shuangpin_smart_abc)
}

enum class OpenCcModeOption(
    val code: Int,
    @StringRes override val stringRes: Int
) : LabeledEnum {
    Off(0, R.string.opencc_off),
    S2T(1, R.string.opencc_s2t),
    S2TW(2, R.string.opencc_s2tw),
    S2TWP(3, R.string.opencc_s2twp),
    S2HK(4, R.string.opencc_s2hk),
    T2S(5, R.string.opencc_t2s);

    val isTraditional: Boolean
        get() = this == S2T || this == S2TW || this == S2TWP || this == S2HK
}

enum class TraditionalVariantOption(
    @StringRes override val stringRes: Int
) : LabeledEnum {
    S2T(R.string.opencc_s2t),
    S2TW(R.string.opencc_s2tw),
    S2TWP(R.string.opencc_s2twp),
    S2HK(R.string.opencc_s2hk);

    fun toOpenCcMode(): OpenCcModeOption = when (this) {
        S2T -> OpenCcModeOption.S2T
        S2TW -> OpenCcModeOption.S2TW
        S2TWP -> OpenCcModeOption.S2TWP
        S2HK -> OpenCcModeOption.S2HK
    }
}

enum class SimplifiedVariantOption(
    @StringRes override val stringRes: Int
) : LabeledEnum {
    Off(R.string.opencc_off),
    T2S(R.string.opencc_t2s);

    fun toOpenCcMode(): OpenCcModeOption = when (this) {
        Off -> OpenCcModeOption.Off
        T2S -> OpenCcModeOption.T2S
    }
}

data class PreeditSpan(
    val text: String,
    val locked: Boolean
)

data class T9SyllableOption(
    val begin: Int,
    val end: Int,
    val sylId: Int,
    val label: String
)

data class EngineCandidate(
    val display: String,
    val comment: String,
    val source: Int
) {
    companion object {
        const val SOURCE_SENTENCE = 0
        const val SOURCE_PREFIX_WORD = 1
        const val SOURCE_CUSTOM_PHRASE = 2
        const val SOURCE_MIXED_ENGLISH = 3
        const val SOURCE_CHAIZI = 4
        const val SOURCE_ENGLISH_WORD = 5
        const val SOURCE_PREDICTION = 6
        const val SOURCE_SYNTHETIC_DIRECT = 100
    }
}

data class EngineSnapshot(
    val composing: Boolean = false,
    val hasLocks: Boolean = false,
    val isChaizi: Boolean = false,
    val neuralEligible: Boolean = false,
    val revision: Long = 0L,
    val commitText: String = "",
    val strokeFilter: String = "",
    val preeditSpans: List<PreeditSpan> = emptyList(),
    val t9Options: List<T9SyllableOption> = emptyList(),
    val candidates: List<EngineCandidate> = emptyList()
) {
    companion object {
        val EMPTY = EngineSnapshot()
    }
}

data class UserDictStats(
    val totalUserWords: Int = 0,
    val totalBoostedWords: Int = 0,
    val count1h: Int = 0,
    val count24h: Int = 0,
    val count7d: Int = 0
)

data class UserDictEntry(
    val word: String,
    val pinyin: String,
    val frequency: Int,
    val isUserWord: Boolean,
    val scoreBoostQ1000: Int,
    val lastUsedMs: Long
)

data class UserDictSnapshot(
    val stats: UserDictStats = UserDictStats(),
    val entries: List<UserDictEntry> = emptyList()
)

data class CustomPhraseItem(
    val key: String,
    val order: Int = 1,
    val enabled: Boolean = true,
    val value: String
)

@Serializable
data class ExternalDictMeta(
    val id: String,
    val name: String,
    val fileName: String,
    val enabled: Boolean = true,
    val entryCount: Int = 0,
    val sizeBytes: Long = 0L
)
