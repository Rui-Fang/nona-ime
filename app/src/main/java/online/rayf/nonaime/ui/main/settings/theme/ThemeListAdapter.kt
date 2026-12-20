/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.ui.main.settings.theme

import android.annotation.SuppressLint
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import online.rayf.nonaime.data.theme.Theme

abstract class ThemeListAdapter : RecyclerView.Adapter<ThemeListAdapter.ViewHolder>() {

    class ViewHolder(val ui: ThemeThumbnailUi) : RecyclerView.ViewHolder(ui.root)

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
        if (nextActive == activeThemeName && nextLight == lightThemeName && nextDark == darkThemeName) return
        val affected = hashSetOf<String>()
        listOfNotNull(activeThemeName, lightThemeName, darkThemeName, nextActive, nextLight, nextDark).forEach(affected::add)
        activeThemeName = nextActive
        lightThemeName = nextLight
        darkThemeName = nextDark
        entries.forEachIndexed { idx, theme ->
            if (theme.name in affected) notifyItemChanged(idx, PAYLOAD_SELECTION)
        }
    }

    private fun selectionStateFor(theme: Theme): ThemeThumbnailUi.State {
        val isLight = lightThemeName != null && theme.name == lightThemeName
        val isDark = darkThemeName != null && theme.name == darkThemeName
        return when {
            isLight && isDark -> ThemeThumbnailUi.State.BothModes
            isDark -> ThemeThumbnailUi.State.DarkMode
            isLight -> ThemeThumbnailUi.State.LightMode
            lightThemeName == null && darkThemeName == null && theme.name == activeThemeName -> ThemeThumbnailUi.State.Selected
            else -> ThemeThumbnailUi.State.Normal
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        ViewHolder(ThemeThumbnailUi(parent.context))

    override fun onBindViewHolder(holder: ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_SELECTION }) {
            holder.ui.setChecked(selectionStateFor(entries[position]))
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val theme = entries[position]
        holder.ui.setTheme(theme)
        holder.ui.setChecked(selectionStateFor(theme))
        holder.ui.root.setOnClickListener { onSelectTheme(theme) }
        holder.ui.root.setOnLongClickListener {
            when (theme) {
                is Theme.Custom -> { onExportTheme(theme); true }
                is Theme.Monet -> { onExportTheme(theme.toCustom()); true }
                else -> false
            }
        }
        holder.ui.editButton.setOnClickListener {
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
