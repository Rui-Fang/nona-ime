package org.fcitx.fcitx5.android.ui.main.settings.behavior

import android.os.Bundle
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceScreen
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.UserDataManager
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceFragment
import org.fcitx.fcitx5.android.engine.NonaEngineManager
import org.fcitx.fcitx5.android.ui.common.withLoadingDialog
import org.fcitx.fcitx5.android.utils.AppUtil
import org.fcitx.fcitx5.android.utils.addPreference
import org.fcitx.fcitx5.android.utils.formatDateTime
import org.fcitx.fcitx5.android.utils.importErrorDialog
import org.fcitx.fcitx5.android.utils.iso8601UTCDateTime
import org.fcitx.fcitx5.android.utils.queryFileName
import org.fcitx.fcitx5.android.utils.toast
import splitties.dimensions.dp

class AdvancedSettingsFragment : ManagedPreferenceFragment(AppPrefs.getInstance().advanced) {

    private var exportTimestamp = System.currentTimeMillis()
    private var exportIncludeClipboard = true

    private lateinit var exportLauncher: ActivityResultLauncher<String>
    private lateinit var importLauncher: ActivityResultLauncher<String>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        importLauncher =
            registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
                if (uri == null) return@registerForActivityResult
                val ctx = requireContext()
                val cr = ctx.contentResolver
                lifecycleScope.withLoadingDialog(ctx) {
                    val name = cr.queryFileName(uri) ?: return@withLoadingDialog
                    if (!name.endsWith(".zip")) {
                        ctx.importErrorDialog(R.string.exception_user_data_filename, name)
                        return@withLoadingDialog
                    }
                    try {
                        NonaEngineManager.shutdown()
                        val metadata = withContext(Dispatchers.IO) {
                            val inputStream = cr.openInputStream(uri)!!
                            UserDataManager.import(inputStream).getOrThrow()
                        }
                        AppUtil.showRestartNotification(ctx)
                        val exportTime = formatDateTime(metadata.exportTime)
                        ctx.toast(getString(R.string.user_data_imported, exportTime))
                        lifecycleScope.launch {
                            delay(400L)
                            AppUtil.exit()
                        }
                    } catch (e: Exception) {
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
                            val outputStream = ctx.contentResolver.openOutputStream(uri)!!
                            UserDataManager.export(
                                outputStream,
                                exportTimestamp,
                                includeClipboard = exportIncludeClipboard
                            ).getOrThrow()
                        }
                    } catch (e: Exception) {
                        ctx.toast(e)
                    }
                }
            }
    }

    override fun onPreferenceUiCreated(screen: PreferenceScreen) {
        val ctx = requireContext()
        val existing = ArrayList<Preference>(screen.preferenceCount)
        for (i in 0 until screen.preferenceCount) {
            existing.add(screen.getPreference(i))
        }
        screen.removeAll()

        val engineCat = PreferenceCategory(ctx).apply {
            setTitle(R.string.advanced_group_engine)
            isIconSpaceReserved = false
        }
        screen.addPreference(engineCat)
        existing.forEach { engineCat.addPreference(it) }

        val backupCat = PreferenceCategory(ctx).apply {
            setTitle(R.string.advanced_group_backup)
            isIconSpaceReserved = false
        }
        screen.addPreference(backupCat)
        backupCat.addPreference(R.string.export_user_data) {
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
        backupCat.addPreference(R.string.import_user_data) {
            MaterialAlertDialogBuilder(ctx)
                .setTitle(R.string.import_user_data)
                .setMessage(R.string.confirm_import_user_data)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    importLauncher.launch("application/zip")
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }
}
