package org.fcitx.fcitx5.android.input.keyboard

import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceEnum

enum class ChineseLayoutMode(override val stringRes: Int) : ManagedPreferenceEnum {
    T9(R.string.chinese_layout_t9),
    Qwerty(R.string.chinese_layout_qwerty),
    Shuangpin(R.string.chinese_layout_shuangpin);
}
