package org.fcitx.fcitx5.android.input.keyboard

/**
 * Single-row long-press popup mappings for T9 digit keys:
 * - Key `1`: `[ 1 | @ | . | / | : ]` with initial focus on `1` (index 0).
 * - Keys `2`..`9`: `[ lower... | digit | UPPER... ]` (e.g. `a b c 2 A B C`)
 *   with initial focus on the centered digit.
 */
object T9PopupMapping {

    data class PopupSpec(
        val row: Array<String>,
        val initialFocusColumn: Int
    )

    private val POPUP_MAP: Map<Char, PopupSpec> = mapOf(
        '1' to PopupSpec(arrayOf("1", "@", ".", "/", ":"), initialFocusColumn = 0),
        '2' to PopupSpec(arrayOf("a", "b", "c", "2", "A", "B", "C"), initialFocusColumn = 3),
        '3' to PopupSpec(arrayOf("d", "e", "f", "3", "D", "E", "F"), initialFocusColumn = 3),
        '4' to PopupSpec(arrayOf("g", "h", "i", "4", "G", "H", "I"), initialFocusColumn = 3),
        '5' to PopupSpec(arrayOf("j", "k", "l", "5", "J", "K", "L"), initialFocusColumn = 3),
        '6' to PopupSpec(arrayOf("m", "n", "o", "6", "M", "N", "O"), initialFocusColumn = 3),
        '7' to PopupSpec(arrayOf("p", "q", "r", "s", "7", "P", "Q", "R", "S"), initialFocusColumn = 4),
        '8' to PopupSpec(arrayOf("t", "u", "v", "8", "T", "U", "V"), initialFocusColumn = 3),
        '9' to PopupSpec(arrayOf("w", "x", "y", "z", "9", "W", "X", "Y", "Z"), initialFocusColumn = 4)
    )

    fun specForDigit(digit: Char): PopupSpec? = POPUP_MAP[digit]
}
