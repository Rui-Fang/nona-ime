/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.ui.main

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mikepenz.aboutlibraries.Libs
import com.mikepenz.aboutlibraries.entity.Library
import com.mikepenz.aboutlibraries.entity.License
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.rayf.nonaime.R
import online.rayf.nonaime.ui.common.SettingsScreenFragment

class LicensesFragment : SettingsScreenFragment() {

    private var libraries: List<Library> = emptyList()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (libraries.isEmpty()) {
            val res = resources
            viewLifecycleOwner.lifecycleScope.launch {
                val loaded = withContext(Dispatchers.IO) {
                    val jsonString = res.openRawResource(R.raw.aboutlibraries).bufferedReader().use { it.readText() }
                    Libs.Builder()
                        .withJson(jsonString)
                        .build()
                        .libraries
                        .sortedBy { if (it.tag == "native") it.uniqueId.uppercase() else it.uniqueId.lowercase() }
                }
                if (isAdded) {
                    libraries = loaded
                    refreshScreen()
                }
            }
        }
    }

    override fun SettingsBuilder.buildScreen() {
        section(R.string.open_source_licenses)
        for (lib in libraries) {
            action(
                title = "${lib.uniqueId}:${lib.artifactVersion}",
                summary = lib.licenses.joinToString { it.spdxId ?: it.name }
            ) {
                showLicenseDialog(lib.uniqueId, lib.licenses)
            }
        }
    }

    private fun showLicenseDialog(uniqueId: String, licenses: Set<License>) {
        when (licenses.size) {
            0 -> {}
            1 -> showLicenseContent(licenses.first())
            else -> {
                val arr = licenses.toTypedArray()
                val names = arr.map { it.spdxId ?: it.name }.toTypedArray()
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle(uniqueId)
                    .setItems(names) { _, idx -> showLicenseContent(arr[idx]) }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    private fun showLicenseContent(license: License) {
        if (license.url?.isNotBlank() == true) {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(license.url)))
        }
    }
}
