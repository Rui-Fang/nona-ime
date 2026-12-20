/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.utils

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.view.inputmethod.InputMethodInfo
import android.view.inputmethod.InputMethodSubtype
import online.rayf.nonaime.BuildConfig
import online.rayf.nonaime.input.NonaInputMethodService

object InputMethodUtil {

    @JvmField
    val serviceName: String = NonaInputMethodService::class.java.name

    @JvmField
    val componentName: String =
        ComponentName(appContext, NonaInputMethodService::class.java).flattenToShortString()

    fun isEnabled(): Boolean =
        appContext.inputMethodManager.enabledInputMethodList.any {
            it.packageName == BuildConfig.APPLICATION_ID && it.serviceName == serviceName
        }

    fun isSelected(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        appContext.inputMethodManager.currentInputMethodInfo?.let {
            it.packageName == BuildConfig.APPLICATION_ID && it.serviceName == serviceName
        } ?: false
    } else {
        getSecureSettings<String>(Settings.Secure.DEFAULT_INPUT_METHOD) == componentName
    }

    fun startSettingsActivity(context: Context) =
        context.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })

    fun showPicker() = appContext.inputMethodManager.showInputMethodPicker()

    fun listVoiceInputMethods(): List<Pair<InputMethodInfo, InputMethodSubtype>> =
        appContext.inputMethodManager.enabledInputMethodList.mapNotNull { info ->
            info.firstVoiceSubtype()?.let { info to it }
        }

    private val preferredGoogleVoicePackages = setOf(
        "com.google.android.tts",
        "com.google.android.googlequicksearchbox",
        "com.google.android.inputmethod.latin"
    )

    fun findVoiceSubtype(id: String): Pair<String, InputMethodSubtype>? {
        val inputMethods = appContext.inputMethodManager.enabledInputMethodList
        if (inputMethods.isEmpty()) return null
        var googleMatch: Pair<String, InputMethodSubtype>? = null
        var firstMatch: Pair<String, InputMethodSubtype>? = null
        for (info in inputMethods) {
            val voiceSubtype = info.firstVoiceSubtype() ?: continue
            if (id.isNotEmpty() && info.id == id) {
                return id to voiceSubtype
            }
            if (googleMatch == null && info.packageName in preferredGoogleVoicePackages) {
                googleMatch = info.id to voiceSubtype
            }
            if (firstMatch == null) {
                firstMatch = info.id to voiceSubtype
            }
        }
        return googleMatch ?: firstMatch
    }

    fun switchInputMethod(
        service: NonaInputMethodService,
        id: String,
        subtype: InputMethodSubtype
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            service.switchInputMethod(id, subtype)
        } else {
            @Suppress("DEPRECATION")
            appContext.inputMethodManager
                .setInputMethodAndSubtype(service.window.window!!.attributes.token, id, subtype)
        }
    }
}
