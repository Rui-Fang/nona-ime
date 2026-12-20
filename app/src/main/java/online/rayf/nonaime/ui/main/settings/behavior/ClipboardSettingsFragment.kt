/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.ui.main.settings.behavior

import android.content.Intent
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import online.rayf.nonaime.R
import online.rayf.nonaime.data.clipboard.CommonPhrase
import online.rayf.nonaime.data.clipboard.CommonPhraseManager
import online.rayf.nonaime.data.prefs.NonaPrefs
import online.rayf.nonaime.ui.common.SettingsScreenFragment
import online.rayf.nonaime.ui.main.ClipboardEditActivity

class ClipboardSettingsFragment : SettingsScreenFragment() {

    override fun onResume() {
        super.onResume()
        lifecycleScope.launch {
            CommonPhraseManager.reload()
            if (isAdded) refreshScreen()
        }
    }

    override fun SettingsBuilder.buildScreen() {
        val clip = NonaPrefs.getInstance().clipboard
        val listening = clip.clipboardListening.getValue()

        section(R.string.clipboard)
        switch(R.string.clipboard_listening, clip.clipboardListening)
        if (listening) {
            intInput(R.string.clipboard_limit, clip.clipboardHistoryLimit, min = 0, max = 500)
            switch(R.string.clipboard_suggestion, clip.clipboardSuggestion)
            if (clip.clipboardSuggestion.getValue()) {
                intInput(R.string.clipboard_suggestion_timeout, clip.clipboardItemTimeout, min = -1, max = Int.MAX_VALUE, unit = "s")
            }
            switch(R.string.clipboard_return_after_paste, clip.clipboardReturnAfterPaste)
            switch(R.string.clipboard_mask_sensitive, clip.clipboardMaskSensitive)
        }

        section(R.string.common_phrases)
        action(
            R.string.settings_manage_common_phrases,
            summaryText = context.getString(
                R.string.settings_manage_common_phrases_summary,
                CommonPhraseManager.phrases.value.size
            )
        ) {
            showCommonPhrasesDialog()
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
                phrases.getOrNull(which)?.let { showPhraseActionsDialog(it) }
            }
        }
        builder.show()
    }

    private fun showPhraseActionsDialog(phrase: CommonPhrase) {
        val ctx = requireContext()
        val actions = arrayOf(ctx.getString(R.string.edit), ctx.getString(R.string.delete))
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
                    1 -> MaterialAlertDialogBuilder(ctx)
                        .setTitle(R.string.confirm_delete_title)
                        .setMessage(ctx.getString(R.string.confirm_delete_single_msg, phrase.text.take(40)))
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.delete) { _, _ ->
                            lifecycleScope.launch {
                                CommonPhraseManager.delete(phrase.id)
                                if (isAdded) refreshScreen()
                            }
                        }
                        .show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
