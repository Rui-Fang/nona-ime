/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.ui.main

import android.content.Intent
import android.net.Uri
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import online.rayf.nonaime.BuildConfig
import online.rayf.nonaime.R
import online.rayf.nonaime.ui.common.SettingsScreenFragment
import online.rayf.nonaime.ui.main.settings.SettingsRoute
import online.rayf.nonaime.utils.Const
import online.rayf.nonaime.utils.formatDateTime
import online.rayf.nonaime.utils.navigateWithAnim

class AboutFragment : SettingsScreenFragment() {

    override fun SettingsBuilder.buildScreen() {
        section(R.string.about)
        action(R.string.privacy_policy, summaryRes = R.string.nona_privacy_summary) {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.privacy_policy)
                .setMessage(R.string.nona_privacy_dialog_message)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
        action(R.string.open_source_licenses, summaryRes = R.string.licenses_of_third_party_libraries) {
            navigateWithAnim(SettingsRoute.License)
        }
        action(R.string.nona_project_repo_title, summaryRes = R.string.nona_project_repo_summary) {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Const.projectRepo)))
        }
        action(R.string.license, summaryText = Const.licenseSpdxId) {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Const.licenseUrl)))
        }

        section(R.string.version)
        action(R.string.current_version, summaryText = Const.versionName)
        action(R.string.build_git_hash, summaryText = BuildConfig.BUILD_GIT_HASH)
        action(R.string.build_time, summaryText = formatDateTime(BuildConfig.BUILD_TIME))
    }
}
