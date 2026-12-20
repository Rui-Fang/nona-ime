package org.fcitx.fcitx5.android.ui.main

import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.view.MenuProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.voice.LocalVoiceEngine
import org.fcitx.fcitx5.android.input.voice.VoiceModelInventory
import org.fcitx.fcitx5.android.ui.common.PaddingPreferenceFragment
import org.fcitx.fcitx5.android.ui.main.settings.SettingsRoute
import org.fcitx.fcitx5.android.utils.addCategory
import org.fcitx.fcitx5.android.utils.item
import org.fcitx.fcitx5.android.utils.m3Color
import org.fcitx.fcitx5.android.utils.navigateWithAnim

class MainFragment : PaddingPreferenceFragment() {

    private var keyboardPref: Preference? = null
    private var enginePref: Preference? = null
    private var toolbarPref: Preference? = null
    private var themePref: Preference? = null
    private var voiceSummaryJob: Job? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        requireActivity().addMenuProvider(
            AboutMenuProvider(), viewLifecycleOwner, Lifecycle.State.STARTED
        )
    }

    private inner class AboutMenuProvider : MenuProvider {
        override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
            menu.item(R.string.developer) {
                navigateWithAnim(SettingsRoute.Developer)
            }
            menu.item(R.string.about) {
                navigateWithAnim(SettingsRoute.About)
            }
        }

        override fun onMenuItemSelected(menuItem: MenuItem): Boolean = false
    }

    private fun buildM3Icon(@DrawableRes iconRes: Int): Drawable? {
        val ctx = requireContext()
        val drawable = ContextCompat.getDrawable(ctx, iconRes)?.mutate() ?: return null
        DrawableCompat.setTint(
            drawable,
            ctx.m3Color(com.google.android.material.R.attr.colorOnSurfaceVariant)
        )
        return drawable
    }

    private fun PreferenceCategory.addDestinationPreference(
        @StringRes titleRes: Int,
        @DrawableRes iconRes: Int,
        route: SettingsRoute,
        summaryText: CharSequence? = null
    ): Preference {
        val ctx = requireContext()
        return Preference(ctx).apply {
            setTitle(titleRes)
            summary = summaryText
            icon = buildM3Icon(iconRes)
            isSingleLineTitle = false
            setOnPreferenceClickListener {
                navigateWithAnim(route)
                true
            }
        }.also { addPreference(it) }
    }

    private fun buildKeyboardSummary(inventory: VoiceModelInventory? = LocalVoiceEngine.cachedModels()): String {
        val ctx = requireContext()
        val kb = AppPrefs.getInstance().keyboard
        val layoutLabel = ctx.getString(kb.chineseLayoutMode.getValue().stringRes)
        val fontSize = "${kb.candidateFontSize.getValue()}sp"
        val voiceLabel = LocalVoiceEngine.formatHomeSummary(ctx, inventory)
        return ctx.getString(R.string.settings_summary_keyboard_fmt, layoutLabel, fontSize, voiceLabel)
    }

    private fun buildEngineSummary(): String {
        val ctx = requireContext()
        val eng = AppPrefs.getInstance().engine
        val occ = ctx.getString(eng.openccMode.getValue().stringRes)
        val sp = ctx.getString(eng.shuangpinScheme.getValue().stringRes)
        return "$occ · $sp"
    }

    private fun buildToolbarSummary(): String {
        val ctx = requireContext()
        val items = AppPrefs.getInstance().keyboard.toolbarItems.getValue()
        return when {
            items.isEmpty() -> ctx.getString(R.string.toolbar_customization_empty)
            items.size <= 4 -> items.joinToString(" · ") { it.displayLabel(ctx) }
            else -> items.take(4).joinToString(" · ") { it.displayLabel(ctx) } + " · +${items.size - 4}"
        }
    }

    private fun buildThemeSummary(): String {
        val ctx = requireContext()
        val active = ThemeManager.activeTheme
        return ctx.getString(R.string.settings_summary_theme_fmt, active.displayName(ctx))
    }

    private fun refreshDynamicSummaries() {
        val ctx = context ?: return
        keyboardPref?.summary = buildKeyboardSummary(LocalVoiceEngine.cachedModels())
        enginePref?.summary = buildEngineSummary()
        toolbarPref?.summary = buildToolbarSummary()
        themePref?.summary = buildThemeSummary()
        voiceSummaryJob?.cancel()
        voiceSummaryJob = lifecycleScope.launch {
            val inv = withContext(Dispatchers.IO) {
                LocalVoiceEngine.inspectModels(ctx)
            }
            if (isAdded && view != null) {
                keyboardPref?.summary = buildKeyboardSummary(inv)
            }
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        val ctx = requireContext()
        preferenceScreen = preferenceManager.createPreferenceScreen(ctx).apply {
            addCategory(ctx.getString(R.string.settings_group_input)) {
                isIconSpaceReserved = false
                keyboardPref = addDestinationPreference(
                    R.string.virtual_keyboard,
                    R.drawable.ic_baseline_keyboard_24,
                    SettingsRoute.VirtualKeyboard,
                    summaryText = buildKeyboardSummary()
                )
                enginePref = addDestinationPreference(
                    R.string.input_engine_settings,
                    R.drawable.ic_baseline_spellcheck_24,
                    SettingsRoute.EngineSettings,
                    summaryText = buildEngineSummary()
                )
                addDestinationPreference(
                    R.string.user_dictionary_title,
                    R.drawable.ic_baseline_auto_awesome_24,
                    SettingsRoute.UserDictionary(),
                    summaryText = ctx.getString(R.string.settings_user_dictionary_summary)
                )
                addDestinationPreference(
                    R.string.external_dicts_title,
                    R.drawable.ic_baseline_library_books_24,
                    SettingsRoute.PinyinDict(),
                    summaryText = ctx.getString(R.string.external_dicts_summary)
                )
                toolbarPref = addDestinationPreference(
                    R.string.toolbar_customization,
                    R.drawable.ic_baseline_dashboard_24,
                    SettingsRoute.Toolbar,
                    summaryText = buildToolbarSummary()
                )
                themePref = addDestinationPreference(
                    R.string.theme,
                    R.drawable.ic_baseline_palette_24,
                    SettingsRoute.Theme,
                    summaryText = buildThemeSummary()
                )
            }
            addCategory(ctx.getString(R.string.settings_group_tools)) {
                isIconSpaceReserved = false
                addDestinationPreference(
                    R.string.clipboard,
                    R.drawable.ic_clipboard,
                    SettingsRoute.Clipboard,
                    summaryText = ctx.getString(R.string.settings_clipboard_summary)
                )
                addDestinationPreference(
                    R.string.emoji_and_symbols,
                    R.drawable.ic_baseline_emoji_symbols_24,
                    SettingsRoute.Symbol,
                    summaryText = ctx.getString(R.string.settings_symbol_summary)
                )
                addDestinationPreference(
                    R.string.candidates_window,
                    R.drawable.ic_baseline_list_alt_24,
                    SettingsRoute.CandidatesWindow,
                    summaryText = ctx.getString(R.string.settings_hw_candidates_summary)
                )
                addDestinationPreference(
                    R.string.advanced,
                    R.drawable.ic_baseline_more_horiz_24,
                    SettingsRoute.Advanced
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshDynamicSummaries()
    }

    override fun onDestroyView() {
        voiceSummaryJob?.cancel()
        voiceSummaryJob = null
        keyboardPref = null
        enginePref = null
        toolbarPref = null
        themePref = null
        super.onDestroyView()
    }
}
