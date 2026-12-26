/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Nona IME Contributors
 */
package online.rayf.nonaime.ui.main.settings.behavior

import com.google.android.material.dialog.MaterialAlertDialogBuilder
import online.rayf.nonaime.R
import online.rayf.nonaime.data.prefs.NonaPrefs
import online.rayf.nonaime.engine.ShuangpinSchemeOption
import online.rayf.nonaime.engine.SimplifiedVariantOption
import online.rayf.nonaime.engine.TraditionalVariantOption
import online.rayf.nonaime.input.keyboard.ChineseLayoutMode
import online.rayf.nonaime.input.keyboard.TouchDriftStore
import online.rayf.nonaime.ui.common.SettingsScreenFragment

class EngineSettingsFragment : SettingsScreenFragment() {

    override fun SettingsBuilder.buildScreen() {
        val prefs = NonaPrefs.getInstance()
        val eng = prefs.engine

        section(R.string.engine_group_general)
        switch(R.string.enable_shuangpin, eng.enableShuangpin, R.string.enable_shuangpin_summary) { enabled ->
            if (!enabled && prefs.keyboard.chineseLayoutMode.getValue() == ChineseLayoutMode.Shuangpin) {
                prefs.keyboard.chineseLayoutMode.setValue(ChineseLayoutMode.T9)
            }
        }
        if (eng.enableShuangpin.getValue()) {
            enumChoice(R.string.shuangpin_scheme, eng.shuangpinScheme, ShuangpinSchemeOption.entries)
        }
        switch(R.string.opencc_traditional_enabled, eng.traditionalEnabled, R.string.opencc_traditional_enabled_summary)
        if (eng.traditionalEnabled.getValue()) {
            enumChoice(R.string.opencc_traditional_variant, eng.traditionalVariant, TraditionalVariantOption.entries)
        } else {
            enumChoice(R.string.opencc_simplified_variant, eng.simplifiedVariant, SimplifiedVariantOption.entries)
        }
        switch(R.string.enable_prediction, eng.enablePrediction)
        switch(R.string.enable_t9_mixed_english, eng.enableT9MixedEnglish)
        switch(R.string.enable_english_completion, eng.enableEnglishCompletion, R.string.enable_english_completion_summary)
        if (eng.enableEnglishCompletion.getValue()) {
            switch(R.string.enable_english_autocorrect, eng.enableEnglishAutoCorrect, R.string.enable_english_autocorrect_summary)
        }
        switch(R.string.enable_english_autocaps, eng.enableEnglishAutoCaps, R.string.enable_english_autocaps_summary)
        switch(R.string.enable_double_space_period, eng.enableDoubleSpacePeriod, R.string.enable_double_space_period_summary)
        switch(R.string.enable_smart_punctuation, eng.enableSmartPunctuation, R.string.enable_smart_punctuation_summary)
        switch(R.string.enable_dynamic_datetime, eng.enableDynamicDateTime, R.string.enable_dynamic_datetime_summary)
        switch(R.string.enable_user_learning, eng.enableLearning)
        switch(R.string.enable_touch_drift_correction, eng.touchDriftCorrection, R.string.enable_touch_drift_correction_summary)
        TouchDriftStore.ensureLoaded(context)
        val driftStats = TouchDriftStore.model.stats()
        val driftSummary = if (driftStats.totalSamples > 0) {
            context.getString(
                R.string.reset_touch_drift_memory_summary_fmt,
                driftStats.totalSamples,
                driftStats.learnedKeys
            )
        } else {
            context.getString(R.string.reset_touch_drift_memory_summary_empty)
        }
        action(
            titleRes = R.string.reset_touch_drift_memory,
            summaryText = driftSummary,
            enabled = driftStats.totalSamples > 0
        ) {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.reset_touch_drift_memory)
                .setMessage(R.string.reset_touch_drift_memory_confirm)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    TouchDriftStore.clearAndPersist(requireContext())
                    refreshScreen()
                }
                .show()
        }
        switch(R.string.enable_neural_rescore, eng.enableNeuralRescore, R.string.enable_neural_rescore_summary)

        section(R.string.fuzzy_pinyin_category)
        switch(R.string.fuzzy_z_zh, eng.fuzzyZZh)
        switch(R.string.fuzzy_c_ch, eng.fuzzyCCh)
        switch(R.string.fuzzy_s_sh, eng.fuzzySSh)
        switch(R.string.fuzzy_n_l, eng.fuzzyNL)
        switch(R.string.fuzzy_f_h, eng.fuzzyFH)
        switch(R.string.fuzzy_r_l, eng.fuzzyRL)
        switch(R.string.fuzzy_an_ang, eng.fuzzyAnAng)
        switch(R.string.fuzzy_en_eng, eng.fuzzyEnEng)
        switch(R.string.fuzzy_in_ing, eng.fuzzyInIng)
        switch(R.string.fuzzy_ian_iang, eng.fuzzyIanIang)
        switch(R.string.fuzzy_uan_uang, eng.fuzzyUanUang)
        switch(R.string.fuzzy_u_ou, eng.fuzzyUOu)
        switch(R.string.fuzzy_ve_ue, eng.fuzzyVeUe)
        switch(R.string.fuzzy_v_u, eng.fuzzyVU)
    }
}
