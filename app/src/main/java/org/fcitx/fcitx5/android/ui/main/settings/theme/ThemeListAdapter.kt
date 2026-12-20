/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.annotation.SuppressLint
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import org.fcitx.fcitx5.android.data.theme.Theme
import splitties.views.dsl.core.Ui

abstract class ThemeListAdapter : RecyclerView.Adapter<ThemeListAdapter.ViewHolder>() {
    class ViewHolder(val ui: Ui) : RecyclerView.ViewHolder(ui.root)

    private val entries = mutableListOf<Theme>()

    private var activeThemeName: String? = null
    private var lightThemeName: String? = null
    private var darkThemeName: String? = null

    @SuppressLint("NotifyDataSetChanged")
    fun setThemes(themes: List<Theme>) {
        if (entries == themes) return
        entries.clear()
        entries.addAll(themes)
        notifyDataSetChanged()
    }

    fun setSelectedThemes(active: Theme?, light: Theme? = null, dark: Theme? = null) {
        val nextActive = active?.name
        val nextLight = light?.name
        val nextDark = dark?.name
        if (nextActive == activeThemeName && nextLight == lightThemeName && nextDark == darkThemeName) {
            return
        }
        val affected = hashSetOf<String>()
        activeThemeName?.let(affected::add)
        lightThemeName?.let(affected::add)
        darkThemeName?.let(affected::add)
        nextActive?.let(affected::add)
        nextLight?.let(affected::add)
        nextDark?.let(affected::add)

        activeThemeName = nextActive
        lightThemeName = nextLight
        darkThemeName = nextDark

        entries.forEachIndexed { idx, theme ->
            if (theme.name in affected) {
                notifyItemChanged(idx, PAYLOAD_SELECTION)
            }
        }
    }

    private fun selectionStateFor(theme: Theme): ThemeThumbnailUi.State {
        val isLight = lightThemeName != null && theme.name == lightThemeName
        val isDark = darkThemeName != null && theme.name == darkThemeName
        return when {
            isLight && isDark -> ThemeThumbnailUi.State.BothModes
            isDark -> ThemeThumbnailUi.State.DarkMode
            isLight -> ThemeThumbnailUi.State.LightMode
            lightThemeName == null && darkThemeName == null && theme.name == activeThemeName ->
                ThemeThumbnailUi.State.Selected
            else -> ThemeThumbnailUi.State.Normal
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        ViewHolder(ThemeThumbnailUi(parent.context))

    override fun onBindViewHolder(holder: ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_SELECTION }) {
            val ui = holder.ui as ThemeThumbnailUi
            ui.setChecked(selectionStateFor(entries[position]))
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val theme = entries[position]
        val ui = holder.ui as ThemeThumbnailUi
        ui.setTheme(theme)
        ui.setChecked(selectionStateFor(theme))
        ui.root.setOnClickListener {
            onSelectTheme(theme)
        }
        ui.root.setOnLongClickListener {
            if (theme is Theme.Custom) {
                onExportTheme(theme)
                true
            } else if (theme is Theme.Monet) {
                onExportTheme(theme.toCustom())
                true
            } else false
        }
        ui.editButton.setOnClickListener {
            if (theme is Theme.Custom) onEditTheme(theme)
        }
    }

    override fun getItemCount() = entries.size

    abstract fun onSelectTheme(theme: Theme)

    abstract fun onEditTheme(theme: Theme.Custom)

    abstract fun onExportTheme(theme: Theme.Custom)

    companion object {
        private const val PAYLOAD_SELECTION = "selection"
    }
}
