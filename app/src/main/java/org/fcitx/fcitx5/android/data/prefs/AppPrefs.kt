/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2025 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.prefs

import android.content.SharedPreferences
import android.os.Build
import androidx.annotation.Keep
import androidx.annotation.RequiresApi
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.InputFeedbacks.InputFeedbackMode
import org.fcitx.fcitx5.android.engine.OpenCcModeOption
import org.fcitx.fcitx5.android.engine.ShuangpinSchemeOption
import org.fcitx.fcitx5.android.engine.SimplifiedVariantOption
import org.fcitx.fcitx5.android.engine.TraditionalVariantOption
import org.fcitx.fcitx5.android.input.bar.ToolbarItem
import org.fcitx.fcitx5.android.input.candidates.CandidateEmojiMode
import org.fcitx.fcitx5.android.input.candidates.expanded.ExpandedCandidateStyle
import org.fcitx.fcitx5.android.input.candidates.floating.FloatingCandidatesMode
import org.fcitx.fcitx5.android.input.candidates.floating.FloatingCandidatesOrientation
import org.fcitx.fcitx5.android.input.candidates.horizontal.HorizontalCandidateMode
import org.fcitx.fcitx5.android.input.keyboard.ChineseLayoutMode
import org.fcitx.fcitx5.android.input.keyboard.KeyboardHeightPercentBase
import org.fcitx.fcitx5.android.input.keyboard.LangSwitchBehavior
import org.fcitx.fcitx5.android.input.keyboard.SidePanelSymbolConfig
import org.fcitx.fcitx5.android.input.keyboard.SpaceLongPressBehavior
import org.fcitx.fcitx5.android.input.keyboard.SwipeSymbolDirection
import org.fcitx.fcitx5.android.input.keyboard.T9LongPressComposingBehavior
import org.fcitx.fcitx5.android.input.picker.PickerWindow
import org.fcitx.fcitx5.android.input.popup.EmojiModifier
import org.fcitx.fcitx5.android.input.voice.VoiceInputEngine
import org.fcitx.fcitx5.android.utils.DeviceUtil
import org.fcitx.fcitx5.android.utils.appContext
import org.fcitx.fcitx5.android.utils.vibrator

class AppPrefs(private val sharedPreferences: SharedPreferences) {

    inner class Internal : ManagedPreferenceInternal(sharedPreferences) {
        val firstRun = bool("first_run", true)
        val lastSymbolLayout = string("last_symbol_layout", PickerWindow.Key.Symbol.name)
        val lastPickerType = string("last_picker_type", PickerWindow.Key.Emoji.name)
        val verboseLog = bool("verbose_log", false)
        val pid = int("pid", 0)
        val editorInfoInspector = bool("editor_info_inspector", false)
        val needNotifications = bool("need_notifications", true)
    }

    inner class Advanced : ManagedPreferenceCategory(R.string.advanced, sharedPreferences) {
        val ignoreSystemCursor = switch(R.string.ignore_sys_cursor, "ignore_system_cursor", false)
        val hideKeyConfig = switch(R.string.hide_key_config, "hide_key_config", true)
        val disableAnimation = switch(R.string.disable_animation, "disable_animation", false)
        val ignoreSystemWindowInsets = switch(
            R.string.ignore_system_window_insets, "ignore_system_window_insets", false
        )
        val keyboardHeightPercentBase = enumList(
            R.string.keyboard_height_percent_base,
            "keyboard_height_percent_base",
            KeyboardHeightPercentBase.DisplayMetrics
        )
    }

    inner class Keyboard : ManagedPreferenceCategory(R.string.virtual_keyboard, sharedPreferences) {
        val hapticOnKeyPress =
            enumList(
                R.string.button_haptic_feedback,
                "haptic_on_keypress",
                InputFeedbackMode.FollowingSystem
            )
        val hapticOnKeyUp = switch(
            R.string.button_up_haptic_feedback,
            "haptic_on_keyup",
            false
        ) { hapticOnKeyPress.getValue() != InputFeedbackMode.Disabled }
        val hapticOnRepeat = switch(R.string.haptic_on_repeat, "haptic_on_repeat", false)

        val buttonPressVibrationMilliseconds: ManagedPreference.PInt
        val buttonLongPressVibrationMilliseconds: ManagedPreference.PInt

        init {
            val (primary, secondary) = twinInt(
                R.string.button_vibration_milliseconds,
                R.string.button_press,
                "button_vibration_press_milliseconds",
                0,
                R.string.button_long_press,
                "button_vibration_long_press_milliseconds",
                0,
                0,
                100,
                "ms",
                defaultLabel = R.string.system_default
            ) { hapticOnKeyPress.getValue() != InputFeedbackMode.Disabled }
            buttonPressVibrationMilliseconds = primary
            buttonLongPressVibrationMilliseconds = secondary
        }

        val buttonPressVibrationAmplitude: ManagedPreference.PInt
        val buttonLongPressVibrationAmplitude: ManagedPreference.PInt

        init {
            val (primary, secondary) = twinInt(
                R.string.button_vibration_amplitude,
                R.string.button_press,
                "button_vibration_press_amplitude",
                0,
                R.string.button_long_press,
                "button_vibration_long_press_amplitude",
                0,
                0,
                255,
                defaultLabel = R.string.system_default
            ) {
                (hapticOnKeyPress.getValue() != InputFeedbackMode.Disabled)
                        // hide this if using default duration
                        && (buttonPressVibrationMilliseconds.getValue() != 0 || buttonLongPressVibrationMilliseconds.getValue() != 0)
                        && (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && appContext.vibrator.hasAmplitudeControl())
            }
            buttonPressVibrationAmplitude = primary
            buttonLongPressVibrationAmplitude = secondary
        }

        val soundOnKeyPress = enumList(
            R.string.button_sound,
            "sound_on_keypress",
            InputFeedbackMode.FollowingSystem
        )
        val soundOnKeyPressVolume = int(
            R.string.button_sound_volume,
            "button_sound_volume",
            0,
            0,
            100,
            "%",
            defaultLabel = R.string.system_default
        ) {
            soundOnKeyPress.getValue() != InputFeedbackMode.Disabled
        }
        val focusChangeResetKeyboard =
            switch(R.string.reset_keyboard_on_focus_change, "reset_keyboard_on_focus_change", true)
        val chineseLayoutMode = enumList(
            R.string.chinese_layout_mode,
            "chinese_layout_mode",
            ChineseLayoutMode.T9
        )
        val t9LongPressComposingBehavior = enumList(
            R.string.t9_long_press_composing_behavior,
            "t9_long_press_composing_behavior",
            T9LongPressComposingBehavior.CommitAndAppend
        )
        val expandToolbarByDefault =
            switch(R.string.expand_toolbar_by_default, "expand_toolbar_by_default", true)
        val toolbarItems = ManagedPreference.PStringLike(
            sharedPreferences,
            "toolbar_items",
            ToolbarItem.DEFAULT_ITEMS,
            ToolbarItem.ListCodec
        ).apply { register() }
        val inlineSuggestions = switch(R.string.inline_suggestions, "inline_suggestions", true)
        val toolbarNumRowOnPassword =
            switch(R.string.toolbar_num_row_on_password, "toolbar_num_row_on_password", true)
        val popupOnKeyPress = switch(R.string.popup_on_key_press, "popup_on_key_press", true)
        val keepLettersUppercase = switch(
            R.string.keep_keyboard_letters_uppercase,
            "keep_keyboard_letters_uppercase",
            false
        )

        val showVoiceInputButton =
            switch(R.string.show_voice_input_button, "show_voice_input_button", false)
        val voiceInputEngine = enumList(
            R.string.voice_input_engine,
            "voice_input_engine",
            VoiceInputEngine.LocalOffline
        )
        val voiceTwoPassRefine = switch(
            R.string.voice_two_pass_refine,
            "voice_two_pass_refine",
            true
        ) {
            voiceInputEngine.getValue() == VoiceInputEngine.LocalOffline
        }
        val voiceHotwordsEnabled = switch(
            R.string.voice_hotwords_enabled,
            "voice_hotwords_enabled",
            true,
            R.string.voice_hotwords_enabled_summary
        ) {
            voiceInputEngine.getValue() == VoiceInputEngine.LocalOffline
        }
        val voiceIdleUnloadMinutes = int(
            R.string.voice_idle_unload_minutes,
            "voice_idle_unload_minutes",
            5,
            0,
            15,
            "min"
        ) {
            voiceInputEngine.getValue() == VoiceInputEngine.LocalOffline
        }
        val preferredVoiceInput = voiceInputPreference(
            R.string.preferred_voice_input, "preferred_voice_input", ""
        ) {
            voiceInputEngine.getValue() == VoiceInputEngine.SystemVoiceIme && (
                showVoiceInputButton.getValue() ||
                    ToolbarItem.BuiltinItem(ToolbarItem.Builtin.VoiceInput) in toolbarItems.getValue() ||
                    spaceKeyLongPressBehavior.getValue() == SpaceLongPressBehavior.VoiceInput
                )
        }

        val expandKeypressArea =
            switch(R.string.expand_keypress_area, "expand_keypress_area", false)
        val swipeSymbolDirection = enumList(
            R.string.swipe_symbol_behavior,
            "swipe_symbol_behavior",
            SwipeSymbolDirection.Down
        )
        val longPressDelay = int(
            R.string.keyboard_long_press_delay,
            "keyboard_long_press_delay",
            300,
            100,
            700,
            "ms",
            10
        )
        val spaceKeyLongPressBehavior = enumList(
            R.string.space_long_press_behavior,
            "space_long_press_behavior",
            SpaceLongPressBehavior.VoiceInput
        )
        val spaceSwipeMoveCursor =
            switch(R.string.space_swipe_move_cursor, "space_swipe_move_cursor", true)
        val showLangSwitchKey =
            switch(R.string.show_lang_switch_key, "show_lang_switch_key", true)
        val langSwitchKeyBehavior = enumList(
            R.string.lang_switch_key_behavior,
            "lang_switch_key_behavior",
            LangSwitchBehavior.Enumerate
        ) { showLangSwitchKey.getValue() }

        val keyboardHeightPercent: ManagedPreference.PInt
        val keyboardHeightPercentLandscape: ManagedPreference.PInt

        init {
            val (primary, secondary) = twinInt(
                R.string.keyboard_height,
                R.string.portrait,
                "keyboard_height_percent",
                25,
                R.string.landscape,
                "keyboard_height_percent_landscape",
                49,
                10,
                90,
                "%"
            )
            keyboardHeightPercent = primary
            keyboardHeightPercentLandscape = secondary
        }

        val keyboardSidePadding: ManagedPreference.PInt
        val keyboardSidePaddingLandscape: ManagedPreference.PInt

        init {
            val (primary, secondary) = twinInt(
                R.string.keyboard_side_padding,
                R.string.portrait,
                "keyboard_side_padding",
                0,
                R.string.landscape,
                "keyboard_side_padding_landscape",
                0,
                0,
                300,
                "dp"
            )
            keyboardSidePadding = primary
            keyboardSidePaddingLandscape = secondary
        }

        val keyboardBottomPadding: ManagedPreference.PInt
        val keyboardBottomPaddingLandscape: ManagedPreference.PInt

        init {
            val (primary, secondary) = twinInt(
                R.string.keyboard_bottom_padding,
                R.string.portrait,
                "keyboard_bottom_padding",
                0,
                R.string.landscape,
                "keyboard_bottom_padding_landscape",
                0,
                0,
                100,
                "dp"
            )
            keyboardBottomPadding = primary
            keyboardBottomPaddingLandscape = secondary
        }

        val candidateFontSize = int(
            R.string.candidate_font_size,
            "candidate_font_size",
            19,
            14,
            26,
            "sp"
        )
        val disableCandidateAutoScale = switch(
            R.string.disable_candidate_auto_scale,
            "disable_candidate_auto_scale",
            true
        )
        val horizontalCandidateStyle = enumList(
            R.string.horizontal_candidate_style,
            "horizontal_candidate_style",
            HorizontalCandidateMode.AutoFillWidth
        ) { !disableCandidateAutoScale.getValue() }
        val candidateEmojiMode = enumList(
            R.string.candidate_emoji_mode,
            "candidate_emoji_mode",
            CandidateEmojiMode.Demoted
        )
        val expandedCandidateStyle = enumList(
            R.string.expanded_candidate_style,
            "expanded_candidate_style",
            ExpandedCandidateStyle.Grid
        )

        val expandedCandidateGridSpanCount: ManagedPreference.PInt
        val expandedCandidateGridSpanCountLandscape: ManagedPreference.PInt

        init {
            val (primary, secondary) = twinInt(
                R.string.expanded_candidate_grid_span_count,
                R.string.portrait,
                "expanded_candidate_grid_span_count_portrait",
                6,
                R.string.landscape,
                "expanded_candidate_grid_span_count_landscape",
                8,
                4,
                12,
            )
            expandedCandidateGridSpanCount = primary
            expandedCandidateGridSpanCountLandscape = secondary
        }

        val panelTransitionAnimation = switch(
            R.string.panel_transition_animation,
            "panel_transition_animation",
            false,
            R.string.panel_transition_animation_summary
        )

    }

    inner class Candidates :
        ManagedPreferenceCategory(R.string.candidates_window, sharedPreferences) {
        val mode = enumList(
            R.string.show_candidates_window,
            "show_candidates_window",
            FloatingCandidatesMode.InputDevice
        )

        val orientation = enumList(
            R.string.candidates_orientation,
            "candidates_window_orientation",
            FloatingCandidatesOrientation.Automatic
        )

        val windowMinWidth = int(
            R.string.candidates_window_min_width,
            "candidates_window_min_width",
            0,
            0,
            640,
            "dp",
            10
        )

        val windowPadding =
            int(R.string.candidates_window_padding, "candidates_window_padding", 4, 0, 32, "dp")

        val fontSize =
            int(R.string.candidates_font_size, "candidates_window_font_size", 20, 4, 64, "sp")

        val windowRadius =
            int(R.string.candidates_window_radius, "candidates_window_radius", 0, 0, 48, "dp")

        val itemPaddingVertical: ManagedPreference.PInt
        val itemPaddingHorizontal: ManagedPreference.PInt

        init {
            val (primary, secondary) = twinInt(
                R.string.candidates_padding,
                R.string.vertical,
                "candidates_item_padding_vertical",
                2,
                R.string.horizontal,
                "candidates_item_padding_horizontal",
                4,
                0,
                64,
                "dp"
            )
            itemPaddingVertical = primary
            itemPaddingHorizontal = secondary
        }
    }

    inner class Clipboard : ManagedPreferenceCategory(R.string.clipboard, sharedPreferences) {
        val clipboardListening = switch(R.string.clipboard_listening, "clipboard_enable", true)
        val clipboardHistoryLimit = int(
            R.string.clipboard_limit,
            "clipboard_limit",
            10,
        ) { clipboardListening.getValue() }
        val clipboardSuggestion = switch(
            R.string.clipboard_suggestion, "clipboard_suggestion", true
        ) { clipboardListening.getValue() }
        val clipboardItemTimeout = int(
            R.string.clipboard_suggestion_timeout,
            "clipboard_item_timeout",
            30,
            -1,
            Int.MAX_VALUE,
            "s"
        ) { clipboardListening.getValue() && clipboardSuggestion.getValue() }
        val clipboardReturnAfterPaste = switch(
            R.string.clipboard_return_after_paste, "clipboard_return_after_paste", false
        ) { clipboardListening.getValue() }
        val clipboardMaskSensitive = switch(
            R.string.clipboard_mask_sensitive, "clipboard_mask_sensitive", true
        ) { clipboardListening.getValue() }
    }

    inner class Symbols : ManagedPreferenceCategory(R.string.emoji_and_symbols, sharedPreferences) {
        val symbolReturnAfterCommit = switch(
            R.string.symbol_return_after_commit,
            "symbol_return_after_commit",
            false
        )

        val t9SideSymbols = ManagedPreference.PStringLike(
            sharedPreferences,
            "t9_side_symbols",
            SidePanelSymbolConfig.DEFAULT_T9_SYMBOLS,
            SidePanelSymbolConfig.ListCodec
        ).apply { register() }

        val numberSideSymbols = ManagedPreference.PStringLike(
            sharedPreferences,
            "number_side_symbols",
            SidePanelSymbolConfig.DEFAULT_NUMBER_SYMBOLS,
            SidePanelSymbolConfig.ListCodec
        ).apply { register() }

        val hideUnsupportedEmojis = switch(
            R.string.hide_unsupported_emojis,
            "hide_unsupported_emojis",
            true
        )

        val defaultEmojiSkinTone = enumList(
            R.string.default_emoji_skin_tone,
            "default_emoji_skin_tone",
            EmojiModifier.SkinTone.Default,
        )
    }

    private val providers = mutableListOf<ManagedPreferenceProvider>()

    fun <T : ManagedPreferenceProvider> registerProvider(
        providerF: (SharedPreferences) -> T
    ): T {
        val provider = providerF(sharedPreferences)
        providers.add(provider)
        return provider
    }

    private fun <T : ManagedPreferenceProvider> T.register() = this.apply {
        registerProvider { this }
    }

    inner class Engine : ManagedPreferenceCategory(R.string.input_engine_settings, sharedPreferences) {
        val shuangpinScheme = enumList(
            R.string.shuangpin_scheme,
            "engine_shuangpin_scheme",
            ShuangpinSchemeOption.Xiaohe
        )
        val traditionalEnabled = switch(
            R.string.opencc_traditional_enabled,
            "engine_traditional_enabled",
            false,
            R.string.opencc_traditional_enabled_summary
        )
        val traditionalVariant = enumList(
            R.string.opencc_traditional_variant,
            "engine_traditional_variant",
            TraditionalVariantOption.S2T
        )
        val simplifiedVariant = enumList(
            R.string.opencc_simplified_variant,
            "engine_simplified_variant",
            SimplifiedVariantOption.Off
        )
        val enablePrediction = switch(R.string.enable_prediction, "engine_enable_prediction", true)
        val enableT9MixedEnglish = switch(R.string.enable_t9_mixed_english, "engine_enable_t9_mixed", true)
        val enableEnglishCompletion = switch(R.string.enable_english_completion, "engine_enable_en_comp", true)
        val enableLearning = switch(R.string.enable_user_learning, "engine_enable_learning", true)

        val fuzzyZZh = switch(R.string.fuzzy_z_zh, "engine_fuzzy_z_zh", false)
        val fuzzyCCh = switch(R.string.fuzzy_c_ch, "engine_fuzzy_c_ch", false)
        val fuzzySSh = switch(R.string.fuzzy_s_sh, "engine_fuzzy_s_sh", false)
        val fuzzyNL = switch(R.string.fuzzy_n_l, "engine_fuzzy_n_l", false)
        val fuzzyFH = switch(R.string.fuzzy_f_h, "engine_fuzzy_f_h", false)
        val fuzzyRL = switch(R.string.fuzzy_r_l, "engine_fuzzy_r_l", false)
        val fuzzyAnAng = switch(R.string.fuzzy_an_ang, "engine_fuzzy_an_ang", false)
        val fuzzyEnEng = switch(R.string.fuzzy_en_eng, "engine_fuzzy_en_eng", false)
        val fuzzyInIng = switch(R.string.fuzzy_in_ing, "engine_fuzzy_in_ing", false)
        val fuzzyIanIang = switch(R.string.fuzzy_ian_iang, "engine_fuzzy_ian_iang", false)
        val fuzzyUanUang = switch(R.string.fuzzy_uan_uang, "engine_fuzzy_uan_uang", false)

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
            return bits
        }
    }

    val internal = Internal().register()
    val engine = Engine().register()
    val keyboard = Keyboard().register()
    val candidates = Candidates().register()
    val clipboard = Clipboard().register()
    val symbols = Symbols().register()
    val advanced = Advanced().register()

    @Keep
    private val onSharedPreferenceChangeListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null) return@OnSharedPreferenceChangeListener
            providers.forEach {
                it.fireChange(key)
            }
        }

    @RequiresApi(Build.VERSION_CODES.N)
    fun syncToDeviceEncryptedStorage() {
        val ctx = appContext.createDeviceProtectedStorageContext()
        val sp = PreferenceManager.getDefaultSharedPreferences(ctx)
        sp.edit {
            listOf(
                internal.verboseLog,
                internal.editorInfoInspector,
                advanced.ignoreSystemCursor,
                advanced.disableAnimation
            ).forEach {
                it.putValueTo(this@edit)
            }
            listOf(
                engine,
                keyboard,
                candidates,
                clipboard
            ).forEach { category ->
                category.managedPreferences.forEach {
                    it.value.putValueTo(this@edit)
                }
            }
        }
    }

    companion object {
        private var instance: AppPrefs? = null

        /**
         * MUST call before use
         */
        fun init(sharedPreferences: SharedPreferences) {
            if (instance != null)
                return
            instance = AppPrefs(sharedPreferences)
            sharedPreferences.registerOnSharedPreferenceChangeListener(getInstance().onSharedPreferenceChangeListener)
        }

        fun getInstance() = instance!!
    }
}