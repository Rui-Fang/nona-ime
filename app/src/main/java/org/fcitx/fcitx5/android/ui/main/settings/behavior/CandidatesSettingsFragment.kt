/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2024-2026 Fcitx5 for Android Contributors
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

class CandidatesSettingsFragment : ManagedPreferenceFragment(AppPrefs.getInstance().candidates) {

    override fun onPreferenceUiCreated(screen: PreferenceScreen) {
        val ctx = screen.context
        val existing = (0 until screen.preferenceCount).map { screen.getPreference(it) }
        screen.removeAll()

        val notice = Preference(ctx).apply {
            key = "hw_candidates_notice"
            isIconSpaceReserved = false
            isSingleLineTitle = false
            setup(
                title = ctx.getString(R.string.hw_candidates_notice_title),
                summary = ctx.getString(R.string.hw_candidates_notice_summary),
                onClick = { navigateWithAnim(SettingsRoute.VirtualKeyboard) }
            )
        }
        screen.addPreference(notice)

        val group = PreferenceCategory(ctx).apply {
            setTitle(R.string.hw_candidates_group_title)
            isIconSpaceReserved = false
        }
        screen.addPreference(group)
        existing.forEachIndexed { idx, pref ->
            pref.order = idx
            group.addPreference(pref)
        }
    }
}
