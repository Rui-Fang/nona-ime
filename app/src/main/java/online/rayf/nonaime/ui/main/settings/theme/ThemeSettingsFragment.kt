/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.ui.main.settings.theme

import android.os.Build
import android.os.Bundle
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import online.rayf.nonaime.R
import online.rayf.nonaime.data.prefs.NavbarBackground
import online.rayf.nonaime.data.prefs.Pref
import online.rayf.nonaime.data.theme.FontManager
import online.rayf.nonaime.data.theme.ThemeManager
import online.rayf.nonaime.ui.common.SettingsScreenFragment
import online.rayf.nonaime.ui.common.withLoadingDialog
import online.rayf.nonaime.utils.queryFileName
import online.rayf.nonaime.utils.toast

class ThemeSettingsFragment : SettingsScreenFragment() {

    private lateinit var fontPickerLauncher: ActivityResultLauncher<Array<String>>

    private val followSystemListener = Pref.OnChangeListener<Boolean> { _, _ ->
        if (isAdded) refreshScreen()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemeManager.prefs.followSystemDayNightTheme.registerOnChangeListener(followSystemListener)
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
                        ThemeManager.prefs.customFontName.setValue(importedName)
                        ThemeManager.notifyFontChanged()
                        if (isAdded) refreshScreen()
                    }.onFailure {
                        ctx.toast(R.string.custom_keyboard_font_invalid)
                    }
                }
            }
    }

    override fun onDestroy() {
        ThemeManager.prefs.followSystemDayNightTheme.unregisterOnChangeListener(followSystemListener)
        super.onDestroy()
    }

    private fun buildFontSummary(): String {
        val name = ThemeManager.prefs.customFontName.getValue()
        return if (name.isNotBlank() && FontManager.hasCustomFont()) name
        else getString(R.string.custom_keyboard_font_default)
    }

    private fun onFontClick() {
        val ctx = requireContext()
        if (!FontManager.hasCustomFont()) {
            fontPickerLauncher.launch(arrayOf("font/*", "application/octet-stream", "*/*"))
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
                    0 -> fontPickerLauncher.launch(arrayOf("font/*", "application/octet-stream", "*/*"))
                    1 -> {
                        FontManager.clearCustomFont()
                        ThemeManager.prefs.customFontName.setValue("")
                        ThemeManager.notifyFontChanged()
                        refreshScreen()
                    }
                }
            }
            .show()
    }

    override fun SettingsBuilder.buildScreen() {
        val tp = ThemeManager.prefs

        section(R.string.theme_group_appearance)
        switch(
            R.string.follow_system_day_night_theme,
            tp.followSystemDayNightTheme,
            R.string.follow_system_day_night_theme_summary
        )
        if (tp.followSystemDayNightTheme.getValue()) {
            themeChoice(R.string.light_mode_theme, tp.lightModeTheme)
            themeChoice(R.string.dark_mode_theme, tp.darkModeTheme)
        }
        action(R.string.custom_keyboard_font, summaryText = buildFontSummary()) {
            onFontClick()
        }

        section(R.string.theme_group_keys)
        switch(R.string.key_border, tp.keyBorder)
        if (tp.keyBorder.getValue()) {
            switch(R.string.key_border_stroke, tp.keyBorderStroke)
        }
        slider(R.string.key_radius, tp.keyRadius)
        twinSlider(
            R.string.key_horizontal_margin,
            R.string.portrait, tp.keyHorizontalMargin,
            R.string.landscape, tp.keyHorizontalMarginLandscape
        )
        twinSlider(
            R.string.key_vertical_margin,
            R.string.portrait, tp.keyVerticalMargin,
            R.string.landscape, tp.keyVerticalMarginLandscape
        )

        section(R.string.theme_group_other)
        slider(R.string.text_editing_button_radius, tp.textEditingButtonRadius)
        slider(R.string.clipboard_entry_radius, tp.clipboardEntryRadius)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            enumChoice(R.string.navbar_background, tp.navbarBackground, NavbarBackground.entries)
        }
    }
}
