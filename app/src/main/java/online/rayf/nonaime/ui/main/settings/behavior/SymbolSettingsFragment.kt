/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2025-2026 Nona IME Contributors
 */
package online.rayf.nonaime.ui.main.settings.behavior

import online.rayf.nonaime.R
import online.rayf.nonaime.data.prefs.NonaPrefs
import online.rayf.nonaime.ui.common.SettingsScreenFragment
import online.rayf.nonaime.ui.main.settings.SettingsRoute
import online.rayf.nonaime.utils.navigateWithAnim

class SymbolSettingsFragment : SettingsScreenFragment() {

    private fun summarizeSymbols(symbols: List<String>, isNumberPad: Boolean): String {
        val ctx = requireContext()
        if (symbols.isEmpty()) return ctx.getString(R.string.side_symbols_summary_empty)
        val preview = symbols.take(8).joinToString(" ") { sym ->
            if (!isNumberPad && sym == "\\") "、" else sym
        }
        return if (symbols.size > 8) "$preview · +${symbols.size - 8}" else preview
    }

    override fun SettingsBuilder.buildScreen() {
        val sym = NonaPrefs.getInstance().symbols

        section(R.string.symbol_group_punctuation)
        switch(R.string.symbol_return_after_commit, sym.symbolReturnAfterCommit)
        action(
            R.string.t9_side_symbols_title,
            summaryText = summarizeSymbols(sym.t9SideSymbols.getValue(), false)
        ) {
            navigateWithAnim(SettingsRoute.SidePanelSymbols(numberPad = false))
        }
        action(
            R.string.number_side_symbols_title,
            summaryText = summarizeSymbols(sym.numberSideSymbols.getValue(), true)
        ) {
            navigateWithAnim(SettingsRoute.SidePanelSymbols(numberPad = true))
        }
    }
}
