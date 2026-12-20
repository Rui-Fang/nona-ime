/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.common

import android.content.Context
import androidx.preference.Preference
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.ui.main.settings.theme.ResponsiveThemeListView
import org.fcitx.fcitx5.android.ui.main.settings.theme.SimpleThemeListAdapter
import splitties.dimensions.dp
import splitties.views.dsl.core.add
import splitties.views.dsl.core.frameLayout
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent

class ThemeSelectPreference(context: Context, private val defaultTheme: Theme) :
    Preference(context) {

    init {
        setDefaultValue(defaultTheme.name)
        summaryProvider = SummaryProvider<ThemeSelectPreference> { pref ->
            val name = pref.currentThemeName
            ThemeManager.getTheme(name)?.displayName(context) ?: name
        }
    }

    private val currentThemeName
        get() = getPersistedString(defaultTheme.name)

    fun refreshSummary() {
        notifyChanged()
    }

    override fun onClick() {
        val listView = ResponsiveThemeListView(context)
        val allThemes = ThemeManager.getAllThemes()
        val adapter = SimpleThemeListAdapter(allThemes).apply {
            selected = allThemes.indexOfFirst { it.name == currentThemeName }
        }
        listView.adapter = adapter
        val container = context.frameLayout {
            val maxHeight = (context.resources.displayMetrics.heightPixels * 0.58f).toInt()
                .coerceAtLeast(dp(260))
            add(listView, lParams(matchParent, maxHeight))
        }
        MaterialAlertDialogBuilder(context)
            .setTitle(title)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                adapter.selectedTheme?.let {
                    if (callChangeListener(it.name)) {
                        persistString(it.name)
                        notifyChanged()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setView(container)
            .show()
    }
}
