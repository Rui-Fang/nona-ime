/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.data.theme

import android.content.res.Configuration
import online.rayf.nonaime.data.prefs.NonaPrefs
import online.rayf.nonaime.data.prefs.PrefGroup
import online.rayf.nonaime.utils.isDarkMode
import java.util.concurrent.CopyOnWriteArraySet

object ThemeManager {

    fun interface OnThemeChangeListener {
        fun onThemeChange(theme: Theme)
    }

    val BuiltinThemes = listOf(
        ThemePreset.PenguinLight,
        ThemePreset.PenguinDark,
        ThemePreset.PaperInkLight,
        ThemePreset.CharcoalInkDark,
        ThemePreset.PureWhite,
        ThemePreset.WarmSandLight,
        ThemePreset.EspressoDark,
        ThemePreset.CreamLight,
        ThemePreset.Retro9009,
        ThemePreset.CarbonOrange,
        ThemePreset.SageLight,
        ThemePreset.PineDark,
        ThemePreset.MistBlueLight,
        ThemePreset.TokyoNightDark,
        ThemePreset.LavenderLight,
        ThemePreset.RoseMistLight,
        ThemePreset.RosePineDark,
        ThemePreset.ObsidianGold,
        ThemePreset.CatppuccinLatte,
        ThemePreset.CatppuccinMocha,
        ThemePreset.DraculaDark,
        ThemePreset.SolarizedLight,
        ThemePreset.SolarizedDark,
        ThemePreset.IosLight,
        ThemePreset.IosDark,
        ThemePreset.PixelLight,
        ThemePreset.PixelDark,
        ThemePreset.MaterialLight,
        ThemePreset.MaterialDark,
        ThemePreset.NordLight,
        ThemePreset.NordDark,
        ThemePreset.WeChatLight,
        ThemePreset.WeChatDark,
        ThemePreset.DeepBlue,
        ThemePreset.Monokai,
        ThemePreset.AMOLEDBlack,
        ThemePreset.TransparentLight,
        ThemePreset.TransparentDark
    )

    val DefaultTheme = ThemePreset.PenguinDark

    val prefs: NonaPrefs.ThemeSettings
        get() = NonaPrefs.getInstance().theme

    private var monetThemes: List<Theme.Monet> = emptyList()
    private val customThemes: MutableList<Theme.Custom> = mutableListOf()

    private var _activeTheme: Theme = DefaultTheme
    var activeTheme: Theme
        get() = _activeTheme
        private set(value) {
            if (_activeTheme == value) return
            _activeTheme = value
            fireChange()
        }

    private var isDarkMode = false
    private val onChangeListeners = CopyOnWriteArraySet<OnThemeChangeListener>()

    fun getTheme(name: String): Theme? =
        customThemes.find { it.name == name }
            ?: monetThemes.find { it.name == name }
            ?: BuiltinThemes.find { it.name == name }

    fun getAllThemes(): List<Theme> = customThemes + monetThemes + BuiltinThemes

    fun refreshThemes() {
        customThemes.clear()
        customThemes.addAll(ThemeFilesManager.listThemes())
        activeTheme = evaluateActiveTheme()
    }

    fun addOnChangedListener(listener: OnThemeChangeListener) {
        onChangeListeners.add(listener)
    }

    fun removeOnChangedListener(listener: OnThemeChangeListener) {
        onChangeListeners.remove(listener)
    }

    private fun fireChange() {
        onChangeListeners.forEach { it.onThemeChange(_activeTheme) }
    }

    fun notifyFontChanged() {
        fireChange()
    }

    fun saveTheme(theme: Theme.Custom) {
        ThemeFilesManager.saveThemeFiles(theme)
        val idx = customThemes.indexOfFirst { it.name == theme.name }
        if (idx >= 0) customThemes[idx] = theme else customThemes.add(0, theme)
        if (activeTheme.name == theme.name) {
            activeTheme = theme
        }
    }

    fun deleteTheme(name: String) {
        customThemes.find { it.name == name }?.also {
            ThemeFilesManager.deleteThemeFiles(it)
            customThemes.remove(it)
        }
        if (activeTheme.name == name) {
            activeTheme = evaluateActiveTheme()
        }
    }

    fun setNormalModeTheme(theme: Theme) {
        _activeTheme = theme
        prefs.normalModeTheme.setValue(theme)
    }

    private fun evaluateActiveTheme(): Theme =
        if (prefs.followSystemDayNightTheme.getValue()) {
            if (isDarkMode) prefs.darkModeTheme.getValue() else prefs.lightModeTheme.getValue()
        } else {
            prefs.normalModeTheme.getValue()
        }

    private val onThemePrefsChange = PrefGroup.OnChangeListener { key ->
        if (key in prefs.dayNightModeKeys) {
            val evaluated = evaluateActiveTheme()
            if (_activeTheme != evaluated) {
                _activeTheme = evaluated
            }
            fireChange()
        } else {
            fireChange()
        }
    }

    fun init(configuration: Configuration) {
        isDarkMode = configuration.isDarkMode()
        monetThemes = listOf(ThemeMonet.getLight(), ThemeMonet.getDark())
        customThemes.clear()
        customThemes.addAll(ThemeFilesManager.listThemes())
        prefs.registerOnChangeListener(onThemePrefsChange)
        _activeTheme = evaluateActiveTheme()
    }

    fun onSystemPaletteChange(newConfig: Configuration) {
        isDarkMode = newConfig.isDarkMode()
        monetThemes = listOf(ThemeMonet.getLight(), ThemeMonet.getDark())
        activeTheme = evaluateActiveTheme()
    }
}
