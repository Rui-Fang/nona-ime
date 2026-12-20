package online.rayf.nonaime.input.keyboard

import online.rayf.nonaime.R
import online.rayf.nonaime.data.prefs.LabeledEnum

enum class ChineseLayoutMode(override val stringRes: Int) : LabeledEnum {
    T9(R.string.chinese_layout_t9),
    Qwerty(R.string.chinese_layout_qwerty),
    Shuangpin(R.string.chinese_layout_shuangpin);
}
