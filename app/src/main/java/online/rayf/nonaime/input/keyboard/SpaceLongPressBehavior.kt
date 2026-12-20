/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package online.rayf.nonaime.input.keyboard

import online.rayf.nonaime.R
import online.rayf.nonaime.data.prefs.LabeledEnum

enum class SpaceLongPressBehavior(override val stringRes: Int) : LabeledEnum {
    None(R.string.space_behavior_none),
    ShowPicker(R.string.space_behavior_picker),
    VoiceInput(R.string.space_behavior_voice_input);
}
