/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.ui.main.settings.theme

import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import online.rayf.nonaime.data.theme.Theme

open class SimpleThemeListAdapter<T : Theme>(private val entries: List<T>) :
    RecyclerView.Adapter<SimpleThemeListAdapter.ViewHolder>() {

    class ViewHolder(val ui: ThemeThumbnailUi) : RecyclerView.ViewHolder(ui.root)

    var selected = -1
        set(value) {
            val last = field
            field = value
            if (last != -1) notifyItemChanged(last)
            if (field != -1) notifyItemChanged(field)
        }

    val selectedTheme: T?
        get() = selected.takeIf { it in entries.indices }?.let { entries[it] }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        ViewHolder(ThemeThumbnailUi(parent.context))

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.ui.apply {
            val theme = entries[position]
            setTheme(theme)
            editButton.visibility = View.GONE
            setChecked(position == selected)
            root.setOnClickListener {
                onClick(theme)
                selected = position
            }
        }
    }

    override fun getItemCount() = entries.size

    open fun onClick(theme: T) {}
}
