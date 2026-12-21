package online.rayf.nonaime.input.keyboard

import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Gboard-style 2-row directional long-press popup mappings for T9 digit keys:
 * - 3-letter keys (`2`..`6`, `8`):
 *       [ b ]
 *   [ a ] [ 2 ] [ c ]   (swipe down toggles lowercase <-> UPPERCASE)
 * - 4-letter keys (`7`, `9`):
 *     [ q ] [ r ]
 *   [ p ] [ 7 ] [ s ]   (swipe down toggles lowercase <-> UPPERCASE)
 * - Key `1`:
 *     [ / ] [ : ]
 *   [ @ ] [ 1 ] [ . ]   (no case toggle)
 */
object T9PopupMapping {

    const val SLOT_CENTER = 0
    const val SLOT_LEFT = 1
    const val SLOT_RIGHT = 2
    const val SLOT_TOP_SINGLE = 3
    const val SLOT_TOP_LEFT = 4
    const val SLOT_TOP_RIGHT = 5

    data class PopupSpec(
        val center: String,
        val left: String,
        val right: String,
        val top: Array<String>,
        val supportsCaseToggle: Boolean
    ) {
        fun labelForSlot(slot: Int, uppercase: Boolean): String {
            val raw = when (slot) {
                SLOT_CENTER -> center
                SLOT_LEFT -> left
                SLOT_RIGHT -> right
                SLOT_TOP_SINGLE -> top.firstOrNull().orEmpty()
                SLOT_TOP_LEFT -> top.getOrNull(0).orEmpty()
                SLOT_TOP_RIGHT -> top.getOrNull(1).orEmpty()
                else -> center
            }
            return if (uppercase && supportsCaseToggle && raw.length == 1 && raw[0].isLetter()) {
                raw.uppercase()
            } else {
                raw
            }
        }
    }

    data class GestureState(
        val selectedSlot: Int = SLOT_CENTER,
        val uppercase: Boolean = false,
        val unlocked: Boolean = false,
        val downToggleArmed: Boolean = true
    )

    data class GestureResult(
        val state: GestureState,
        val caseToggled: Boolean = false
    )

    private val POPUP_MAP: Map<Char, PopupSpec> = mapOf(
        '1' to PopupSpec(center = "1", left = "@", right = ".", top = arrayOf("/", ":"), supportsCaseToggle = false),
        '2' to PopupSpec(center = "2", left = "a", right = "c", top = arrayOf("b"), supportsCaseToggle = true),
        '3' to PopupSpec(center = "3", left = "d", right = "f", top = arrayOf("e"), supportsCaseToggle = true),
        '4' to PopupSpec(center = "4", left = "g", right = "i", top = arrayOf("h"), supportsCaseToggle = true),
        '5' to PopupSpec(center = "5", left = "j", right = "l", top = arrayOf("k"), supportsCaseToggle = true),
        '6' to PopupSpec(center = "6", left = "m", right = "o", top = arrayOf("n"), supportsCaseToggle = true),
        '7' to PopupSpec(center = "7", left = "p", right = "s", top = arrayOf("q", "r"), supportsCaseToggle = true),
        '8' to PopupSpec(center = "8", left = "t", right = "v", top = arrayOf("u"), supportsCaseToggle = true),
        '9' to PopupSpec(center = "9", left = "w", right = "z", top = arrayOf("x", "y"), supportsCaseToggle = true)
    )

    fun specForDigit(digit: Char): PopupSpec? = POPUP_MAP[digit]

    /**
     * Resolve 2D directional thumb gesture relative to the long-press origin `(dxPx, dyPx)`.
     * - Inside `unlockRadiusPx`: locked on center digit (`1`..`9`) to eliminate thumb-jitter misfires.
     * - Sliding back within `unlockRadiusPx * 0.85f` smoothly returns to the center digit.
     * - Swiping downward (`+55°..+125°`, `dy >= downToggleDistancePx`) edge-triggers lowercase/UPPERCASE
     *   toggle on letter keys, re-arming once the thumb rises above `downToggleDistancePx * 0.45f`.
     * - Sweeping Left / Up (or Top-Left / Top-Right on 5-item keys) / Right selects the corresponding character.
     */
    fun resolveGesture(
        spec: PopupSpec,
        dxPx: Float,
        dyPx: Float,
        unlockRadiusPx: Float,
        downToggleDistancePx: Float,
        prev: GestureState
    ): GestureResult {
        val dist = hypot(dxPx.toDouble(), dyPx.toDouble()).toFloat()
        val rearmDown = prev.downToggleArmed || dyPx < downToggleDistancePx * 0.45f

        if (!prev.unlocked) {
            if (dist < unlockRadiusPx) {
                return GestureResult(prev.copy(selectedSlot = SLOT_CENTER, downToggleArmed = rearmDown))
            }
        } else if (dist < unlockRadiusPx * 0.85f) {
            return GestureResult(
                prev.copy(
                    selectedSlot = SLOT_CENTER,
                    unlocked = true,
                    downToggleArmed = true
                )
            )
        }

        // Screen coordinates: +X right (0°), +Y down (+90°), -Y up (-90°), -X left (±180°)
        val angleDeg = Math.toDegrees(atan2(dyPx.toDouble(), dxPx.toDouble()))

        // Downward case-toggle:
        // 1) Center-down sector (+55°..+125°): toggles case on letter keys, safely locks on center digit for key '1'.
        // 2) Pulling straight down from an outer horizontal slot (SLOT_LEFT/SLOT_RIGHT) into +33°..+147° with
        //    dy >= downToggleDistancePx also toggles case cleanly while keeping that outer slot selected.
        val inCenterDown = angleDeg in 55.0..125.0
        val inOuterDownToggle = spec.supportsCaseToggle &&
            (prev.selectedSlot == SLOT_LEFT || prev.selectedSlot == SLOT_RIGHT) &&
            angleDeg in 33.0..147.0 &&
            dyPx >= downToggleDistancePx
        if (inCenterDown || inOuterDownToggle) {
            if (spec.supportsCaseToggle && dyPx >= downToggleDistancePx && rearmDown) {
                val targetSlot = if (inCenterDown) SLOT_CENTER else prev.selectedSlot
                return GestureResult(
                    state = GestureState(
                        selectedSlot = targetSlot,
                        uppercase = !prev.uppercase,
                        unlocked = true,
                        downToggleArmed = false
                    ),
                    caseToggled = true
                )
            }
            if (inCenterDown) {
                return GestureResult(
                    state = prev.copy(
                        selectedSlot = SLOT_CENTER,
                        unlocked = true,
                        downToggleArmed = rearmDown
                    )
                )
            }
        }

        // ±4° angular hysteresis on sector boundaries prevents flicker near -90° / -135° / -45° / -140° / -40°
        val h = 4.0
        val slot = if (spec.top.size == 1) {
            val leftEdge = when (prev.selectedSlot) {
                SLOT_TOP_SINGLE -> -135.0 - h
                SLOT_LEFT -> -135.0 + h
                else -> -135.0
            }
            val rightEdge = when (prev.selectedSlot) {
                SLOT_TOP_SINGLE -> -45.0 + h
                SLOT_RIGHT -> -45.0 - h
                else -> -45.0
            }
            when {
                angleDeg in leftEdge..rightEdge -> SLOT_TOP_SINGLE
                angleDeg < leftEdge || angleDeg > 125.0 -> SLOT_LEFT
                else -> SLOT_RIGHT
            }
        } else {
            val leftEdge = when (prev.selectedSlot) {
                SLOT_TOP_LEFT -> -140.0 - h
                SLOT_LEFT -> -140.0 + h
                else -> -140.0
            }
            val midEdge = when (prev.selectedSlot) {
                SLOT_TOP_LEFT -> -90.0 + h
                SLOT_TOP_RIGHT -> -90.0 - h
                else -> -90.0
            }
            val rightEdge = when (prev.selectedSlot) {
                SLOT_TOP_RIGHT -> -40.0 + h
                SLOT_RIGHT -> -40.0 - h
                else -> -40.0
            }
            when {
                angleDeg >= leftEdge && angleDeg < midEdge -> SLOT_TOP_LEFT
                angleDeg >= midEdge && angleDeg <= rightEdge -> SLOT_TOP_RIGHT
                angleDeg < leftEdge || angleDeg > 125.0 -> SLOT_LEFT
                else -> SLOT_RIGHT
            }
        }

        return GestureResult(
            state = prev.copy(
                selectedSlot = slot,
                unlocked = true,
                downToggleArmed = rearmDown
            )
        )
    }
}
