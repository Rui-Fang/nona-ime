/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Nona IME Contributors
 */
package org.fcitx.fcitx5.android.input.keyboard

import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceEnum

enum class T9LongPressComposingBehavior(override val stringRes: Int) : ManagedPreferenceEnum {
    CommitAndAppend(R.string.t9_long_press_commit_and_append),
    ClearAndCommit(R.string.t9_long_press_clear_and_commit)
}
