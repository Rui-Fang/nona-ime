/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.ui.main.settings.behavior

import android.os.Bundle
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.rayf.nonaime.NonaApplication
import online.rayf.nonaime.R
import online.rayf.nonaime.data.UserDataManager
import online.rayf.nonaime.data.prefs.NonaPrefs
import online.rayf.nonaime.engine.NonaEngineManager
import online.rayf.nonaime.ui.common.SettingsScreenFragment
import online.rayf.nonaime.ui.common.withLoadingDialog
import online.rayf.nonaime.utils.AppUtil
import online.rayf.nonaime.utils.dp
import online.rayf.nonaime.utils.formatDateTime
import online.rayf.nonaime.utils.importErrorDialog
import online.rayf.nonaime.utils.iso8601UTCDateTime
import online.rayf.nonaime.utils.queryFileName
import online.rayf.nonaime.utils.toast

class AdvancedSettingsFragment : SettingsScreenFragment() {

    private var exportTimestamp = System.currentTimeMillis()
    private var exportIncludeClipboard = true

    private lateinit var exportLauncher: ActivityResultLauncher<String>
    private lateinit var importLauncher: ActivityResultLauncher<String>

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(KEY_EXPORT_TIMESTAMP, exportTimestamp)
        outState.putBoolean(KEY_EXPORT_INCLUDE_CLIPBOARD, exportIncludeClipboard)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            exportTimestamp = savedInstanceState.getLong(KEY_EXPORT_TIMESTAMP, exportTimestamp)
            exportIncludeClipboard = savedInstanceState.getBoolean(KEY_EXPORT_INCLUDE_CLIPBOARD, true)
        }
        importLauncher =
            registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
                if (uri == null) return@registerForActivityResult
                val ctx = requireContext()
                val cr = ctx.contentResolver
                lifecycleScope.withLoadingDialog(ctx) {
                    val name = cr.queryFileName(uri)
                        ?: uri.lastPathSegment?.substringAfterLast('/')
                    if (name != null && !name.lowercase().endsWith(".zip")) {
                        ctx.importErrorDialog(R.string.exception_user_data_filename, name)
                        return@withLoadingDialog
                    }
                    try {
                        NonaPrefs.isRestoringAndExiting = true
                        NonaEngineManager.shutdown(flush = false)
                        val metadata = withContext(Dispatchers.IO) {
                            val inputStream = cr.openInputStream(uri)
                                ?: throw IllegalStateException("Cannot open backup archive")
                            inputStream.use { UserDataManager.import(it).getOrThrow() }
                        }
                        AppUtil.showRestartNotification(ctx)
                        ctx.toast(getString(R.string.user_data_imported, formatDateTime(metadata.exportTime)))
                        NonaApplication.getInstance().coroutineScope.launch {
                            withContext(NonCancellable) {
                                delay(400L)
                                AppUtil.exit()
                            }
                        }
                    } catch (e: Exception) {
                        NonaPrefs.isRestoringAndExiting = false
                        NonaEngineManager.ensureInitialized(ctx.applicationContext)
                        ctx.importErrorDialog(e)
                    }
                }
            }
        exportLauncher =
            registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
                if (uri == null) return@registerForActivityResult
                val ctx = requireContext()
                lifecycleScope.withLoadingDialog(ctx) {
                    try {
                        withContext(Dispatchers.IO) {
                            NonaEngineManager.flushUserStore()
                            val outputStream = ctx.contentResolver.openOutputStream(uri)
                                ?: throw IllegalStateException("Cannot open output stream")
                            outputStream.use {
                                UserDataManager.export(
                                    it,
                                    exportTimestamp,
                                    includeClipboard = exportIncludeClipboard
                                ).getOrThrow()
                            }
                        }
                    } catch (e: Exception) {
                        ctx.toast(e)
                    }
                }
            }
    }

    override fun SettingsBuilder.buildScreen() {
        val adv = NonaPrefs.getInstance().advanced

        section(R.string.advanced_group_engine)
        switch(R.string.ignore_sys_cursor, adv.ignoreSystemCursor)
        switch(R.string.ignore_system_window_insets, adv.ignoreSystemWindowInsets)

        section(R.string.advanced_group_backup)
        action(R.string.export_user_data) {
            val ctx = requireContext()
            val container = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(ctx.dp(24), ctx.dp(12), ctx.dp(24), ctx.dp(4))
            }
            val msgView = TextView(ctx).apply {
                setText(R.string.export_user_data_dialog_msg)
                textSize = 14f
            }
            val checkBox = CheckBox(ctx).apply {
                setText(R.string.export_include_clipboard)
                isChecked = true
                setPadding(0, ctx.dp(8), 0, 0)
            }
            container.addView(msgView)
            container.addView(checkBox)
            MaterialAlertDialogBuilder(ctx)
                .setTitle(R.string.export_user_data)
                .setView(container)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    exportIncludeClipboard = checkBox.isChecked
                    NonaEngineManager.flushUserStore()
                    exportTimestamp = System.currentTimeMillis()
                    exportLauncher.launch("nona-ime_${iso8601UTCDateTime(exportTimestamp)}.zip")
                }
                .show()
        }
        action(R.string.import_user_data) {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.import_user_data)
                .setMessage(R.string.confirm_import_user_data)
                .setPositiveButton(android.R.string.ok) { _, _ -> importLauncher.launch("application/zip") }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    companion object {
        private const val KEY_EXPORT_TIMESTAMP = "export_timestamp"
        private const val KEY_EXPORT_INCLUDE_CLIPBOARD = "export_include_clipboard"
    }
}
