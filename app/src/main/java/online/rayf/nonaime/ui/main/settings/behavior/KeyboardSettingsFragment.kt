/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.ui.main.settings.behavior

import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.rayf.nonaime.R
import online.rayf.nonaime.data.InputFeedbacks.InputFeedbackMode
import online.rayf.nonaime.data.prefs.NonaPrefs
import online.rayf.nonaime.input.bar.ToolbarItem
import online.rayf.nonaime.input.candidates.CandidateEmojiMode
import online.rayf.nonaime.input.keyboard.ChineseLayoutMode
import online.rayf.nonaime.input.keyboard.SpaceLongPressBehavior
import online.rayf.nonaime.input.keyboard.T9LongPressComposingBehavior
import online.rayf.nonaime.input.voice.LocalVoiceEngine
import online.rayf.nonaime.input.voice.VoiceInputEngine
import online.rayf.nonaime.input.voice.VoiceModelImporter
import online.rayf.nonaime.input.voice.VoiceModelInventory
import online.rayf.nonaime.input.voice.VoiceModelLocator
import online.rayf.nonaime.input.voice.VoicePermissionActivity
import online.rayf.nonaime.ui.common.SettingsScreenFragment
import online.rayf.nonaime.ui.common.withLoadingDialog
import online.rayf.nonaime.ui.main.settings.SettingsRoute
import online.rayf.nonaime.utils.InputMethodUtil
import online.rayf.nonaime.utils.dp
import online.rayf.nonaime.utils.navigateWithAnim
import online.rayf.nonaime.utils.toast
import online.rayf.nonaime.utils.vibrator

class KeyboardSettingsFragment : SettingsScreenFragment() {

    private var voiceInventory: VoiceModelInventory? = null
    private var voiceRefreshJob: Job? = null
    private lateinit var voiceModelZipLauncher: ActivityResultLauncher<Array<String>>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        voiceModelZipLauncher =
            registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
                if (uris.isEmpty()) return@registerForActivityResult
                val ctx = requireContext()
                lifecycleScope.withLoadingDialog(ctx) {
                    try {
                        var importedStreaming = false
                        var importedRefine = false
                        for (uri in uris) {
                            val stream = ctx.contentResolver.openInputStream(uri)
                                ?: throw IllegalStateException("Cannot open selected file")
                            val result = stream.use { VoiceModelImporter.importZip(ctx, it) }
                            if (result.importedStreaming) importedStreaming = true
                            if (result.importedRefine) importedRefine = true
                        }
                        val parts = buildList {
                            if (importedStreaming) add(ctx.getString(R.string.voice_import_kind_streaming))
                            if (importedRefine) add(ctx.getString(R.string.voice_import_kind_refine))
                        }
                        if (isAdded) {
                            refreshVoiceInventoryAsync()
                            ctx.toast(ctx.getString(R.string.voice_import_success, parts.joinToString(" + ")))
                        }
                    } catch (e: Exception) {
                        if (isAdded) {
                            ctx.toast(ctx.getString(R.string.voice_import_failed, e.localizedMessage ?: e.javaClass.simpleName))
                        }
                    }
                }
            }
    }

    override fun onResume() {
        voiceInventory = LocalVoiceEngine.cachedModels()
        super.onResume()
        refreshVoiceInventoryAsync()
    }

    override fun onDestroyView() {
        voiceRefreshJob?.cancel()
        voiceRefreshJob = null
        super.onDestroyView()
    }

    private fun refreshVoiceInventoryAsync() {
        val ctx = context ?: return
        voiceRefreshJob?.cancel()
        voiceRefreshJob = lifecycleScope.launch {
            val inv = withContext(Dispatchers.IO) { LocalVoiceEngine.inspectModels(ctx) }
            if (isAdded && view != null) {
                voiceInventory = inv
                refreshScreen()
            }
        }
    }

    private fun launchVoiceZipPicker() {
        voiceModelZipLauncher.launch(
            arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream", "*/*")
        )
    }

    private fun openExternalUrl(url: String) {
        val ctx = context ?: return
        runCatching {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure { ctx.toast(it) }
    }

    private fun showQuickDeployVoiceDialog() {
        val ctx = context ?: return
        val inv = voiceInventory ?: LocalVoiceEngine.cachedModels()
        val pass1State = ctx.getString(
            if (inv?.streaming != null) R.string.voice_model_state_installed
            else R.string.voice_model_state_not_installed
        )
        val pass2State = ctx.getString(
            if (inv?.refine != null) R.string.voice_model_state_installed
            else R.string.voice_model_state_not_installed
        )

        val onSurface = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorOnSurface, 0xFF1F1F1F.toInt())
        val onSurfaceVar = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF666666.toInt())
        val primary = MaterialColors.getColor(ctx, androidx.appcompat.R.attr.colorPrimary, 0xFF1A73E8.toInt())

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(20), ctx.dp(12), ctx.dp(20), ctx.dp(4))
        }
        val intro = TextView(ctx).apply {
            text = ctx.getString(R.string.voice_quick_deploy_body)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(onSurfaceVar)
            setLineSpacing(ctx.dp(2).toFloat(), 1f)
            setPadding(ctx.dp(4), 0, ctx.dp(4), ctx.dp(12))
        }
        container.addView(intro)

        var dialog: androidx.appcompat.app.AlertDialog? = null
        fun addActionRow(title: String, subtitle: String, emphasizeTitle: Boolean = false, onClick: () -> Unit) {
            val outValue = TypedValue()
            ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(outValue.resourceId)
                isClickable = true
                isFocusable = true
                setPadding(ctx.dp(8), ctx.dp(11), ctx.dp(8), ctx.dp(11))
                setOnClickListener {
                    dialog?.dismiss()
                    onClick()
                }
            }
            val titleTv = TextView(ctx).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (emphasizeTitle) primary else onSurface)
            }
            val subTv = TextView(ctx).apply {
                text = subtitle
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(onSurfaceVar)
                setPadding(0, ctx.dp(2), 0, 0)
            }
            row.addView(titleTv)
            row.addView(subTv)
            container.addView(
                row,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }

        addActionRow(
            title = ctx.getString(R.string.voice_download_pass1),
            subtitle = ctx.getString(R.string.voice_download_pass1_sub, pass1State),
            onClick = { openExternalUrl(DEFAULT_VOICE_PASS1_URL) }
        )
        addActionRow(
            title = ctx.getString(R.string.voice_download_pass2),
            subtitle = ctx.getString(R.string.voice_download_pass2_sub, pass2State),
            onClick = { openExternalUrl(DEFAULT_VOICE_PASS2_URL) }
        )
        addActionRow(
            title = ctx.getString(R.string.voice_import_downloaded),
            subtitle = ctx.getString(R.string.voice_import_downloaded_sub),
            emphasizeTitle = true,
            onClick = { launchVoiceZipPicker() }
        )

        dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.voice_quick_deploy_title)
            .setView(container)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun SettingsBuilder.buildScreen() {
        val kb = NonaPrefs.getInstance().keyboard

        // Layout & Input
        section(R.string.settings_cat_keyboard_layout)
        val shuangpinEnabled = NonaPrefs.getInstance().engine.enableShuangpin.getValue()
        val layoutOptions = if (shuangpinEnabled) {
            ChineseLayoutMode.entries
        } else {
            listOf(ChineseLayoutMode.T9, ChineseLayoutMode.Qwerty)
        }
        enumChoice(R.string.chinese_layout_mode, kb.chineseLayoutMode, layoutOptions)
        enumChoice(R.string.t9_long_press_composing_behavior, kb.t9LongPressComposingBehavior, T9LongPressComposingBehavior.entries)
        enumChoice(R.string.space_long_press_behavior, kb.spaceKeyLongPressBehavior, SpaceLongPressBehavior.entries)
        switch(R.string.space_swipe_move_cursor, kb.spaceSwipeMoveCursor)
        switch(R.string.keyboard_flick_up_secondary, kb.flickUpSecondary, R.string.keyboard_flick_up_secondary_summary)
        switch(R.string.keyboard_key_popup_preview, kb.keyPopupPreview, R.string.keyboard_key_popup_preview_summary)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            switch(R.string.keyboard_inline_suggestions, kb.inlineSuggestions, R.string.keyboard_inline_suggestions_summary)
        }
        slider(R.string.keyboard_long_press_delay, kb.longPressDelay)
        switch(R.string.keep_keyboard_letters_uppercase, kb.keepLettersUppercase)
        switch(R.string.reset_keyboard_on_focus_change, kb.focusChangeResetKeyboard)

        // Candidates
        section(R.string.settings_cat_candidates)
        slider(R.string.candidate_font_size, kb.candidateFontSize)
        switch(R.string.candidate_highlight_first, kb.candidateHighlightFirst, R.string.candidate_highlight_first_summary)
        switch(R.string.candidate_bold_first, kb.candidateBoldFirst, R.string.candidate_bold_first_summary)
        enumChoice(R.string.candidate_emoji_mode, kb.candidateEmojiMode, CandidateEmojiMode.entries)

        // Voice Input
        section(R.string.settings_cat_voice)
        val inv = voiceInventory ?: LocalVoiceEngine.cachedModels()
        val isLocalVoice = kb.voiceInputEngine.getValue() == VoiceInputEngine.LocalOffline
        enumChoice(R.string.voice_input_engine, kb.voiceInputEngine, VoiceInputEngine.entries)
        if (isLocalVoice) {
            switch(R.string.voice_two_pass_refine, kb.voiceTwoPassRefine)
            switch(R.string.voice_hotwords_enabled, kb.voiceHotwordsEnabled, R.string.voice_hotwords_enabled_summary)
            slider(R.string.voice_idle_unload_minutes, kb.voiceIdleUnloadMinutes)
        }
        action(
            R.string.voice_model_status_title,
            summaryText = LocalVoiceEngine.formatDetailedStatus(context, inv)
        ) {
            if (kb.voiceInputEngine.getValue() == VoiceInputEngine.LocalOffline) {
                if (!LocalVoiceEngine.hasRecordPermission(context)) {
                    VoicePermissionActivity.launch(context)
                } else {
                    lifecycleScope.launch {
                        val fresh = withContext(Dispatchers.IO) { LocalVoiceEngine.inspectModels(context) }
                        if (isAdded) {
                            voiceInventory = fresh
                            refreshScreen()
                            if (!fresh.hasAnyModel) launchVoiceZipPicker()
                        }
                    }
                }
            }
        }
        if (isLocalVoice) {
            action(R.string.voice_quick_deploy_title, summaryRes = R.string.voice_quick_deploy_summary) {
                showQuickDeployVoiceDialog()
            }
            action(R.string.voice_import_model_title, summaryRes = R.string.voice_import_model_summary) {
                launchVoiceZipPicker()
            }
            if (inv?.hasAnyModel == true) {
                action(R.string.voice_clear_models_title) {
                    val rootPath = VoiceModelLocator.primaryAsrDir(context).absolutePath
                    MaterialAlertDialogBuilder(context)
                        .setTitle(R.string.voice_clear_models_title)
                        .setMessage(context.getString(R.string.voice_clear_models_confirm, rootPath))
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.delete) { _, _ ->
                            lifecycleScope.launch {
                                VoiceModelImporter.clearAllModels(context)
                                if (isAdded) {
                                    refreshVoiceInventoryAsync()
                                    context.toast(R.string.voice_clear_models_done)
                                }
                            }
                        }
                        .show()
                }
            }
        }
        val showSystemVoicePicker = kb.voiceInputEngine.getValue() == VoiceInputEngine.SystemVoiceIme && (
            ToolbarItem.BuiltinItem(ToolbarItem.Builtin.VoiceInput) in kb.toolbarItems.getValue() ||
                kb.spaceKeyLongPressBehavior.getValue() == SpaceLongPressBehavior.VoiceInput
            )
        if (showSystemVoicePicker) {
            val pm = context.packageManager
            val voiceMethods = InputMethodUtil.listVoiceInputMethods()
            val ids = listOf("") + voiceMethods.map { it.first.id }
            val labels = listOf(context.getString(R.string.system_default)) + voiceMethods.map { (info, subtype) ->
                val appLabel = info.loadLabel(pm).toString()
                val subLabel = subtype.getDisplayName(context, info.packageName, info.serviceInfo?.applicationInfo).toString()
                if (subLabel.isNotBlank() && subLabel != appLabel) "$appLabel ($subLabel)" else appLabel
            }
            val currentId = kb.preferredVoiceInput.getValue()
            val selectedIdx = ids.indexOf(currentId).coerceAtLeast(0)
            choice(R.string.preferred_voice_input, labels[selectedIdx], labels, selectedIdx) { picked ->
                kb.preferredVoiceInput.setValue(ids[picked])
            }
        }

        // Toolbar & Size
        section(R.string.settings_cat_toolbar_size)
        val tbItems = kb.toolbarItems.getValue()
        val tbSummary = when {
            tbItems.isEmpty() -> context.getString(R.string.toolbar_customization_empty)
            tbItems.size <= 4 -> tbItems.joinToString(" · ") { it.displayLabel(context) }
            else -> tbItems.take(4).joinToString(" · ") { it.displayLabel(context) } + " · +${tbItems.size - 4}"
        }
        action(R.string.toolbar_customization, summaryText = tbSummary) {
            navigateWithAnim(SettingsRoute.Toolbar)
        }
        twinSlider(
            R.string.keyboard_height,
            R.string.portrait, kb.keyboardHeightPercent,
            R.string.landscape, kb.keyboardHeightPercentLandscape
        )
        twinSlider(
            R.string.keyboard_side_padding,
            R.string.portrait, kb.keyboardSidePadding,
            R.string.landscape, kb.keyboardSidePaddingLandscape
        )
        twinSlider(
            R.string.keyboard_bottom_padding,
            R.string.portrait, kb.keyboardBottomPadding,
            R.string.landscape, kb.keyboardBottomPaddingLandscape
        )

        // Feedback
        section(R.string.settings_cat_feedback)
        val hapticEnabled = kb.hapticOnKeyPress.getValue() != InputFeedbackMode.Disabled
        enumChoice(R.string.button_haptic_feedback, kb.hapticOnKeyPress, InputFeedbackMode.entries)
        if (hapticEnabled) {
            switch(R.string.button_up_haptic_feedback, kb.hapticOnKeyUp)
            switch(R.string.haptic_on_repeat, kb.hapticOnRepeat)
            twinSlider(
                R.string.button_vibration_milliseconds,
                R.string.button_press, kb.buttonPressVibrationMilliseconds,
                R.string.button_long_press, kb.buttonLongPressVibrationMilliseconds,
                defaultLabelRes = R.string.system_default
            )
            val hasCustomDur = kb.buttonPressVibrationMilliseconds.getValue() != 0 ||
                kb.buttonLongPressVibrationMilliseconds.getValue() != 0
            val hasAmp = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                runCatching { context.vibrator.hasAmplitudeControl() }.getOrDefault(false)
            if (hasCustomDur && hasAmp) {
                twinSlider(
                    R.string.button_vibration_amplitude,
                    R.string.button_press, kb.buttonPressVibrationAmplitude,
                    R.string.button_long_press, kb.buttonLongPressVibrationAmplitude,
                    defaultLabelRes = R.string.system_default
                )
            }
        }
        enumChoice(R.string.button_sound, kb.soundOnKeyPress, InputFeedbackMode.entries)
        if (kb.soundOnKeyPress.getValue() != InputFeedbackMode.Disabled) {
            slider(R.string.button_sound_volume, kb.soundOnKeyPressVolume, defaultLabelRes = R.string.system_default)
        }
    }

    companion object {
        private const val DEFAULT_VOICE_PASS1_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-streaming-zipformer-zh-int8-2025-06-30.tar.bz2"
        private const val DEFAULT_VOICE_PASS2_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17.tar.bz2"
    }
}
