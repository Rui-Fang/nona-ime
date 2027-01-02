/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.data

import android.media.AudioManager
import java.util.concurrent.Executors
import android.os.Build
import android.os.VibrationEffect
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import online.rayf.nonaime.R
import online.rayf.nonaime.data.prefs.LabeledEnum
import online.rayf.nonaime.data.prefs.NonaPrefs
import online.rayf.nonaime.utils.appContext
import online.rayf.nonaime.utils.audioManager
import online.rayf.nonaime.utils.getSystemSettings
import online.rayf.nonaime.utils.vibrator

object InputFeedbacks {

    enum class InputFeedbackMode(override val stringRes: Int) : LabeledEnum {
        FollowingSystem(R.string.following_system_settings),
        Enabled(R.string.enabled),
        Disabled(R.string.disabled)
    }

    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "nona-feedback-io").apply { isDaemon = true }
    }

    fun syncSystemPrefsAsync() = executor.execute { syncSystemPrefs() }

    fun warmupAsync() = executor.execute {
        runCatching {
            vibrator
            hasAmplitudeControl
            audioManager
        }
        syncSystemPrefs()
    }

    @Volatile private var systemSoundEffects = false
    @Volatile private var systemHapticFeedback = false

    fun syncSystemPrefs() {
        systemSoundEffects = runCatching {
            getSystemSettings<Int>(Settings.System.SOUND_EFFECTS_ENABLED) == 1
        }.getOrDefault(false)
        @Suppress("DEPRECATION")
        systemHapticFeedback = runCatching {
            getSystemSettings<Int>(Settings.System.HAPTIC_FEEDBACK_ENABLED) == 1
        }.getOrDefault(false)
    }

    private val keyboardPrefs get() = NonaPrefs.getInstance().keyboard

    private val vibrator by lazy { appContext.vibrator }
    private val audioManager by lazy { appContext.audioManager }
    private val hasAmplitudeControl by lazy {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            runCatching { vibrator.hasAmplitudeControl() }.getOrDefault(false)
    }

    fun hapticFeedback(view: View, longPress: Boolean = false, keyUp: Boolean = false) {
        val mode = keyboardPrefs.hapticOnKeyPress.getValue()
        when (mode) {
            InputFeedbackMode.Enabled -> {}
            InputFeedbackMode.Disabled -> return
            InputFeedbackMode.FollowingSystem -> if (!systemHapticFeedback) return
        }
        if (keyUp && !keyboardPrefs.hapticOnKeyUp.getValue()) return

        val duration: Long
        val amplitude: Int
        val hfc: Int
        if (longPress) {
            duration = keyboardPrefs.buttonLongPressVibrationMilliseconds.getValue().toLong()
            amplitude = keyboardPrefs.buttonLongPressVibrationAmplitude.getValue()
            hfc = HapticFeedbackConstants.LONG_PRESS
        } else {
            duration = keyboardPrefs.buttonPressVibrationMilliseconds.getValue().toLong()
            amplitude = keyboardPrefs.buttonPressVibrationAmplitude.getValue()
            hfc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 && keyUp) {
                HapticFeedbackConstants.KEYBOARD_RELEASE
            } else {
                HapticFeedbackConstants.KEYBOARD_TAP
            }
        }

        runCatching {
            if (duration > 0L) {
                if (hasAmplitudeControl && amplitude in 1..255 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator.vibrate(VibrationEffect.createOneShot(duration, amplitude))
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator.vibrate(VibrationEffect.createOneShot(duration, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    vibrator.vibrate(duration)
                }
            } else {
                var flags = HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING
                if (mode == InputFeedbackMode.Enabled) {
                    @Suppress("DEPRECATION")
                    flags = flags or HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING
                }
                view.performHapticFeedback(hfc, flags)
            }
        }
    }

    enum class SoundEffect {
        Standard, SpaceBar, Delete, Return
    }

    fun soundEffect(effect: SoundEffect) {
        when (keyboardPrefs.soundOnKeyPress.getValue()) {
            InputFeedbackMode.Enabled -> {}
            InputFeedbackMode.Disabled -> return
            InputFeedbackMode.FollowingSystem -> if (!systemSoundEffects) return
        }
        val fx = when (effect) {
            SoundEffect.Standard -> AudioManager.FX_KEYPRESS_STANDARD
            SoundEffect.SpaceBar -> AudioManager.FX_KEYPRESS_SPACEBAR
            SoundEffect.Delete -> AudioManager.FX_KEYPRESS_DELETE
            SoundEffect.Return -> AudioManager.FX_KEYPRESS_RETURN
        }
        val volume = keyboardPrefs.soundOnKeyPressVolume.getValue()
        runCatching {
            audioManager.playSoundEffect(fx, if (volume == 0) -1f else volume / 100f)
        }
    }
}
