package online.rayf.nonaime.input.keyboard

import kotlin.math.abs
import kotlin.math.roundToInt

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

    /**
     * Resolve the active popup column from horizontal displacement relative to the
     * long-press anchor point (`dxPx = currentX - originX`). Keeps the initial focus
     * column locked until displacement exceeds `unlockThresholdPx` so natural thumb
     * jitter never drifts onto adjacent letters (e.g. `2` -> `A` or `1` -> `.`).
     */
    fun resolveSlideIndex(
        spec: PopupSpec,
        dxPx: Float,
        cellWidthPx: Float,
        unlockThresholdPx: Float,
        alreadyUnlocked: Boolean
    ): Pair<Int, Boolean> {
        if (spec.row.isEmpty()) return 0 to false
        val unlocked = alreadyUnlocked || abs(dxPx) >= unlockThresholdPx
        if (!unlocked) {
            return spec.initialFocusColumn.coerceIn(0, spec.row.lastIndex) to false
        }
        val step = cellWidthPx.coerceAtLeast(1f)
        val offset = (dxPx / step).roundToInt()
        val idx = (spec.initialFocusColumn + offset).coerceIn(0, spec.row.lastIndex)
        return idx to true
    }
}
