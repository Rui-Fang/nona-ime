/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Nona IME Contributors
 */
package online.rayf.nonaime.ui.main.settings.behavior

import android.content.res.ColorStateList
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.MenuProvider
import androidx.lifecycle.Lifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import online.rayf.nonaime.R
import online.rayf.nonaime.data.prefs.NonaPrefs
import online.rayf.nonaime.input.bar.ToolbarItem
import online.rayf.nonaime.ui.common.ReorderableListFragment
import online.rayf.nonaime.utils.dp
import online.rayf.nonaime.utils.item
import online.rayf.nonaime.utils.m3Color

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
        val iconTint = ColorStateList.valueOf(
            ctx.m3Color(com.google.android.material.R.attr.colorOnSurfaceVariant)
        )
        val textColor = ctx.m3Color(com.google.android.material.R.attr.colorOnSurface)
        val adapter = object : ArrayAdapter<ToolbarItem>(ctx, 0, available) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = (convertView as? LinearLayout) ?: LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = ctx.dp(48)
                    setPadding(ctx.dp(24), ctx.dp(10), ctx.dp(24), ctx.dp(10))
                    addView(
                        ImageView(ctx).apply {
                            imageTintList = iconTint
                            scaleType = ImageView.ScaleType.CENTER_INSIDE
                        },
                        LinearLayout.LayoutParams(ctx.dp(22), ctx.dp(22))
                    )
                    addView(
                        TextView(ctx).apply {
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                            setTextColor(textColor)
                        },
                        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginStart = ctx.dp(16)
                        }
                    )
                }
                val item = available[position]
                (row.getChildAt(0) as ImageView).setImageResource(itemIconRes(item))
                (row.getChildAt(1) as TextView).text = item.displayLabel(ctx)
                return row
            }
        }
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.add)
            .setAdapter(adapter) { _, which ->
                available.getOrNull(which)?.let { addEntry(it) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
