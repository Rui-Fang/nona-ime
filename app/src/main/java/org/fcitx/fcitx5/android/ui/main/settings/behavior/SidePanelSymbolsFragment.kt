/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 T9 Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.behavior

import android.os.Build
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.MenuProvider
import androidx.core.widget.addTextChangedListener
import androidx.lifecycle.Lifecycle
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.input.keyboard.SidePanelSymbolConfig
import org.fcitx.fcitx5.android.ui.common.BaseDynamicListUi
import org.fcitx.fcitx5.android.ui.common.OnItemChangedListener
import org.fcitx.fcitx5.android.ui.main.EditDeleteMenuProvider
import org.fcitx.fcitx5.android.ui.main.MainViewModel.ButtonMode
import org.fcitx.fcitx5.android.ui.main.settings.ProgressFragment
import org.fcitx.fcitx5.android.ui.main.settings.SettingsRoute
import org.fcitx.fcitx5.android.utils.item
import org.fcitx.fcitx5.android.utils.lazyRoute
import org.fcitx.fcitx5.android.utils.materialTextInput
import org.fcitx.fcitx5.android.utils.onPositiveButtonClick
import org.fcitx.fcitx5.android.utils.str
import splitties.dimensions.dp

class SidePanelSymbolsFragment : ProgressFragment(), OnItemChangedListener<String> {

    private val args by lazyRoute<SettingsRoute.SidePanelSymbols>()

    private val isNumberPad: Boolean
        get() = args.numberPad

    private val symbolsPref by lazy {
        val prefs = AppPrefs.getInstance().symbols
        if (isNumberPad) prefs.numberSideSymbols else prefs.t9SideSymbols
    }

    private val defaultSymbols: List<String> by lazy {
        if (isNumberPad) {
            SidePanelSymbolConfig.DEFAULT_NUMBER_SYMBOLS
        } else {
            SidePanelSymbolConfig.DEFAULT_T9_SYMBOLS
        }
    }

    private val presetSymbols: List<String> by lazy {
        if (isNumberPad) {
            SidePanelSymbolConfig.NUMBER_PRESET_SYMBOLS
        } else {
            SidePanelSymbolConfig.T9_PRESET_SYMBOLS
        }
    }

    private lateinit var ui: BaseDynamicListUi<String>

    private fun persistSymbols() {
        if (isInitialized && ::ui.isInitialized) {
            symbolsPref.setValue(ui.entries.toList())
        }
    }

    private fun displaySymbolLabel(sym: String): String {
        if (!isNumberPad && sym == "\\") {
            return "、 / @"
        }
        return sym
    }

    override suspend fun initialize(): View {
        val ctx = requireContext()
        viewModel.setToolbarTitle(
            ctx.getString(
                if (isNumberPad) R.string.number_side_symbols_title else R.string.t9_side_symbols_title
            )
        )
        val initialItems = symbolsPref.getValue()
        ui = object : BaseDynamicListUi<String>(
            ctx = ctx,
            mode = Mode.FreeAdd(
                hint = ctx.getString(R.string.side_symbols_add_hint),
                converter = { it }
            ),
            initialEntries = initialItems,
            enableOrder = true
        ) {
            override fun showEntry(x: String): String = displaySymbolLabel(x)

            override fun showEditDialog(title: String, entry: String?, block: (String) -> Unit) {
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
                    addView(
                        inputLayout,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                    )
                }

                val availablePresets = presetSymbols.filter { it !in entries || it == entry }
                if (availablePresets.isNotEmpty()) {
                    val label = TextView(ctx).apply {
                        setText(R.string.side_symbols_presets_label)
                        textSize = 12f
                        setPadding(0, ctx.dp(12), 0, ctx.dp(6))
                    }
                    val chipGroup = ChipGroup(ctx).apply {
                        isSingleLine = true
                    }
                    availablePresets.forEach { preset ->
                        val chip = Chip(ctx).apply {
                            text = displaySymbolLabel(preset)
                            isCheckable = false
                            setOnClickListener {
                                editText.setText(preset)
                                editText.setSelection(preset.length)
                            }
                        }
                        chipGroup.addView(chip)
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
                        } else if (value != entry && value in entries) {
                            true
                        } else {
                            block(value)
                            true
                        }
                    }
            }
        }

        ui.addOnItemChangedListener(this)
        ui.setViewModel(viewModel)
        viewModel.toolbarButton.value =
            if (ui.entries.isNotEmpty()) ButtonMode.EDIT else ButtonMode.NONE

        val activity = requireActivity()
        activity.addMenuProvider(
            EditDeleteMenuProvider(
                buttonMode = viewModel.toolbarButton,
                editButtonAction = { ui.enterMultiSelect(activity.onBackPressedDispatcher) },
                deleteButtonAction = { ui.deleteSelected(); ui.exitMultiSelect() },
                menuHost = activity,
                lifecycleOwner = viewLifecycleOwner,
            ),
            viewLifecycleOwner,
            Lifecycle.State.STARTED
        )
        activity.addMenuProvider(
            object : MenuProvider {
                override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
                    menu.item(R.string.side_symbols_reset_default) {
                        ui.exitMultiSelect()
                        ui.replaceItems(defaultSymbols)
                        persistSymbols()
                        Snackbar.make(ui.root, R.string.side_symbols_reset_done, Snackbar.LENGTH_SHORT)
                            .show()
                    }
                }

                override fun onMenuItemSelected(menuItem: MenuItem): Boolean = false
            },
            viewLifecycleOwner,
            Lifecycle.State.STARTED
        )
        return ui.root
    }

    override fun onStop() {
        if (::ui.isInitialized) {
            ui.exitMultiSelect()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            AppPrefs.getInstance().syncToDeviceEncryptedStorage()
        }
        super.onStop()
    }

    override fun onDestroy() {
        if (::ui.isInitialized) {
            ui.removeItemChangedListener()
        }
        super.onDestroy()
    }

    override fun onItemSwapped(fromIdx: Int, toIdx: Int, item: String) = persistSymbols()
    override fun onItemAdded(idx: Int, item: String) = persistSymbols()
    override fun onItemRemoved(idx: Int, item: String) = persistSymbols()
    override fun onItemRemovedBatch(indexed: List<Pair<Int, String>>) = persistSymbols()
    override fun onItemUpdated(idx: Int, old: String, new: String) = persistSymbols()
}
