/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Nona IME Contributors
 */
package online.rayf.nonaime.data.prefs

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.annotation.Keep
import androidx.annotation.RequiresApi
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import online.rayf.nonaime.NonaApplication
import online.rayf.nonaime.R
import online.rayf.nonaime.data.InputFeedbacks.InputFeedbackMode
import online.rayf.nonaime.data.theme.ThemePreset
import online.rayf.nonaime.engine.OpenCcModeOption
import online.rayf.nonaime.engine.ShuangpinSchemeOption
import online.rayf.nonaime.engine.SimplifiedVariantOption
import online.rayf.nonaime.engine.TraditionalVariantOption
import online.rayf.nonaime.input.bar.ToolbarItem
import online.rayf.nonaime.input.candidates.CandidateEmojiMode
import online.rayf.nonaime.input.keyboard.ChineseLayoutMode
import online.rayf.nonaime.input.keyboard.SidePanelSymbolConfig
import online.rayf.nonaime.input.keyboard.SpaceLongPressBehavior
import online.rayf.nonaime.input.keyboard.T9LongPressComposingBehavior
import online.rayf.nonaime.input.voice.VoiceInputEngine
import online.rayf.nonaime.utils.appContext
import online.rayf.nonaime.utils.defaultPrefs

enum class NavbarBackground(override val stringRes: Int) : LabeledEnum {
    None(R.string.navbar_bkg_none),
    ColorOnly(R.string.navbar_bkg_color_only),
    Full(R.string.navbar_bkg_full)
}

/**
 * Type-safe preference store for Nona IME.
 * Preserves all historical SharedPreferences keys so existing user data upgrades losslessly.
 */
class NonaPrefs(private val sp: SharedPreferences) {

    class Internal(sp: SharedPreferences) : PrefGroup(sp) {
        val diagPerfLog = bool("diag_perf_log", true)
        val diagInputReplay = bool("diag_input_replay", false)
        val verboseLog = bool("verbose_log", false)
        val pid = int("pid", 0)
        val needNotifications = bool("need_notifications", true)
    }

    class Engine(sp: SharedPreferences) : PrefGroup(sp) {
        val enableShuangpin = bool("engine_enable_shuangpin", false).apply {
            if (!sp.contains(key)) {
                val savedLayout = runCatching { sp.getString("chinese_layout_mode", null) }.getOrNull()
                if (savedLayout == ChineseLayoutMode.Shuangpin.name) {
                    setValue(true)
                }
            }
        }
        val shuangpinScheme = enum("engine_shuangpin_scheme", ShuangpinSchemeOption.Xiaohe)
        val traditionalEnabled = bool("engine_traditional_enabled", false)
        val traditionalVariant = enum("engine_traditional_variant", TraditionalVariantOption.S2T)
        val simplifiedVariant = enum("engine_simplified_variant", SimplifiedVariantOption.Off)
        val enablePrediction = bool("engine_enable_prediction", true)
        val enableT9MixedEnglish = bool("engine_enable_t9_mixed", true)
        val enableEnglishCompletion = bool("engine_enable_en_comp", true)
        val enableEnglishAutoCorrect = bool("engine_enable_en_autocorrect", true)
        val enableEnglishAutoCaps = bool("engine_enable_en_autocaps", true)
        val enableDoubleSpacePeriod = bool("engine_enable_double_space_period", true)
        val enableSmartPunctuation = bool("engine_enable_smart_punctuation", true)
        val enableDynamicDateTime = bool("engine_enable_dynamic_datetime", true)
        val enableLearning = bool("engine_enable_learning", true)
        val touchDriftCorrection = bool("engine_touch_drift_correction", true)
        val enableNeuralRescore = bool("engine_enable_neural_rescore", true)

        val fuzzyZZh = bool("engine_fuzzy_z_zh", false)
        val fuzzyCCh = bool("engine_fuzzy_c_ch", false)
        val fuzzySSh = bool("engine_fuzzy_s_sh", false)
        val fuzzyNL = bool("engine_fuzzy_n_l", false)
        val fuzzyFH = bool("engine_fuzzy_f_h", false)
        val fuzzyRL = bool("engine_fuzzy_r_l", false)
        val fuzzyAnAng = bool("engine_fuzzy_an_ang", false)
        val fuzzyEnEng = bool("engine_fuzzy_en_eng", false)
        val fuzzyInIng = bool("engine_fuzzy_in_ing", false)
        val fuzzyIanIang = bool("engine_fuzzy_ian_iang", false)
        val fuzzyUanUang = bool("engine_fuzzy_uan_uang", false)
        val fuzzyUOu = bool("engine_fuzzy_u_ou", false)
        val fuzzyVeUe = bool("engine_fuzzy_ve_ue", false)
        val fuzzyVU = bool("engine_fuzzy_v_u", false)

        fun resolveOpenCcMode(): OpenCcModeOption =
            if (traditionalEnabled.getValue()) {
                traditionalVariant.getValue().toOpenCcMode()
            } else {
                simplifiedVariant.getValue().toOpenCcMode()
            }

        fun computeFuzzyBits(): Int {
            var bits = 0
            if (fuzzyZZh.getValue()) bits = bits or (1 shl 0)
            if (fuzzyCCh.getValue()) bits = bits or (1 shl 1)
            if (fuzzySSh.getValue()) bits = bits or (1 shl 2)
            if (fuzzyNL.getValue()) bits = bits or (1 shl 3)
            if (fuzzyRL.getValue()) bits = bits or (1 shl 4)
            if (fuzzyFH.getValue()) bits = bits or (1 shl 5)
            if (fuzzyAnAng.getValue()) bits = bits or (1 shl 6)
            if (fuzzyEnEng.getValue()) bits = bits or (1 shl 7)
            if (fuzzyInIng.getValue()) bits = bits or (1 shl 8)
            if (fuzzyIanIang.getValue()) bits = bits or (1 shl 9)
            if (fuzzyUanUang.getValue()) bits = bits or (1 shl 10)
            if (fuzzyUOu.getValue()) bits = bits or (1 shl 11)
            if (fuzzyVeUe.getValue()) bits = bits or (1 shl 12)
            if (fuzzyVU.getValue()) bits = bits or (1 shl 13)
            return bits
        }
    }

    class Keyboard(sp: SharedPreferences) : PrefGroup(sp) {
        val hapticOnKeyPress = enum("haptic_on_keypress", InputFeedbackMode.FollowingSystem)
        val hapticOnKeyUp = bool("haptic_on_keyup", false)
        val hapticOnRepeat = bool("haptic_on_repeat", false)
        val buttonPressVibrationMilliseconds = int("button_vibration_press_milliseconds", 0, 0, 100, 1, "ms")
        val buttonLongPressVibrationMilliseconds = int("button_vibration_long_press_milliseconds", 0, 0, 100, 1, "ms")
        val buttonPressVibrationAmplitude = int("button_vibration_press_amplitude", 0, 0, 255)
        val buttonLongPressVibrationAmplitude = int("button_vibration_long_press_amplitude", 0, 0, 255)
        val soundOnKeyPress = enum("sound_on_keypress", InputFeedbackMode.FollowingSystem)
        val soundOnKeyPressVolume = int("button_sound_volume", 0, 0, 100, 1, "%")

        val focusChangeResetKeyboard = bool("reset_keyboard_on_focus_change", true)
        val chineseLayoutMode = enum("chinese_layout_mode", ChineseLayoutMode.T9)
        val t9LongPressComposingBehavior = enum(
            "t9_long_press_composing_behavior",
            T9LongPressComposingBehavior.CommitAndAppend
        )
        val toolbarItems = codec("toolbar_items", ToolbarItem.DEFAULT_ITEMS, ToolbarItem.ListCodec)
        val keepLettersUppercase = bool("keep_keyboard_letters_uppercase", false)

        val voiceInputEngine = enum("voice_input_engine", VoiceInputEngine.LocalOffline)
        val voiceTwoPassRefine = bool("voice_two_pass_refine", true)
        val voiceHotwordsEnabled = bool("voice_hotwords_enabled", true)
        val voiceIdleUnloadMinutes = int("voice_idle_unload_minutes", 5, 0, 15, 1, "min")
        val preferredVoiceInput = string("preferred_voice_input", "")

        val longPressDelay = int("keyboard_long_press_delay", 300, 100, 700, 10, "ms")
        val spaceKeyLongPressBehavior = enum("space_long_press_behavior", SpaceLongPressBehavior.VoiceInput).apply {
            val raw = sp.getString(key, null)
            if (raw == "Enumerate" || raw == "ToggleActivate") {
                setValue(SpaceLongPressBehavior.ShowPicker)
            }
        }
        val spaceSwipeMoveCursor = bool("space_swipe_move_cursor", true)
        val flickUpSecondary = bool("keyboard_flick_up_secondary", true)
        val keyPopupPreview = bool("keyboard_key_popup_preview", true)
        val inlineSuggestions = bool("keyboard_inline_suggestions", true)

        val keyboardHeightPercent = int("keyboard_height_percent", 25, 15, 75, 1, "%")
        val keyboardHeightPercentLandscape = int("keyboard_height_percent_landscape", 49, 15, 75, 1, "%")
        val keyboardSidePadding = int("keyboard_side_padding", 0, 0, 300, 1, "dp")
        val keyboardSidePaddingLandscape = int("keyboard_side_padding_landscape", 0, 0, 300, 1, "dp")
        val keyboardBottomPadding = int("keyboard_bottom_padding", 0, 0, 100, 1, "dp")
        val keyboardBottomPaddingLandscape = int("keyboard_bottom_padding_landscape", 0, 0, 100, 1, "dp")

        val candidateFontSize = int("candidate_font_size", 19, 14, 26, 1, "sp")
        val candidateHighlightFirst = bool("candidate_highlight_first", true)
        val candidateBoldFirst = bool("candidate_bold_first", true)
        val candidateEmojiMode = enum("candidate_emoji_mode", CandidateEmojiMode.Demoted)
    }

    class Clipboard(sp: SharedPreferences) : PrefGroup(sp) {
        val clipboardListening = bool("clipboard_enable", true)
        val clipboardHistoryLimit = int("clipboard_limit", 10, 0, 500)
        val clipboardSuggestion = bool("clipboard_suggestion", true)
        val clipboardItemTimeout = int("clipboard_item_timeout", 30, -1, Int.MAX_VALUE, 1, "s")
        val clipboardReturnAfterPaste = bool("clipboard_return_after_paste", false)
        val clipboardMaskSensitive = bool("clipboard_mask_sensitive", true)
    }

    class Symbols(sp: SharedPreferences) : PrefGroup(sp) {
        val symbolReturnAfterCommit = bool("symbol_return_after_commit", false)
        val t9SideSymbols = codec(
            "t9_side_symbols",
            SidePanelSymbolConfig.DEFAULT_T9_SYMBOLS,
            SidePanelSymbolConfig.ListCodec
        )
        val numberSideSymbols = codec(
            "number_side_symbols",
            SidePanelSymbolConfig.DEFAULT_NUMBER_SYMBOLS,
            SidePanelSymbolConfig.ListCodec
        )
    }

    class ThemeSettings(sp: SharedPreferences) : PrefGroup(sp) {
        val keyBorder = bool("key_border", true)
        val keyBorderStroke = bool("key_border_stroke", false)
        val keyHorizontalMargin = int("key_horizontal_margin", 2, 0, 24, 1, "dp")
        val keyHorizontalMarginLandscape = int("key_horizontal_margin_landscape", 2, 0, 24, 1, "dp")
        val keyVerticalMargin = int("key_vertical_margin", 3, 0, 24, 1, "dp")
        val keyVerticalMarginLandscape = int("key_vertical_margin_landscape", 2, 0, 24, 1, "dp")
        val keyRadius = int("key_radius", 7, 0, 48, 1, "dp")
        val textEditingButtonRadius = int("text_editing_button_radius", 10, 0, 48, 1, "dp")
        val clipboardEntryRadius = int("clipboard_entry_radius", 10, 0, 48, 1, "dp")
        val navbarBackground = enum(
            "navbar_background",
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) NavbarBackground.Full else NavbarBackground.ColorOnly
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                sp.edit { remove(key) }
            }
        }
        val normalModeTheme = theme("normal_mode_theme", ThemePreset.PenguinDark)
        val followSystemDayNightTheme = bool("follow_system_dark_mode", true)
        val customFontName = string("custom_font_name", "")
        val lightModeTheme = theme("light_mode_theme", ThemePreset.PenguinLight)
        val darkModeTheme = theme("dark_mode_theme", ThemePreset.PenguinDark)

        val dayNightModeKeys: Set<String> = setOf(
            followSystemDayNightTheme.key,
            lightModeTheme.key,
            darkModeTheme.key,
            normalModeTheme.key
        )
    }

    class Advanced(sp: SharedPreferences) : PrefGroup(sp) {
        val ignoreSystemCursor = bool("ignore_system_cursor", false)
        val ignoreSystemWindowInsets = bool("ignore_system_window_insets", false)
    }

    val internal = Internal(sp)
    val engine = Engine(sp)
    val keyboard = Keyboard(sp)
    val clipboard = Clipboard(sp)
    val symbols = Symbols(sp)
    val theme = ThemeSettings(sp)
    val advanced = Advanced(sp)

    private val allGroups: List<PrefGroup> = listOf(
        internal, engine, keyboard, clipboard, symbols, theme, advanced
    )

    @Volatile
    private var dpSyncJob: Job? = null

    @Keep
    private val spListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null) return@OnSharedPreferenceChangeListener
        allGroups.forEach { it.dispatchChange(key) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
            key != internal.pid.key &&
            key != "last_crash_time" &&
            !isRestoringAndExiting
        ) {
            scheduleDirectBootSync()
        }
    }

    init {
        sp.registerOnSharedPreferenceChangeListener(spListener)
    }

    @RequiresApi(Build.VERSION_CODES.N)
    private fun scheduleDirectBootSync() {
        val app = runCatching { NonaApplication.getInstance() }.getOrNull() ?: return
        if (app.isDirectBootMode) return
        dpSyncJob?.cancel()
        dpSyncJob = app.coroutineScope.launch(Dispatchers.IO) {
            delay(500L)
            if (!isRestoringAndExiting && !app.isDirectBootMode) {
                runCatching { syncToDeviceProtectedStorage(app.applicationContext) }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.N)
    fun syncToDeviceProtectedStorage(ctx: Context = appContext) {
        if (isRestoringAndExiting) return
        val dpSp = ctx.createDeviceProtectedStorageContext().defaultPrefs()
        dpSp.edit {
            internal.verboseLog.copyTo(this)
            listOf(engine, keyboard, clipboard, symbols, theme, advanced).forEach { group ->
                group.allPrefs.forEach { it.copyTo(this) }
            }
        }
    }

    companion object {
        @Volatile
        var isRestoringAndExiting: Boolean = false

        @Volatile
        private var instance: NonaPrefs? = null

        fun init(sharedPreferences: SharedPreferences) {
            if (instance != null) return
            instance = NonaPrefs(sharedPreferences)
        }

        fun getInstance(): NonaPrefs =
            instance ?: throw IllegalStateException("NonaPrefs has not been initialized")
    }
}
