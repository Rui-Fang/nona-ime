/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.utils

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.view.inputmethod.InputMethodInfo
import android.view.inputmethod.InputMethodSubtype
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.input.FcitxInputMethodService

object InputMethodUtil {

    @JvmField
    val serviceName: String = FcitxInputMethodService::class.java.name

    @JvmField
    val componentName: String =
        ComponentName(appContext, FcitxInputMethodService::class.java).flattenToShortString()

    fun isEnabled(): Boolean {
        return appContext.inputMethodManager.enabledInputMethodList.any {
            it.packageName == BuildConfig.APPLICATION_ID && it.serviceName == serviceName
        }
    }

    fun isSelected(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            appContext.inputMethodManager.currentInputMethodInfo?.let {
                it.packageName == BuildConfig.APPLICATION_ID && it.serviceName == serviceName
            } ?: false
        } else {
            getSecureSettings<String>(Settings.Secure.DEFAULT_INPUT_METHOD) == componentName
        }
    }

    fun startSettingsActivity(context: Context) =
        context.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })

    fun showPicker() = appContext.inputMethodManager.showInputMethodPicker()

    fun listVoiceInputMethods(): List<Pair<InputMethodInfo, InputMethodSubtype>> {
        return appContext.inputMethodManager.enabledInputMethodList
            .mapNotNull { info ->
                info.firstVoiceSubtype()?.let { info to it }
            }
    }

    private val preferredGoogleVoicePackages = setOf(
        "com.google.android.tts",
        "com.google.android.googlequicksearchbox",
        "com.google.android.inputmethod.latin"
    )

    /**
     * Find input method with `"voice"` subtype, preferring one with [id] (or Google Voice Typing).
     */
    fun findVoiceSubtype(id: String): Pair<String, InputMethodSubtype>? {
        val inputMethods = appContext.inputMethodManager.enabledInputMethodList
        if (inputMethods.isEmpty()) return null
        var googleId: String? = null
        var googleSubtype: InputMethodSubtype? = null
        var firstId: String? = null
        var firstSubtype: InputMethodSubtype? = null
        inputMethods.forEach {
            val voiceSubtype = it.firstVoiceSubtype() ?: return@forEach
            if (id.isNotEmpty() && it.id == id) {
                return id to voiceSubtype
            }
            if (googleId == null && it.packageName in preferredGoogleVoicePackages) {
                googleId = it.id
                googleSubtype = voiceSubtype
            }
            if (firstId == null) {
                firstId = it.id
                firstSubtype = voiceSubtype
            }
        }
        if (googleId != null && googleSubtype != null) {
            return googleId!! to googleSubtype!!
        }
        if (firstId != null && firstSubtype != null) {
            return firstId!! to firstSubtype!!
        }
        return null
    }

    fun switchInputMethod(
        service: FcitxInputMethodService,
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