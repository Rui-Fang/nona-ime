package online.rayf.nonaime.input.keyboard

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure geometry evaluator for upward secondary-symbol flick gestures ("Flick-Up").
 *
 * Uses a key-height-proportional activation distance (`>= max(42dp, 0.85 * keyHeight)`),
 * a tight vertical cone (`dyUp >= 1.9 * |dx|`, ~±28°), bounded horizontal drift, and
 * cancellation hysteresis so normal fast-typing thumb lift-off rolls (~15–32dp or diagonal)
 * never misfire secondary symbols while deliberate straight-up flicks remain reliable.
 */
object FlickUpGesture {

    enum class Result {
        /** Outside flick-up trajectory; fall through to normal touch/drift handling. */
        OUTSIDE,
        /** Inside upward corridor below activation threshold; suppress long-press & upper-row drift. */
        CORRIDOR,
        /** Flick-up active; releasing now commits the key's secondary symbol. */
        ACTIVE
    }

    private const val MIN_TRIGGER_DP = 42f
    private const val HEIGHT_TRIGGER_RATIO = 0.85f
    private const val CANCEL_HYSTERESIS_RATIO = 0.65f
    private const val MIN_VERTICAL_SLOPE = 1.9f
    private const val MIN_MAX_HORIZ_DP = 24f
    private const val MAX_HORIZ_CAP_DP = 34f
    private const val KEY_WIDTH_HORIZ_RATIO = 0.65f
    private const val ACTIVE_HORIZ_RELAX = 1.35f

    fun triggerDistancePx(keyHeightPx: Float, density: Float): Float =
        max(MIN_TRIGGER_DP * density, keyHeightPx * HEIGHT_TRIGGER_RATIO)

    fun evaluate(
        downX: Float,
        downY: Float,
        curX: Float,
        curY: Float,
        keyWidthPx: Float,
        keyHeightPx: Float,
        density: Float,
        touchSlopPx: Float,
        wasActive: Boolean,
        hasDriftedKey: Boolean
    ): Result {
        if (hasDriftedKey) return Result.OUTSIDE
        val dyUp = downY - curY
        val dxAbs = abs(curX - downX)
        val triggerPx = triggerDistancePx(keyHeightPx, density)
        val maxHorizPx = min(
            max(keyWidthPx * KEY_WIDTH_HORIZ_RATIO, MIN_MAX_HORIZ_DP * density),
            MAX_HORIZ_CAP_DP * density
        )

        if (wasActive) {
            val cancelPx = triggerPx * CANCEL_HYSTERESIS_RATIO
            return if (dyUp >= cancelPx && dxAbs <= maxHorizPx * ACTIVE_HORIZ_RELAX) {
                Result.ACTIVE
            } else {
                Result.OUTSIDE
            }
        }

        if (dyUp >= triggerPx && dxAbs <= maxHorizPx && dyUp >= dxAbs * MIN_VERTICAL_SLOPE) {
            return Result.ACTIVE
        }
        if (dyUp > touchSlopPx && dxAbs <= maxHorizPx && dyUp >= dxAbs * MIN_VERTICAL_SLOPE) {
            return Result.CORRIDOR
        }
        return Result.OUTSIDE
    }
}
