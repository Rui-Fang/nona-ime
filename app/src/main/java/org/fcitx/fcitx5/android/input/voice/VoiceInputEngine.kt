/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.voice

import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceEnum

enum class VoiceInputEngine(override val stringRes: Int) : ManagedPreferenceEnum {
    LocalOffline(R.string.voice_engine_local_offline),
    SystemVoiceIme(R.string.voice_engine_system_ime);
}
