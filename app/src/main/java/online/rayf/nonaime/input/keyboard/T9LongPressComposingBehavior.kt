/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Nona IME Contributors
 */
package online.rayf.nonaime.input.keyboard

import online.rayf.nonaime.R
import online.rayf.nonaime.data.prefs.LabeledEnum

enum class T9LongPressComposingBehavior(override val stringRes: Int) : LabeledEnum {
    CommitAndAppend(R.string.t9_long_press_commit_and_append),
    ClearAndCommit(R.string.t9_long_press_clear_and_commit)
}
