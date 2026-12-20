/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2025-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.behavior

import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceScreen
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceFragment
import org.fcitx.fcitx5.android.ui.main.settings.SettingsRoute
import org.fcitx.fcitx5.android.utils.navigateWithAnim
import org.fcitx.fcitx5.android.utils.setup

class SymbolSettingsFragment : ManagedPreferenceFragment(AppPrefs.getInstance().symbols) {

    private var t9SidePref: Preference? = null
    private var numberSidePref: Preference? = null
    private val symbolPrefs = AppPrefs.getInstance().symbols

    private fun summarizeSymbols(symbols: List<String>, isNumberPad: Boolean): String {
        val ctx = requireContext()
        if (symbols.isEmpty()) return ctx.getString(R.string.side_symbols_summary_empty)
        val preview = symbols.take(8).joinToString(" ") { sym ->
            if (!isNumberPad && sym == "\\") "、" else sym
        }
        return if (symbols.size > 8) "$preview · +${symbols.size - 8}" else preview
    }

    override fun onPreferenceUiCreated(screen: PreferenceScreen) {
        val ctx = screen.context
        val byKey = LinkedHashMap<String, Preference>()
        for (i in 0 until screen.preferenceCount) {
            val p = screen.getPreference(i)
            byKey[p.key ?: "anon_$i"] = p
        }
        screen.removeAll()

        val puncCat = PreferenceCategory(ctx).apply {
            setTitle(R.string.symbol_group_punctuation)
            isIconSpaceReserved = false
        }
        screen.addPreference(puncCat)

        byKey.remove(symbolPrefs.symbolReturnAfterCommit.key)?.let {
            it.order = 0
            puncCat.addPreference(it)
        }

        val t9Pref = Preference(ctx).apply {
            key = KEY_T9_SIDE_SYMBOLS
            order = 1
            isIconSpaceReserved = false
            isSingleLineTitle = false
            setup(
                title = ctx.getString(R.string.t9_side_symbols_title),
                summary = summarizeSymbols(symbolPrefs.t9SideSymbols.getValue(), false),
                onClick = { navigateWithAnim(SettingsRoute.SidePanelSymbols(numberPad = false)) }
            )
        }
        t9SidePref = t9Pref
        puncCat.addPreference(t9Pref)

        val numPref = Preference(ctx).apply {
            key = KEY_NUMBER_SIDE_SYMBOLS
            order = 2
            isIconSpaceReserved = false
            isSingleLineTitle = false
            setup(
                title = ctx.getString(R.string.number_side_symbols_title),
                summary = summarizeSymbols(symbolPrefs.numberSideSymbols.getValue(), true),
                onClick = { navigateWithAnim(SettingsRoute.SidePanelSymbols(numberPad = true)) }
            )
        }
        numberSidePref = numPref
        puncCat.addPreference(numPref)

        if (byKey.isNotEmpty()) {
            val emojiCat = PreferenceCategory(ctx).apply {
                setTitle(R.string.symbol_group_emoji)
                isIconSpaceReserved = false
            }
            screen.addPreference(emojiCat)
            byKey.values.forEach { emojiCat.addPreference(it) }
        }
    }

    override fun onResume() {
        super.onResume()
        t9SidePref?.summary = summarizeSymbols(symbolPrefs.t9SideSymbols.getValue(), false)
        numberSidePref?.summary = summarizeSymbols(symbolPrefs.numberSideSymbols.getValue(), true)
    }

    override fun onDestroyView() {
        t9SidePref = null
        numberSidePref = null
        super.onDestroyView()
    }

    companion object {
        private const val KEY_T9_SIDE_SYMBOLS = "t9_side_symbols_entry"
        private const val KEY_NUMBER_SIDE_SYMBOLS = "number_side_symbols_entry"
    }
}
