/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.ui.main

import android.os.Bundle
import android.os.Debug
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.rayf.nonaime.R
import online.rayf.nonaime.data.clipboard.ClipboardManager
import online.rayf.nonaime.data.prefs.NonaPrefs
import online.rayf.nonaime.engine.NonaEngineManager
import online.rayf.nonaime.ui.common.SettingsScreenFragment
import online.rayf.nonaime.ui.common.withLoadingDialog
import online.rayf.nonaime.utils.iso8601UTCDateTime
import online.rayf.nonaime.utils.setupForest
import online.rayf.nonaime.utils.startActivity
import online.rayf.nonaime.utils.toast
import timber.log.Timber
import java.io.File

class DeveloperFragment : SettingsScreenFragment() {

    private var hprofFilePath: String? = null
    private lateinit var launcher: ActivityResultLauncher<String>

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        hprofFilePath?.let { outState.putString(KEY_HPROF_PATH, it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hprofFilePath = savedInstanceState?.getString(KEY_HPROF_PATH)
        launcher = registerForActivityResult(CreateDocument("application/octet-stream")) { uri ->
            val file = hprofFilePath?.let { File(it) }
            hprofFilePath = null
            if (uri == null || file == null || !file.isFile) {
                file?.delete()
                return@registerForActivityResult
            }
            val ctx = requireContext()
            lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        ctx.contentResolver.openOutputStream(uri)?.use { o ->
                            file.inputStream().use { i -> i.copyTo(o) }
                        } ?: throw IllegalStateException("Cannot open output stream")
                    }
                    ctx.toast(R.string.done)
                } catch (e: Exception) {
                    ctx.toast(e)
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) {
                        file.delete()
                    }
                }
            }
        }
    }

    override fun SettingsBuilder.buildScreen() {
        val ctx = context
        section(R.string.developer)
        action(R.string.real_time_logs) {
            startActivity<LogActivity>()
        }
        switch(R.string.verbose_log, NonaPrefs.getInstance().internal.verboseLog) { verbose ->
            Timber.setupForest(verbose)
        }
        action(R.string.restart_fcitx_instance) {
            MaterialAlertDialogBuilder(ctx)
                .setTitle(R.string.restart_fcitx_instance)
                .setMessage(R.string.restart_fcitx_instance_confirm)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) {
                            NonaEngineManager.shutdown()
                            NonaEngineManager.ensureInitialized(ctx.applicationContext)
                        }
                        ctx.toast(R.string.done)
                    }
                }
                .show()
        }
        action(R.string.clear_clb_db) {
            MaterialAlertDialogBuilder(ctx)
                .setTitle(R.string.clear_clb_db)
                .setMessage(R.string.clear_clp_db_confirm)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) { ClipboardManager.nukeTable() }
                        ctx.toast(R.string.done)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
        action(R.string.capture_heap_dump) {
            val fileName = "${ctx.packageName}_${iso8601UTCDateTime()}.hprof"
            val outFile = ctx.cacheDir.resolve(fileName)
            lifecycleScope.withLoadingDialog(ctx) {
                try {
                    withContext(Dispatchers.IO) {
                        System.gc()
                        Debug.dumpHprofData(outFile.absolutePath)
                    }
                    hprofFilePath = outFile.absolutePath
                    launcher.launch(fileName)
                } catch (e: Exception) {
                    outFile.delete()
                    ctx.toast(e)
                }
            }
        }
    }

    companion object {
        private const val KEY_HPROF_PATH = "hprof_file_path"
    }
}
