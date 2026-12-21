/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Nona IME Contributors
 */
package online.rayf.nonaime.ui.main

import android.os.Bundle
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import androidx.core.view.MenuProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.rayf.nonaime.R
import online.rayf.nonaime.data.prefs.NonaPrefs
import online.rayf.nonaime.data.theme.ThemeManager
import online.rayf.nonaime.input.voice.LocalVoiceEngine
import online.rayf.nonaime.input.voice.VoiceModelInventory
import online.rayf.nonaime.ui.common.SettingsScreenFragment
import online.rayf.nonaime.ui.main.settings.SettingsRoute
import online.rayf.nonaime.utils.item
import online.rayf.nonaime.utils.navigateWithAnim

class MainFragment : SettingsScreenFragment() {

    private var voiceInventory: VoiceModelInventory? = null
    private var voiceSummaryJob: Job? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        requireActivity().addMenuProvider(
            object : MenuProvider {
                override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
                    menu.item(R.string.developer) { navigateWithAnim(SettingsRoute.Developer) }
                    menu.item(R.string.about) { navigateWithAnim(SettingsRoute.About) }
                }

                override fun onMenuItemSelected(menuItem: MenuItem): Boolean = false
            },
            viewLifecycleOwner,
            Lifecycle.State.STARTED
        )
    }

    override fun onResume() {
        voiceInventory = LocalVoiceEngine.cachedModels()
        super.onResume()
        val ctx = context ?: return
        voiceSummaryJob?.cancel()
        voiceSummaryJob = lifecycleScope.launch {
            val inv = withContext(Dispatchers.IO) { LocalVoiceEngine.inspectModels(ctx) }
            if (isAdded && view != null) {
                voiceInventory = inv
                refreshScreen()
            }
        }
    }

    override fun onDestroyView() {
        voiceSummaryJob?.cancel()
        voiceSummaryJob = null
        super.onDestroyView()
    }

    override fun SettingsBuilder.buildScreen() {
        val prefs = NonaPrefs.getInstance()
        val kb = prefs.keyboard
        val eng = prefs.engine

        val shuangpinOn = eng.enableShuangpin.getValue()
        val effectiveLayout = kb.chineseLayoutMode.getValue().let {
            if (!shuangpinOn && it == online.rayf.nonaime.input.keyboard.ChineseLayoutMode.Shuangpin) {
                online.rayf.nonaime.input.keyboard.ChineseLayoutMode.T9
            } else {
                it
            }
        }
        val layoutLabel = context.getString(effectiveLayout.stringRes)
        val fontSize = "${kb.candidateFontSize.getValue()}sp"
        val voiceLabel = LocalVoiceEngine.formatHomeSummary(context, voiceInventory ?: LocalVoiceEngine.cachedModels())
        val keyboardSummary = context.getString(R.string.settings_summary_keyboard_fmt, layoutLabel, fontSize, voiceLabel)

        val openCcLabel = context.getString(eng.resolveOpenCcMode().stringRes)
        val engineSummary = if (shuangpinOn) {
            "$openCcLabel · ${context.getString(eng.shuangpinScheme.getValue().stringRes)}"
        } else {
            openCcLabel
        }

        val tbItems = kb.toolbarItems.getValue()
        val toolbarSummary = when {
            tbItems.isEmpty() -> context.getString(R.string.toolbar_customization_empty)
            tbItems.size <= 4 -> tbItems.joinToString(" · ") { it.displayLabel(context) }
            else -> tbItems.take(4).joinToString(" · ") { it.displayLabel(context) } + " · +${tbItems.size - 4}"
        }

        val themeSummary = context.getString(R.string.settings_summary_theme_fmt, ThemeManager.activeTheme.displayName(context))

        section(R.string.settings_group_input)
        action(R.string.virtual_keyboard, summaryText = keyboardSummary, iconRes = R.drawable.ic_baseline_keyboard_24) {
            navigateWithAnim(SettingsRoute.VirtualKeyboard)
        }
        action(R.string.input_engine_settings, summaryText = engineSummary, iconRes = R.drawable.ic_baseline_spellcheck_24) {
            navigateWithAnim(SettingsRoute.EngineSettings)
        }
        action(R.string.user_dictionary_title, summaryRes = R.string.settings_user_dictionary_summary, iconRes = R.drawable.ic_baseline_auto_awesome_24) {
            navigateWithAnim(SettingsRoute.UserDictionary())
        }
        action(R.string.external_dicts_title, summaryRes = R.string.external_dicts_summary, iconRes = R.drawable.ic_baseline_library_books_24) {
            navigateWithAnim(SettingsRoute.PinyinDict())
        }
        action(R.string.toolbar_customization, summaryText = toolbarSummary, iconRes = R.drawable.ic_baseline_dashboard_24) {
            navigateWithAnim(SettingsRoute.Toolbar)
        }
        action(R.string.theme, summaryText = themeSummary, iconRes = R.drawable.ic_baseline_palette_24) {
            navigateWithAnim(SettingsRoute.Theme)
        }

        section(R.string.settings_group_tools)
        action(R.string.clipboard, summaryRes = R.string.settings_clipboard_summary, iconRes = R.drawable.ic_clipboard) {
            navigateWithAnim(SettingsRoute.Clipboard)
        }
        action(R.string.emoji_and_symbols, summaryRes = R.string.settings_symbol_summary, iconRes = R.drawable.ic_baseline_emoji_symbols_24) {
            navigateWithAnim(SettingsRoute.Symbol)
        }
        action(R.string.advanced, iconRes = R.drawable.ic_baseline_more_horiz_24) {
            navigateWithAnim(SettingsRoute.Advanced)
        }
    }
}
