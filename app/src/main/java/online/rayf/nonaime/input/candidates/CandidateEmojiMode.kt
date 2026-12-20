/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 T9 Contributors
 */
package online.rayf.nonaime.input.candidates

import online.rayf.nonaime.R
import online.rayf.nonaime.data.prefs.LabeledEnum

enum class CandidateEmojiMode(override val stringRes: Int) : LabeledEnum {
    Off(R.string.candidate_emoji_off),
    Demoted(R.string.candidate_emoji_demoted),
    Normal(R.string.candidate_emoji_normal);
}
