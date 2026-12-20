/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package online.rayf.nonaime.input.voice

import online.rayf.nonaime.R
import online.rayf.nonaime.data.prefs.LabeledEnum

enum class VoiceInputEngine(override val stringRes: Int) : LabeledEnum {
    LocalOffline(R.string.voice_engine_local_offline),
    SystemVoiceIme(R.string.voice_engine_system_ime);
}
