package online.rayf.nonaime.input.keyboard

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class T9PopupMappingTest {

    @Test
    fun key1MapsToTwoRowQuickSymbolsWithoutCaseToggle() {
        val spec = T9PopupMapping.specForDigit('1')
        assertNotNull(spec)
        spec!!
        assertEquals("1", spec.center)
        assertEquals("@", spec.left)
        assertEquals(".", spec.right)
        assertArrayEquals(arrayOf("/", ":"), spec.top)
        assertFalse(spec.supportsCaseToggle)
    }

    @Test
    fun keys2Through9MapToGboardTwoRowClusters() {
        val threeLetterKeys = mapOf(
            '2' to Triple("a", "b", "c"),
            '3' to Triple("d", "e", "f"),
            '4' to Triple("g", "h", "i"),
            '5' to Triple("j", "k", "l"),
            '6' to Triple("m", "n", "o"),
            '8' to Triple("t", "u", "v")
        )
        for ((digit, letters) in threeLetterKeys) {
            val spec = T9PopupMapping.specForDigit(digit)!!
            assertEquals(digit.toString(), spec.center)
            assertEquals(letters.first, spec.left)
            assertArrayEquals(arrayOf(letters.second), spec.top)
            assertEquals(letters.third, spec.right)
            assertTrue(spec.supportsCaseToggle)
        }

        val spec7 = T9PopupMapping.specForDigit('7')!!
        assertEquals("7", spec7.center)
        assertEquals("p", spec7.left)
        assertArrayEquals(arrayOf("q", "r"), spec7.top)
        assertEquals("s", spec7.right)
        assertTrue(spec7.supportsCaseToggle)

        val spec9 = T9PopupMapping.specForDigit('9')!!
        assertEquals("9", spec9.center)
        assertEquals("w", spec9.left)
        assertArrayEquals(arrayOf("x", "y"), spec9.top)
        assertEquals("z", spec9.right)
        assertTrue(spec9.supportsCaseToggle)
    }

    @Test
    fun invalidDigitReturnsNull() {
        assertNull(T9PopupMapping.specForDigit('0'))
        assertNull(T9PopupMapping.specForDigit('*'))
    }

    @Test
    fun threeLetterDirectionalGesturesAndJitterLock() {
        val spec2 = T9PopupMapping.specForDigit('2')!!
        val unlock = 24f
        val down = 40f
        var st = T9PopupMapping.GestureState()

        // Micro-jitter stays locked on '2'
        val jitter = T9PopupMapping.resolveGesture(spec2, dxPx = 14f, dyPx = -10f, unlock, down, st)
        st = jitter.state
        assertEquals("2", spec2.labelForSlot(st.selectedSlot, st.uppercase))
        assertFalse(st.unlocked)
        assertFalse(jitter.caseToggled)

        // Slide up -> 'b'
        st = T9PopupMapping.resolveGesture(spec2, dxPx = 0f, dyPx = -50f, unlock, down, st).state
        assertEquals("b", spec2.labelForSlot(st.selectedSlot, st.uppercase))

        // Slide left -> 'a'
        st = T9PopupMapping.resolveGesture(spec2, dxPx = -50f, dyPx = 0f, unlock, down, st).state
        assertEquals("a", spec2.labelForSlot(st.selectedSlot, st.uppercase))

        // Slide right -> 'c'
        st = T9PopupMapping.resolveGesture(spec2, dxPx = 50f, dyPx = 0f, unlock, down, st).state
        assertEquals("c", spec2.labelForSlot(st.selectedSlot, st.uppercase))

        // Return near origin -> '2'
        st = T9PopupMapping.resolveGesture(spec2, dxPx = 5f, dyPx = -4f, unlock, down, st).state
        assertEquals("2", spec2.labelForSlot(st.selectedSlot, st.uppercase))
    }

    @Test
    fun fiveItemKeysSelectTopLeftTopRightLeftRightAndSafeDown() {
        val spec7 = T9PopupMapping.specForDigit('7')!!
        val unlock = 24f
        val down = 40f
        var st = T9PopupMapping.GestureState()

        st = T9PopupMapping.resolveGesture(spec7, dxPx = -50f, dyPx = 0f, unlock, down, st).state
        assertEquals("p", spec7.labelForSlot(st.selectedSlot, st.uppercase))

        st = T9PopupMapping.resolveGesture(spec7, dxPx = -25f, dyPx = -50f, unlock, down, st).state
        assertEquals("q", spec7.labelForSlot(st.selectedSlot, st.uppercase))

        st = T9PopupMapping.resolveGesture(spec7, dxPx = 25f, dyPx = -50f, unlock, down, st).state
        assertEquals("r", spec7.labelForSlot(st.selectedSlot, st.uppercase))

        st = T9PopupMapping.resolveGesture(spec7, dxPx = 50f, dyPx = 0f, unlock, down, st).state
        assertEquals("s", spec7.labelForSlot(st.selectedSlot, st.uppercase))

        // Key '1' downward swipe never toggles case and safely stays on '1'
        val spec1 = T9PopupMapping.specForDigit('1')!!
        val down1 = T9PopupMapping.resolveGesture(spec1, dxPx = 0f, dyPx = 60f, unlock, down, T9PopupMapping.GestureState())
        assertFalse(down1.caseToggled)
        assertEquals("1", spec1.labelForSlot(down1.state.selectedSlot, down1.state.uppercase))
        val right1 = T9PopupMapping.resolveGesture(spec1, dxPx = 50f, dyPx = 0f, unlock, down, down1.state).state
        assertEquals(".", spec1.labelForSlot(right1.selectedSlot, right1.uppercase))
        val topLeft1 = T9PopupMapping.resolveGesture(spec1, dxPx = -20f, dyPx = -50f, unlock, down, right1).state
        assertEquals("/", spec1.labelForSlot(topLeft1.selectedSlot, topLeft1.uppercase))
        val topRight1 = T9PopupMapping.resolveGesture(spec1, dxPx = 20f, dyPx = -50f, unlock, down, topLeft1).state
        assertEquals(":", spec1.labelForSlot(topRight1.selectedSlot, topRight1.uppercase))
    }

    @Test
    fun swipeDownTogglesUppercaseWithLatchAndAllowsUppercaseSelection() {
        val spec2 = T9PopupMapping.specForDigit('2')!!
        val unlock = 24f
        val down = 40f
        var st = T9PopupMapping.GestureState()

        // Swipe down past threshold -> toggles uppercase ON, stays centered on '2'
        val r1 = T9PopupMapping.resolveGesture(spec2, dxPx = 0f, dyPx = 50f, unlock, down, st)
        assertTrue(r1.caseToggled)
        assertTrue(r1.state.uppercase)
        assertEquals("2", spec2.labelForSlot(r1.state.selectedSlot, r1.state.uppercase))
        st = r1.state

        // Continuing to hold down must NOT flicker back to lowercase
        val r2 = T9PopupMapping.resolveGesture(spec2, dxPx = 4f, dyPx = 58f, unlock, down, st)
        assertFalse(r2.caseToggled)
        assertTrue(r2.state.uppercase)
        st = r2.state

        // Sweep directly left from downward position -> selects uppercase 'A'
        val rLeft = T9PopupMapping.resolveGesture(spec2, dxPx = -45f, dyPx = 30f, unlock, down, st)
        assertEquals("A", spec2.labelForSlot(rLeft.state.selectedSlot, rLeft.state.uppercase))
        st = rLeft.state

        // Sweep up -> selects uppercase 'B' and re-arms downward toggle
        val rUp = T9PopupMapping.resolveGesture(spec2, dxPx = 0f, dyPx = -45f, unlock, down, st)
        assertEquals("B", spec2.labelForSlot(rUp.state.selectedSlot, rUp.state.uppercase))
        assertTrue(rUp.state.downToggleArmed)
        st = rUp.state

        // Sweep right -> selects uppercase 'C'
        val rRight = T9PopupMapping.resolveGesture(spec2, dxPx = 50f, dyPx = 0f, unlock, down, st)
        assertEquals("C", spec2.labelForSlot(rRight.state.selectedSlot, rRight.state.uppercase))
        st = rRight.state

        // Second downward swipe toggles back to lowercase
        val rBack = T9PopupMapping.resolveGesture(spec2, dxPx = 0f, dyPx = 52f, unlock, down, st)
        assertTrue(rBack.caseToggled)
        assertFalse(rBack.state.uppercase)
        assertEquals("2", spec2.labelForSlot(rBack.state.selectedSlot, rBack.state.uppercase))
    }

    @Test
    fun outerSlotSwipeDownTogglesCaseWhileKeepingOuterSlot() {
        val spec2 = T9PopupMapping.specForDigit('2')!!
        val unlock = 24f
        val down = 40f
        var st = T9PopupMapping.GestureState()

        // First move to right slot ('c')
        st = T9PopupMapping.resolveGesture(spec2, dxPx = 50f, dyPx = 0f, unlock, down, st).state
        assertEquals(T9PopupMapping.SLOT_RIGHT, st.selectedSlot)
        assertEquals("c", spec2.labelForSlot(st.selectedSlot, st.uppercase))

        // Pull straight down from right slot (dx=50, dy=45 -> angle ~42°, in +33°..+147° and dy >= down)
        val toggled = T9PopupMapping.resolveGesture(spec2, dxPx = 50f, dyPx = 45f, unlock, down, st)
        assertTrue(toggled.caseToggled)
        assertTrue(toggled.state.uppercase)
        assertEquals(T9PopupMapping.SLOT_RIGHT, toggled.state.selectedSlot)
        assertEquals("C", spec2.labelForSlot(toggled.state.selectedSlot, toggled.state.uppercase))
        assertFalse(toggled.state.downToggleArmed)

        // Holding down at the same outer-down spot does not flicker back
        val held = T9PopupMapping.resolveGesture(spec2, dxPx = 50f, dyPx = 50f, unlock, down, toggled.state)
        assertFalse(held.caseToggled)
        assertTrue(held.state.uppercase)
    }

    @Test
    fun fourLetterTopBoundaryUsesAngularHysteresis() {
        val spec7 = T9PopupMapping.specForDigit('7')!!
        val unlock = 24f
        val down = 40f
        var st = T9PopupMapping.GestureState()

        // Select top-left ('q'): dx=-15, dy=-50 (~ -106.7°)
        st = T9PopupMapping.resolveGesture(spec7, dxPx = -15f, dyPx = -50f, unlock, down, st).state
        assertEquals(T9PopupMapping.SLOT_TOP_LEFT, st.selectedSlot)

        // Cross slightly past -90° to -88° (within ±4° hysteresis): stays on SLOT_TOP_LEFT
        st = T9PopupMapping.resolveGesture(spec7, dxPx = 1.7f, dyPx = -50f, unlock, down, st).state
        assertEquals(T9PopupMapping.SLOT_TOP_LEFT, st.selectedSlot)

        // Cross beyond -86° (e.g. -80°): switches to SLOT_TOP_RIGHT ('r')
        st = T9PopupMapping.resolveGesture(spec7, dxPx = 10f, dyPx = -50f, unlock, down, st).state
        assertEquals(T9PopupMapping.SLOT_TOP_RIGHT, st.selectedSlot)

        // Cross slightly back past -90° to -92° (within ±4° hysteresis): stays on SLOT_TOP_RIGHT
        st = T9PopupMapping.resolveGesture(spec7, dxPx = -1.7f, dyPx = -50f, unlock, down, st).state
        assertEquals(T9PopupMapping.SLOT_TOP_RIGHT, st.selectedSlot)
    }
}
