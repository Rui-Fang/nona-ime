/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 T9 Contributors
 */
package org.fcitx.fcitx5.android.input.candidates

import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceEnum

enum class CandidateEmojiMode(override val stringRes: Int) : ManagedPreferenceEnum {
    Off(R.string.candidate_emoji_off),
    Demoted(R.string.candidate_emoji_demoted),
    Normal(R.string.candidate_emoji_normal);
}
