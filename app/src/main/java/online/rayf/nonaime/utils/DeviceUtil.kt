/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2023-2026 Nona IME Contributors
 */
package online.rayf.nonaime.utils

import android.content.Context
import android.content.res.Configuration
import android.graphics.Point
import android.os.Build
import online.rayf.nonaime.BuildConfig

object DeviceUtil {
    val isMIUI: Boolean by lazy { getSystemProperty("ro.miui.ui.version.name").isNotEmpty() }
    val isHMOS: Boolean by lazy { getSystemProperty("hw_sc.build.platform.version").isNotEmpty() }
    val isSamsungOneUI: Boolean by lazy {
        runCatching {
            Build.VERSION::class.java.getDeclaredField("SEM_PLATFORM_INT").getInt(null) > 90000
        }.getOrDefault(false)
    }
    val isVivoOriginOS: Boolean by lazy { getSystemProperty("ro.vivo.os.version").isNotEmpty() }
    val isHonorMagicOS: Boolean by lazy { getSystemProperty("ro.magic.systemversion").isNotEmpty() }
    val isFlyme: Boolean by lazy { Build.DISPLAY.lowercase().contains("flyme") }
}

object DeviceInfo {
    fun get(context: Context): String = buildString {
        appendLine("--------- Device Info")
        appendLine("OS Name: ${Build.DISPLAY}")
        appendLine("OS Version: ${System.getProperty("os.version")} (${Build.VERSION.INCREMENTAL})")
        appendLine("OS API Level: ${Build.VERSION.SDK_INT}")
        appendLine("Device: ${Build.DEVICE}")
        appendLine("Model (product): ${Build.MODEL} (${Build.PRODUCT})")
        appendLine("Manufacturer: ${Build.MANUFACTURER}")
        appendLine("Tags: ${Build.TAGS}")
        @Suppress("DEPRECATION")
        val size = Point().also {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                context.display
            } else {
                context.windowManager.defaultDisplay
            }?.getRealSize(it)
        }
        appendLine("Screen Size: ${size.x} x ${size.y}")
        appendLine("Screen Density: ${context.resources.displayMetrics.density}")
        appendLine(
            "Screen orientation: ${
                when (context.resources.configuration.orientation) {
                    Configuration.ORIENTATION_PORTRAIT -> "Portrait"
                    Configuration.ORIENTATION_LANDSCAPE -> "Landscape"
                    Configuration.ORIENTATION_UNDEFINED -> "Undefined"
                    else -> "Unknown"
                }
            }"
        )
        appendLine("--------- Package Info")
        val pkgInfo = context.packageManager.getPackageInfo(context.packageName, 0)
        appendLine("Package Name: ${pkgInfo.packageName}")
        appendLine("Version Code: ${pkgInfo.versionCodeCompat}")
        appendLine("Version Name: ${pkgInfo.versionName}")
        appendLine("--------- Build Info")
        appendLine("Build Type: ${BuildConfig.BUILD_TYPE}")
        appendLine("Build Time: ${iso8601UTCDateTime(BuildConfig.BUILD_TIME)}")
        appendLine("Build Git Hash: ${BuildConfig.BUILD_GIT_HASH}")
    }
}
