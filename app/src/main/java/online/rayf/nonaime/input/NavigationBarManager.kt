/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2024-2025 Fcitx5 for Android Contributors
 */

package online.rayf.nonaime.input

import android.graphics.Color
import android.os.Build
import android.view.Window
import androidx.annotation.ColorInt
import androidx.core.view.WindowCompat
import online.rayf.nonaime.data.theme.Theme
import online.rayf.nonaime.data.theme.ThemeManager
import online.rayf.nonaime.data.prefs.NavbarBackground
import online.rayf.nonaime.utils.DeviceUtil

class NavigationBarManager {

    private val keyBorder by ThemeManager.prefs.keyBorder
    private val navbarBackground by ThemeManager.prefs.navbarBackground

    private var shouldUpdateNavbarForeground = false
    private var shouldUpdateNavbarBackground = false
    private var lastWindowHash = 0
    private var lastDecorFits: Boolean? = null
    private var lastEnforceContrast: Boolean? = null
    private var lastLightNav: Boolean? = null
    private var lastNavColor: Int? = null

    private fun Window.useSystemNavbarBackground(enabled: Boolean): Boolean {
        // On Android 15+ (SDK 35+), edge-to-edge is enforced; explicitly disable decorFitsSystemWindows
        // so IME views consistently receive navigation bar window insets (except One UI 7).
        val target = when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM -> enabled
            !DeviceUtil.isSamsungOneUI -> false
            else -> return false
        }
        if (lastDecorFits == target) return false
        lastDecorFits = target
        WindowCompat.setDecorFitsSystemWindows(this, target)
        return true
    }

    private fun Window.setNavbarBackgroundColor(@ColorInt color: Int): Boolean {
        if (lastNavColor == color) return false
        lastNavColor = color
        /**
         * Why on earth does it deprecated? It says
         * https://android.googlesource.com/platform/frameworks/base/+/refs/tags/android-15.0.0_r3/core/java/android/view/Window.java#2720
         * "If the app targets VANILLA_ICE_CREAM or above, the color will be transparent and cannot be changed"
         * but it's only true on 35+. Older versions still need this.
         */
        @Suppress("DEPRECATION")
        navigationBarColor = color
        return true
    }

    private fun Window.enforceNavbarContrast(enforced: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        if (lastEnforceContrast == enforced) return false
        lastEnforceContrast = enforced
        isNavigationBarContrastEnforced = enforced
        return true
    }

    private fun evaluateWithVirtualKeyboard(window: Window): Boolean {
        var changed = false
        when (navbarBackground) {
            NavbarBackground.None -> {
                shouldUpdateNavbarForeground = false
                shouldUpdateNavbarBackground = false
                if (window.useSystemNavbarBackground(true)) changed = true
                if (window.enforceNavbarContrast(true)) changed = true
            }
            NavbarBackground.ColorOnly -> {
                shouldUpdateNavbarForeground = true
                shouldUpdateNavbarBackground = true
                if (window.useSystemNavbarBackground(true)) changed = true
                if (window.enforceNavbarContrast(false)) changed = true
            }
            NavbarBackground.Full -> {
                shouldUpdateNavbarForeground = true
                shouldUpdateNavbarBackground = false
                if (window.useSystemNavbarBackground(false)) changed = true
                if (window.setNavbarBackgroundColor(Color.TRANSPARENT)) changed = true
                if (window.enforceNavbarContrast(false)) changed = true
                // it seems One UI 7.0 (Android 15) does not allow drawing behind navbar
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM && DeviceUtil.isSamsungOneUI) {
                    shouldUpdateNavbarBackground = true
                }
            }
        }
        return changed
    }

    fun evaluate(window: Window, isVirtualKeyboard: Boolean): Boolean {
        val wh = System.identityHashCode(window)
        if (wh != lastWindowHash) {
            lastWindowHash = wh
            lastDecorFits = null
            lastEnforceContrast = null
            lastLightNav = null
            lastNavColor = null
        }
        var changed = false
        if (isVirtualKeyboard) {
            if (evaluateWithVirtualKeyboard(window)) changed = true
        } else {
            // always color navbar to avoid CandidatesView being drawn behind it
            shouldUpdateNavbarForeground = true
            shouldUpdateNavbarBackground = true
            if (window.useSystemNavbarBackground(true)) changed = true
            if (window.enforceNavbarContrast(false)) changed = true
        }
        if (update(window)) changed = true
        return changed
    }

    private fun update(window: Window): Boolean {
        var changed = false
        val theme = ThemeManager.activeTheme
        if (shouldUpdateNavbarForeground) {
            val wantLight = !theme.isDark
            if (lastLightNav != wantLight) {
                lastLightNav = wantLight
                WindowCompat.getInsetsController(window, window.decorView)
                    .isAppearanceLightNavigationBars = wantLight
                changed = true
            }
        }
        if (shouldUpdateNavbarBackground) {
            val targetColor = if (!keyBorder && theme is Theme.Builtin) theme.keyboardColor else theme.backgroundColor
            if (window.setNavbarBackgroundColor(targetColor)) changed = true
        }
        return changed
    }
}
