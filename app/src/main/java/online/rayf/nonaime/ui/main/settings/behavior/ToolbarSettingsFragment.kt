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
import androidx.core.view.MenuProvider
import androidx.lifecycle.Lifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import online.rayf.nonaime.R
import online.rayf.nonaime.data.prefs.NonaPrefs
import online.rayf.nonaime.input.bar.ToolbarItem
import online.rayf.nonaime.ui.common.ReorderableListFragment
import online.rayf.nonaime.utils.item

class ToolbarSettingsFragment : ReorderableListFragment<ToolbarItem>() {

    private val toolbarItemsPref get() = NonaPrefs.getInstance().keyboard.toolbarItems
    private val allCandidates by lazy { ToolbarItem.allCandidates() }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        requireActivity().addMenuProvider(
            object : MenuProvider {
                override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
                    menu.item(R.string.toolbar_reset_default) {
                        replaceEntries(ToolbarItem.DEFAULT_ITEMS)
                        Snackbar.make(rootContainer, R.string.toolbar_reset_done, Snackbar.LENGTH_SHORT).show()
                    }
                }

                override fun onMenuItemSelected(menuItem: MenuItem): Boolean = false
            },
            viewLifecycleOwner,
            Lifecycle.State.STARTED
        )
    }

    override fun loadInitialEntries(): List<ToolbarItem> = toolbarItemsPref.getValue()

    override fun persistEntries(items: List<ToolbarItem>) {
        toolbarItemsPref.setValue(items)
    }

    override fun itemLabel(item: ToolbarItem): String = item.displayLabel(requireContext())

    override fun itemIconRes(item: ToolbarItem): Int = when (item) {
        is ToolbarItem.BuiltinItem -> item.builtin.iconRes
        is ToolbarItem.PinnedAction -> when (item.actionName) {
            ToolbarItem.ACTION_PINYIN_PREDICTION -> R.drawable.ic_baseline_auto_awesome_24
            else -> R.drawable.ic_baseline_push_pin_24
        }
    }

    override fun canAddMore(): Boolean = allCandidates.any { it !in entries }

    override fun emptyHint(): String = getString(R.string.toolbar_customization_empty)

    override fun onAddClick() {
        val ctx = requireContext()
        val available = allCandidates.filter { it !in entries }
        if (available.isEmpty()) return
        val labels = available.map { it.displayLabel(ctx) }.toTypedArray()
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.add)
            .setItems(labels) { _, which ->
                available.getOrNull(which)?.let { addEntry(it) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
