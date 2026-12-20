/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.behavior

import android.content.Intent
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceScreen
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.clipboard.CommonPhrase
import org.fcitx.fcitx5.android.data.clipboard.CommonPhraseManager
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceFragment
import org.fcitx.fcitx5.android.ui.main.ClipboardEditActivity

class ClipboardSettingsFragment : ManagedPreferenceFragment(AppPrefs.getInstance().clipboard) {

    private var commonPhrasesPref: Preference? = null

    override fun onPreferenceUiCreated(screen: PreferenceScreen) {
        val ctx = screen.context
        val cat = PreferenceCategory(ctx).apply {
            setTitle(R.string.common_phrases)
            isIconSpaceReserved = false
        }
        val pref = Preference(ctx).apply {
            key = COMMON_PHRASES_KEY
            isIconSpaceReserved = false
            isSingleLineTitle = false
            setTitle(R.string.settings_manage_common_phrases)
            summary = ctx.getString(
                R.string.settings_manage_common_phrases_summary,
                CommonPhraseManager.phrases.value.size
            )
            setOnPreferenceClickListener {
                showCommonPhrasesDialog()
                true
            }
        }
        commonPhrasesPref = pref
        screen.addPreference(cat)
        cat.addPreference(pref)
    }

    override fun onResume() {
        super.onResume()
        refreshCommonPhrasesSummary()
    }

    override fun onDestroyView() {
        commonPhrasesPref = null
        super.onDestroyView()
    }

    private fun refreshCommonPhrasesSummary() {
        val ctx = context ?: return
        lifecycleScope.launch {
            CommonPhraseManager.reload()
            val count = CommonPhraseManager.phrases.value.size
            commonPhrasesPref?.summary =
                ctx.getString(R.string.settings_manage_common_phrases_summary, count)
        }
    }

    private fun showCommonPhrasesDialog() {
        val ctx = requireContext()
        val phrases = CommonPhraseManager.phrases.value
        val builder = MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.common_phrases)
            .setPositiveButton(R.string.add_common_phrase) { _, _ ->
                startActivity(
                    Intent(ctx, ClipboardEditActivity::class.java).apply {
                        putExtra(ClipboardEditActivity.MODE, ClipboardEditActivity.MODE_PHRASE_ADD)
                    }
                )
            }
            .setNegativeButton(android.R.string.cancel, null)

        if (phrases.isEmpty()) {
            builder.setMessage(R.string.common_phrase_empty_hint)
        } else {
            val labels = phrases.map { p ->
                p.text.replace('\n', ' ').let { if (it.length > 48) it.take(48) + "…" else it }
            }.toTypedArray()
            builder.setItems(labels) { _, which ->
                val picked = phrases.getOrNull(which) ?: return@setItems
                showPhraseActionsDialog(picked)
            }
        }
        builder.show()
    }

    private fun showPhraseActionsDialog(phrase: CommonPhrase) {
        val ctx = requireContext()
        val actions = arrayOf(
            ctx.getString(R.string.edit),
            ctx.getString(R.string.delete)
        )
        MaterialAlertDialogBuilder(ctx)
            .setTitle(phrase.text.take(40))
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> startActivity(
                        Intent(ctx, ClipboardEditActivity::class.java).apply {
                            putExtra(ClipboardEditActivity.MODE, ClipboardEditActivity.MODE_PHRASE_EDIT)
                            putExtra(ClipboardEditActivity.PHRASE_ID, phrase.id)
                        }
                    )
                    1 -> {
                        MaterialAlertDialogBuilder(ctx)
                            .setTitle(R.string.confirm_delete_title)
                            .setMessage(ctx.getString(R.string.confirm_delete_single_msg, phrase.text.take(40)))
                            .setNegativeButton(android.R.string.cancel, null)
                            .setPositiveButton(R.string.delete) { _, _ ->
                                lifecycleScope.launch {
                                    CommonPhraseManager.delete(phrase.id)
                                    refreshCommonPhrasesSummary()
                                }
                            }
                            .show()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    companion object {
        private const val COMMON_PHRASES_KEY = "manage_common_phrases"
    }
}
