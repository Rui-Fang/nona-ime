/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.ui.main

import android.os.Bundle
import android.view.Menu
import android.view.ViewGroup
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.rayf.nonaime.NonaApplication
import online.rayf.nonaime.R
import online.rayf.nonaime.databinding.ActivityLogBinding
import online.rayf.nonaime.ui.main.log.LogView
import online.rayf.nonaime.utils.DeviceInfo
import online.rayf.nonaime.utils.Logcat
import online.rayf.nonaime.utils.iso8601UTCDateTime
import online.rayf.nonaime.utils.item
import online.rayf.nonaime.utils.m3Color
import online.rayf.nonaime.utils.toast

class LogActivity : AppCompatActivity() {

    private var fromCrash = false
    private lateinit var launcher: ActivityResultLauncher<String>
    private lateinit var logView: LogView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val binding = ActivityLogBinding.inflate(layoutInflater)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, windowInsets ->
            val statusBars = windowInsets.getInsets(WindowInsetsCompat.Type.statusBars())
            val navBars = windowInsets.getInsets(WindowInsetsCompat.Type.navigationBars())
            binding.root.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                leftMargin = navBars.left
                rightMargin = navBars.right
            }
            binding.toolbar.updatePadding(top = statusBars.top)
            binding.logView.setBottomPadding(navBars.bottom)
            windowInsets
        }
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        logView = binding.logView
        if (intent.hasExtra(FROM_CRASH)) {
            fromCrash = true
            supportActionBar?.setTitle(R.string.crash_logs)
            if (savedInstanceState == null) {
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.app_crash)
                    .setMessage(R.string.app_crash_message)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
            logView.append("--------- Crash stacktrace")
            logView.append(intent.getStringExtra(CRASH_STACK_TRACE) ?: "<empty>")
            logView.setLogcat(Logcat(NonaApplication.getLastPid()))
        } else {
            supportActionBar?.setDisplayHomeAsUpEnabled(true)
            supportActionBar?.setTitle(R.string.real_time_logs)
            logView.setLogcat(Logcat())
        }
        launcher = registerForActivityResult(CreateDocument("text/plain")) { uri ->
            if (uri == null) return@registerForActivityResult
            // Snapshot deviceInfo and log entries on Main thread to avoid ConcurrentModificationException
            val deviceInfo = DeviceInfo.get(this@LogActivity)
            val logSnapshot = logView.currentLog
            lifecycleScope.launch {
                runCatching {
                    withContext(Dispatchers.IO) {
                        contentResolver.openOutputStream(uri)?.use { stream ->
                            stream.bufferedWriter().use { writer ->
                                writer.write(deviceInfo)
                                writer.write(logSnapshot)
                            }
                        } ?: throw IllegalStateException("Cannot open log export stream")
                    }
                }.let { toast(it) }
            }
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        val iconTint = m3Color(com.google.android.material.R.attr.colorOnSurfaceVariant)
        if (!fromCrash) {
            menu.item(R.string.clear, R.drawable.ic_baseline_delete_24, iconTint, true) {
                logView.clear()
            }
        }
        menu.item(R.string.export, R.drawable.ic_baseline_save_24, iconTint, true) {
            launcher.launch("$packageName-${iso8601UTCDateTime()}.txt")
        }
        return true
    }

    companion object {
        const val FROM_CRASH = "from_crash"
        const val CRASH_STACK_TRACE = "crash_stack_trace"
    }
}
