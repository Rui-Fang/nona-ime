/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Nona IME Contributors
 */
package online.rayf.nonaime.ui.main.settings.behavior

import android.os.Bundle
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.MenuProvider
import androidx.core.widget.addTextChangedListener
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import online.rayf.nonaime.R
import online.rayf.nonaime.data.prefs.NonaPrefs
import online.rayf.nonaime.input.keyboard.SidePanelSymbolConfig
import online.rayf.nonaime.ui.common.ReorderableListFragment
import online.rayf.nonaime.ui.main.MainViewModel
import online.rayf.nonaime.ui.main.settings.SettingsRoute
import online.rayf.nonaime.utils.dp
import online.rayf.nonaime.utils.item
import online.rayf.nonaime.utils.lazyRoute
import online.rayf.nonaime.utils.materialTextInput
import online.rayf.nonaime.utils.onPositiveButtonClick
import online.rayf.nonaime.utils.str

class SidePanelSymbolsFragment : ReorderableListFragment<String>() {

    private val args by lazyRoute<SettingsRoute.SidePanelSymbols>()
    private val viewModel: MainViewModel by activityViewModels()

    private val isNumberPad: Boolean get() = args.numberPad

    private val symbolsPref
        get() = if (isNumberPad) NonaPrefs.getInstance().symbols.numberSideSymbols
        else NonaPrefs.getInstance().symbols.t9SideSymbols

    private val defaultSymbols
        get() = if (isNumberPad) SidePanelSymbolConfig.DEFAULT_NUMBER_SYMBOLS
        else SidePanelSymbolConfig.DEFAULT_T9_SYMBOLS

    private val presetSymbols
        get() = if (isNumberPad) SidePanelSymbolConfig.NUMBER_PRESET_SYMBOLS
        else SidePanelSymbolConfig.T9_PRESET_SYMBOLS

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewModel.setToolbarTitle(
            getString(if (isNumberPad) R.string.number_side_symbols_title else R.string.t9_side_symbols_title)
        )
        requireActivity().addMenuProvider(
            object : MenuProvider {
                override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
                    menu.item(R.string.side_symbols_reset_default) {
                        replaceEntries(defaultSymbols)
                        Snackbar.make(rootContainer, R.string.side_symbols_reset_done, Snackbar.LENGTH_SHORT).show()
                    }
                }

                override fun onMenuItemSelected(menuItem: MenuItem): Boolean = false
            },
            viewLifecycleOwner,
            Lifecycle.State.STARTED
        )
    }

    override fun loadInitialEntries(): List<String> = symbolsPref.getValue()

    override fun persistEntries(items: List<String>) {
        symbolsPref.setValue(items)
    }

    override fun itemLabel(item: String): String =
        if (!isNumberPad && item == "\\") "、 / @" else item

    override fun emptyHint(): String = getString(R.string.side_symbols_summary_empty)

    override fun onAddClick() {
        showEditDialog(getString(R.string.add), null) { value ->
            if (value !in entries) addEntry(value)
        }
    }

    override fun onItemClick(index: Int, item: String) {
        showEditDialog(getString(R.string.edit), item) { value ->
            if (value == item || value !in entries) updateEntry(index, value)
        }
    }

    private fun showEditDialog(title: String, entry: String?, block: (String) -> Unit) {
        val ctx = requireContext()
        val (inputLayout, editText) = ctx.materialTextInput {
            hint = ctx.getString(R.string.side_symbols_add_hint)
        }
        editText.setSingleLine(true)
        if (entry != null) {
            editText.setText(entry)
            editText.setSelection(entry.length)
        }
        editText.addTextChangedListener { inputLayout.error = null }

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(20), ctx.dp(12), ctx.dp(20), ctx.dp(4))
            addView(inputLayout, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }

        val availablePresets = presetSymbols.filter { it !in entries || it == entry }
        if (availablePresets.isNotEmpty()) {
            val label = TextView(ctx).apply {
                setText(R.string.side_symbols_presets_label)
                textSize = 12f
                setPadding(0, ctx.dp(12), 0, ctx.dp(6))
            }
            val chipGroup = ChipGroup(ctx).apply { isSingleLine = true }
            availablePresets.forEach { preset ->
                chipGroup.addView(Chip(ctx).apply {
                    text = itemLabel(preset)
                    isCheckable = false
                    setOnClickListener {
                        editText.setText(preset)
                        editText.setSelection(preset.length)
                    }
                })
            }
            val scroll = HorizontalScrollView(ctx).apply {
                isHorizontalScrollBarEnabled = false
                addView(chipGroup)
            }
            container.addView(label)
            container.addView(scroll)
        }

        MaterialAlertDialogBuilder(ctx)
            .setTitle(title)
            .setView(container)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
            .onPositiveButtonClick {
                val value = editText.str.trim()
                if (value.isEmpty()) {
                    inputLayout.error = ctx.getString(R.string.cannot_be_empty)
                    false
                } else {
                    block(value)
                    true
                }
            }
    }
}
