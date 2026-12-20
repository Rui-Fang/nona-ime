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
import online.rayf.nonaime.utils.iso8601UTCDateTime
import online.rayf.nonaime.utils.setupForest
import online.rayf.nonaime.utils.startActivity
import online.rayf.nonaime.utils.toast
import timber.log.Timber
import java.io.File

class DeveloperFragment : SettingsScreenFragment() {

    private lateinit var hprofFile: File
    private lateinit var launcher: ActivityResultLauncher<String>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launcher = registerForActivityResult(CreateDocument("application/octet-stream")) { uri ->
            if (uri == null) {
                hprofFile.delete()
                return@registerForActivityResult
            }
            val ctx = requireContext()
            lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        ctx.contentResolver.openOutputStream(uri)!!.use { o ->
                            hprofFile.inputStream().use { i -> i.copyTo(o) }
                        }
                    }
                } catch (e: Exception) {
                    ctx.toast(e)
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) {
                        hprofFile.delete()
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
            hprofFile = ctx.cacheDir.resolve(fileName)
            System.gc()
            Debug.dumpHprofData(hprofFile.absolutePath)
            launcher.launch(fileName)
        }
    }
}
