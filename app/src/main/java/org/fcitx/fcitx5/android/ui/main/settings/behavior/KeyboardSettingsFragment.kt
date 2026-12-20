/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.behavior

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.Keep
import androidx.annotation.StringRes
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceScreen
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceFragment
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceProvider
import org.fcitx.fcitx5.android.input.voice.LocalVoiceEngine
import org.fcitx.fcitx5.android.input.voice.VoiceInputEngine
import org.fcitx.fcitx5.android.input.voice.VoiceModelImporter
import org.fcitx.fcitx5.android.input.voice.VoicePermissionActivity
import org.fcitx.fcitx5.android.ui.common.withLoadingDialog
import org.fcitx.fcitx5.android.ui.main.settings.SettingsRoute
import org.fcitx.fcitx5.android.utils.navigateWithAnim
import org.fcitx.fcitx5.android.utils.setup
import org.fcitx.fcitx5.android.utils.toast

class KeyboardSettingsFragment : ManagedPreferenceFragment(AppPrefs.getInstance().keyboard) {

    private var toolbarPref: Preference? = null
    private var voiceStatusPref: Preference? = null
    private var voiceQuickDeployPref: Preference? = null
    private var voiceImportPref: Preference? = null
    private var voiceClearPref: Preference? = null

    private val keyboardPrefs = AppPrefs.getInstance().keyboard

    private lateinit var voiceModelZipLauncher: ActivityResultLauncher<Array<String>>

    @Keep
    private val voicePrefListener = ManagedPreferenceProvider.OnChangeListener { key ->
        if (key == keyboardPrefs.voiceInputEngine.key ||
            key == keyboardPrefs.voiceTwoPassRefine.key ||
            key == keyboardPrefs.voiceHotwordsEnabled.key
        ) {
            if (isAdded) {
                refreshVoicePreferences()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        voiceModelZipLauncher =
            registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri == null) return@registerForActivityResult
                val ctx = requireContext()
                lifecycleScope.withLoadingDialog(ctx) {
                    try {
                        val stream = ctx.contentResolver.openInputStream(uri)
                            ?: throw IllegalStateException("Cannot open selected file")
                        val result = stream.use { VoiceModelImporter.importZip(ctx, it) }
                        val parts = buildList {
                            if (result.importedStreaming) {
                                add(ctx.getString(R.string.voice_import_kind_streaming))
                            }
                            if (result.importedRefine) {
                                add(ctx.getString(R.string.voice_import_kind_refine))
                            }
                        }
                        if (isAdded) {
                            refreshVoicePreferences()
                            ctx.toast(
                                ctx.getString(R.string.voice_import_success, parts.joinToString(" + "))
                            )
                        }
                    } catch (e: Exception) {
                        if (isAdded) {
                            ctx.toast(
                                ctx.getString(
                                    R.string.voice_import_failed,
                                    e.localizedMessage ?: e.javaClass.simpleName
                                )
                            )
                        }
                    }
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
        }.onFailure {
            ctx.toast(it.localizedMessage ?: "Cannot open browser")
        }
    }

    private fun showQuickDeployVoiceDialog() {
        val ctx = context ?: return
        val items = arrayOf(
            ctx.getString(R.string.voice_download_pass1),
            ctx.getString(R.string.voice_download_pass2),
            ctx.getString(R.string.voice_import_downloaded)
        )
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.voice_quick_deploy_title)
            .setMessage(R.string.voice_quick_deploy_body)
            .setPositiveButton(R.string.voice_import_downloaded) { _, _ ->
                launchVoiceZipPicker()
            }
            .setNeutralButton(R.string.voice_download_pass1) { _, _ ->
                openExternalUrl(DEFAULT_VOICE_PASS1_URL)
            }
            .setNegativeButton(R.string.voice_download_pass2) { _, _ ->
                openExternalUrl(DEFAULT_VOICE_PASS2_URL)
            }
            .show()
    }

    private var voiceRefreshJob: kotlinx.coroutines.Job? = null

    private fun applyVoiceInventoryUi(
        ctx: android.content.Context,
        inv: org.fcitx.fcitx5.android.input.voice.VoiceModelInventory?
    ) {
        val enabledInBuild = BuildConfig.VOICE_FEATURE_ENABLED
        val isLocal = enabledInBuild && keyboardPrefs.voiceInputEngine.getValue() == VoiceInputEngine.LocalOffline
        voiceStatusPref?.isVisible = enabledInBuild
        voiceStatusPref?.summary = LocalVoiceEngine.formatDetailedStatus(ctx, inv)
        voiceQuickDeployPref?.isVisible = isLocal
        voiceImportPref?.isVisible = isLocal
        voiceClearPref?.isVisible = isLocal && (inv?.hasAnyModel == true)
    }

    private fun refreshVoicePreferences() {
        val ctx = context ?: return
        applyVoiceInventoryUi(ctx, LocalVoiceEngine.cachedModels())
        voiceRefreshJob?.cancel()
        voiceRefreshJob = lifecycleScope.launch {
            val inv = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                LocalVoiceEngine.inspectModels(ctx)
            }
            if (isAdded) {
                context?.let { applyVoiceInventoryUi(it, inv) }
            }
        }
    }

    private fun buildToolbarSummary(): String {
        val ctx = requireContext()
        val items = keyboardPrefs.toolbarItems.getValue()
        return when {
            items.isEmpty() -> ctx.getString(R.string.toolbar_customization_empty)
            items.size <= 4 -> items.joinToString(" · ") { it.displayLabel(ctx) }
            else -> items.take(4).joinToString(" · ") { it.displayLabel(ctx) } + " · +${items.size - 4}"
        }
    }

    override fun onPreferenceUiCreated(screen: PreferenceScreen) {
        val ctx = screen.context
        val kb = keyboardPrefs

        // Detach all flat preferences into a key map so we can regroup them into clear categories
        val byKey = LinkedHashMap<String, Preference>()
        for (i in 0 until screen.preferenceCount) {
            val p = screen.getPreference(i)
            val k = p.key ?: "anon_$i"
            byKey[k] = p
        }
        screen.removeAll()

        val tbPref = Preference(ctx).apply {
            key = TOOLBAR_PREF_KEY
            isIconSpaceReserved = false
            isSingleLineTitle = false
            setup(
                title = ctx.getString(R.string.toolbar_customization),
                summary = buildToolbarSummary(),
                onClick = { navigateWithAnim(SettingsRoute.Toolbar) }
            )
        }
        toolbarPref = tbPref
        byKey[TOOLBAR_PREF_KEY] = tbPref

        val vStatusPref = Preference(ctx).apply {
            key = VOICE_STATUS_KEY
            isIconSpaceReserved = false
            isSingleLineTitle = false
            setup(
                title = ctx.getString(R.string.voice_model_status_title),
                summary = LocalVoiceEngine.formatDetailedStatus(ctx, LocalVoiceEngine.cachedModels()),
                onClick = {
                    if (kb.voiceInputEngine.getValue() == VoiceInputEngine.LocalOffline) {
                        val hasPerm = LocalVoiceEngine.hasRecordPermission(ctx)
                        if (!hasPerm) {
                            VoicePermissionActivity.launch(ctx)
                        } else {
                            lifecycleScope.launch {
                                val inv = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    LocalVoiceEngine.inspectModels(ctx)
                                }
                                if (isAdded) {
                                    context?.let { applyVoiceInventoryUi(it, inv) }
                                    if (!inv.hasAnyModel) {
                                        launchVoiceZipPicker()
                                    }
                                }
                            }
                        }
                    }
                }
            )
        }
        voiceStatusPref = vStatusPref
        byKey[VOICE_STATUS_KEY] = vStatusPref

        val vQuickDeployPref = Preference(ctx).apply {
            key = VOICE_QUICK_DEPLOY_KEY
            isIconSpaceReserved = false
            isSingleLineTitle = false
            setup(
                title = ctx.getString(R.string.voice_quick_deploy_title),
                summary = ctx.getString(R.string.voice_quick_deploy_summary),
                onClick = { showQuickDeployVoiceDialog() }
            )
        }
        voiceQuickDeployPref = vQuickDeployPref
        byKey[VOICE_QUICK_DEPLOY_KEY] = vQuickDeployPref

        val vImportPref = Preference(ctx).apply {
            key = VOICE_IMPORT_KEY
            isIconSpaceReserved = false
            isSingleLineTitle = false
            setup(
                title = ctx.getString(R.string.voice_import_model_title),
                summary = ctx.getString(R.string.voice_import_model_summary),
                onClick = { launchVoiceZipPicker() }
            )
        }
        voiceImportPref = vImportPref
        byKey[VOICE_IMPORT_KEY] = vImportPref

        val vClearPref = Preference(ctx).apply {
            key = VOICE_CLEAR_KEY
            isIconSpaceReserved = false
            isSingleLineTitle = false
            setup(
                title = ctx.getString(R.string.voice_clear_models_title),
                onClick = {
                    val rootPath = org.fcitx.fcitx5.android.input.voice.VoiceModelLocator
                        .primaryAsrDir(ctx).absolutePath
                    MaterialAlertDialogBuilder(ctx)
                        .setTitle(R.string.voice_clear_models_title)
                        .setMessage(ctx.getString(R.string.voice_clear_models_confirm, rootPath))
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.delete) { _, _ ->
                            lifecycleScope.launch {
                                VoiceModelImporter.clearAllModels(ctx)
                                if (isAdded) {
                                    refreshVoicePreferences()
                                    ctx.toast(R.string.voice_clear_models_done)
                                }
                            }
                        }
                        .show()
                }
            )
        }
        voiceClearPref = vClearPref
        byKey[VOICE_CLEAR_KEY] = vClearPref

        fun addGroup(@StringRes titleRes: Int, keys: List<String>) {
            val picked = keys.mapNotNull { byKey.remove(it) }
            if (picked.isEmpty()) return
            val cat = PreferenceCategory(ctx).apply {
                setTitle(titleRes)
                isIconSpaceReserved = false
            }
            screen.addPreference(cat)
            picked.forEachIndexed { idx, pref ->
                pref.order = idx
                cat.addPreference(pref)
            }
        }

        addGroup(
            R.string.settings_cat_keyboard_layout,
            listOf(
                kb.chineseLayoutMode.key,
                kb.t9LongPressComposingBehavior.key,
                kb.spaceKeyLongPressBehavior.key,
                kb.spaceSwipeMoveCursor.key,
                kb.longPressDelay.key,
                kb.showLangSwitchKey.key,
                kb.langSwitchKeyBehavior.key,
                kb.focusChangeResetKeyboard.key
            )
        )

        addGroup(
            R.string.settings_cat_26key_only,
            listOf(
                kb.swipeSymbolDirection.key,
                kb.expandKeypressArea.key,
                kb.popupOnKeyPress.key,
                kb.keepLettersUppercase.key
            )
        )

        addGroup(
            R.string.settings_cat_candidates,
            listOf(
                kb.candidateFontSize.key,
                kb.candidateEmojiMode.key,
                kb.disableCandidateAutoScale.key,
                kb.horizontalCandidateStyle.key,
                kb.expandedCandidateStyle.key,
                kb.expandedCandidateGridSpanCount.key,
                kb.panelTransitionAnimation.key
            )
        )

        if (BuildConfig.VOICE_FEATURE_ENABLED) {
            addGroup(
                R.string.settings_cat_voice,
                listOf(
                    kb.voiceInputEngine.key,
                    kb.voiceTwoPassRefine.key,
                    kb.voiceHotwordsEnabled.key,
                    kb.voiceIdleUnloadMinutes.key,
                    VOICE_STATUS_KEY,
                    VOICE_QUICK_DEPLOY_KEY,
                    VOICE_IMPORT_KEY,
                    VOICE_CLEAR_KEY,
                    kb.preferredVoiceInput.key
                )
            )
        } else {
            // Lite flavor: hide bundled offline ASR controls and only expose system voice IME selector
            listOf(
                kb.voiceInputEngine.key,
                kb.voiceTwoPassRefine.key,
                kb.voiceHotwordsEnabled.key,
                kb.voiceIdleUnloadMinutes.key,
                VOICE_STATUS_KEY,
                VOICE_QUICK_DEPLOY_KEY,
                VOICE_IMPORT_KEY,
                VOICE_CLEAR_KEY
            ).forEach { byKey.remove(it) }
            addGroup(R.string.settings_cat_voice, listOf(kb.preferredVoiceInput.key))
        }

        addGroup(
            R.string.settings_cat_toolbar_size,
            listOf(
                TOOLBAR_PREF_KEY,
                kb.expandToolbarByDefault.key,
                kb.toolbarNumRowOnPassword.key,
                kb.showVoiceInputButton.key,
                kb.inlineSuggestions.key,
                kb.keyboardHeightPercent.key,
                kb.keyboardSidePadding.key,
                kb.keyboardBottomPadding.key
            )
        )

        addGroup(
            R.string.settings_cat_feedback,
            listOf(
                kb.hapticOnKeyPress.key,
                kb.hapticOnKeyUp.key,
                kb.hapticOnRepeat.key,
                kb.buttonPressVibrationMilliseconds.key,
                kb.buttonPressVibrationAmplitude.key,
                kb.soundOnKeyPress.key,
                kb.soundOnKeyPressVolume.key
            )
        )

        // Safety catch-all: ensure any newly added preference is still displayed
        if (byKey.isNotEmpty()) {
            val rest = PreferenceCategory(ctx).apply {
                setTitle(R.string.settings_cat_other)
                isIconSpaceReserved = false
            }
            screen.addPreference(rest)
            byKey.values.forEachIndexed { idx, pref ->
                pref.order = idx
                rest.addPreference(pref)
            }
        }

        refreshVoicePreferences()
        keyboardPrefs.registerOnChangeListener(voicePrefListener)
    }

    override fun onResume() {
        super.onResume()
        toolbarPref?.summary = buildToolbarSummary()
        refreshVoicePreferences()
    }

    override fun onDestroyView() {
        voiceRefreshJob?.cancel()
        voiceRefreshJob = null
        keyboardPrefs.unregisterOnChangeListener(voicePrefListener)
        toolbarPref = null
        voiceStatusPref = null
        voiceQuickDeployPref = null
        voiceImportPref = null
        voiceClearPref = null
        super.onDestroyView()
    }

    companion object {
        private const val TOOLBAR_PREF_KEY = "toolbar_customization"
        private const val VOICE_STATUS_KEY = "voice_model_status"
        private const val VOICE_QUICK_DEPLOY_KEY = "voice_model_quick_deploy"
        private const val VOICE_IMPORT_KEY = "voice_model_import"
        private const val VOICE_CLEAR_KEY = "voice_model_clear"
        private const val DEFAULT_VOICE_PASS1_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models"
        private const val DEFAULT_VOICE_PASS2_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17.tar.bz2"
    }
}
