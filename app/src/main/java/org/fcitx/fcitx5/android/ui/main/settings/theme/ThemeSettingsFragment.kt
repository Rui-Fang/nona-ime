/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.os.Bundle
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreference
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreference
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceFragment
import org.fcitx.fcitx5.android.data.theme.FontManager
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.ui.common.ThemeSelectPreference
import org.fcitx.fcitx5.android.ui.common.withLoadingDialog
import org.fcitx.fcitx5.android.utils.queryFileName
import org.fcitx.fcitx5.android.utils.setup
import org.fcitx.fcitx5.android.utils.toast

class ThemeSettingsFragment : ManagedPreferenceFragment(ThemeManager.prefs) {

    private val followSystemDayNightTheme = ThemeManager.prefs.followSystemDayNightTheme
    private val customFontNamePref = ThemeManager.prefs.customFontName

    private var resumed = false

    private lateinit var switchPreference: SwitchPreference
    private var fontPreference: Preference? = null
    private lateinit var fontPickerLauncher: ActivityResultLauncher<Array<String>>

    // sync SwitchPreference's state when `followSystemDayNightTheme` changed in ThemeListFragment
    private val listener = ManagedPreference.OnChangeListener<Boolean> { _, v ->
        if (resumed) return@OnChangeListener
        switchPreference.isChecked = v
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        followSystemDayNightTheme.registerOnChangeListener(listener)
        fontPickerLauncher =
            registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri == null) return@registerForActivityResult
                val ctx = requireContext()
                val cr = ctx.contentResolver
                lifecycleScope.withLoadingDialog(ctx) {
                    val fileName = cr.queryFileName(uri) ?: "custom_font.ttf"
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            cr.openInputStream(uri)?.use { stream ->
                                FontManager.importFont(stream, fileName).getOrThrow()
                            } ?: error("Cannot open font stream")
                        }
                    }
                    result.onSuccess { importedName ->
                        customFontNamePref.setValue(importedName)
                        updateFontPreferenceSummary()
                    }.onFailure {
                        ctx.toast(R.string.custom_keyboard_font_invalid)
                    }
                }
            }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        super.onCreatePreferences(savedInstanceState, rootKey)
        switchPreference = findPreference(followSystemDayNightTheme.key)!!
    }

    override fun onPreferenceUiCreated(screen: PreferenceScreen) {
        val ctx = screen.context
        val tp = ThemeManager.prefs

        val byKey = LinkedHashMap<String, Preference>()
        for (i in 0 until screen.preferenceCount) {
            val p = screen.getPreference(i)
            byKey[p.key ?: "anon_$i"] = p
        }
        screen.removeAll()

        val fontPref = Preference(ctx).apply {
            key = CUSTOM_FONT_PREF_KEY
            setup(
                title = ctx.getString(R.string.custom_keyboard_font),
                summary = buildFontSummary(),
                onClick = ::onFontPreferenceClick
            )
        }
        fontPreference = fontPref
        byKey[CUSTOM_FONT_PREF_KEY] = fontPref

        fun addGroup(@StringRes titleRes: Int, keys: List<String>) {
            val picked = keys.mapNotNull { byKey.remove(it) }
            if (picked.isEmpty()) return
            val cat = PreferenceCategory(ctx).apply {
                setTitle(titleRes)
                isIconSpaceReserved = false
            }
            screen.addPreference(cat)
            picked.forEachIndexed { idx, pref ->
                pref.order = idx
                cat.addPreference(pref)
            }
        }

        addGroup(
            R.string.theme_group_appearance,
            listOf(
                tp.followSystemDayNightTheme.key,
                tp.lightModeTheme.key,
                tp.darkModeTheme.key,
                CUSTOM_FONT_PREF_KEY
            )
        )

        addGroup(
            R.string.theme_group_keys,
            listOf(
                tp.keyBorder.key,
                tp.keyBorderStroke.key,
                tp.keyRippleEffect.key,
                tp.keyRadius.key,
                tp.keyHorizontalMargin.key,
                tp.keyVerticalMargin.key
            )
        )

        addGroup(
            R.string.theme_group_other,
            listOf(
                tp.punctuationPosition.key,
                tp.textEditingButtonRadius.key,
                tp.clipboardEntryRadius.key,
                tp.navbarBackground.key
            )
        )

        if (byKey.isNotEmpty()) {
            val rest = PreferenceCategory(ctx).apply {
                setTitle(R.string.settings_cat_other)
                isIconSpaceReserved = false
            }
            screen.addPreference(rest)
            byKey.values.forEachIndexed { idx, pref ->
                pref.order = idx
                rest.addPreference(pref)
            }
        }
    }

    private fun buildFontSummary(): String {
        val name = customFontNamePref.getValue()
        return if (name.isNotBlank() && FontManager.hasCustomFont()) {
            name
        } else {
            getString(R.string.custom_keyboard_font_default)
        }
    }

    private fun updateFontPreferenceSummary() {
        fontPreference?.summary = buildFontSummary()
    }

    private fun onFontPreferenceClick() {
        val ctx = requireContext()
        if (!FontManager.hasCustomFont()) {
            launchFontPicker()
            return
        }
        val actions = arrayOf(
            getString(R.string.custom_keyboard_font_choose),
            getString(R.string.custom_keyboard_font_reset)
        )
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.custom_keyboard_font)
            .setNegativeButton(android.R.string.cancel, null)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> launchFontPicker()
                    1 -> {
                        FontManager.clearCustomFont()
                        customFontNamePref.setValue("")
                        updateFontPreferenceSummary()
                    }
                }
            }
            .show()
    }

    private fun launchFontPicker() {
        fontPickerLauncher.launch(arrayOf("font/*", "application/octet-stream", "*/*"))
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        updateFontPreferenceSummary()
        findPreference<ThemeSelectPreference>(ThemeManager.prefs.lightModeTheme.key)?.refreshSummary()
        findPreference<ThemeSelectPreference>(ThemeManager.prefs.darkModeTheme.key)?.refreshSummary()
    }

    override fun onPause() {
        super.onPause()
        resumed = false
    }

    override fun onDestroyView() {
        fontPreference = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        followSystemDayNightTheme.unregisterOnChangeListener(listener)
        super.onDestroy()
    }

    companion object {
        private const val CUSTOM_FONT_PREF_KEY = "custom_keyboard_font_action"
    }
}
