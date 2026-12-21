package online.rayf.nonaime.input.cursor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CursorTrackerTest {

    @Test
    fun streamingVoiceSetComposingTextReplacesSpanInsteadOfAppending() {
        val tracker = CursorTracker()
        tracker.resetTo(0, 0)

        // 1st partial: "今" (len 1) -> host composing [0, 1], cursor at 1
        tracker.onSetComposingText(textLength = 1, nowMs = 100L)
        assertTrue(
            tracker.onHostSelectionUpdate(
                oldSelStart = 0, oldSelEnd = 0,
                newSelStart = 1, newSelEnd = 1,
                candidatesStart = 0, candidatesEnd = 1,
                nowMs = 120L
            )
        )
        assertEquals(0, tracker.composingAnchor)
        assertEquals(1, tracker.current.end)

        // 2nd partial (~1s): "今天" (len 2) replaces [0, 1] -> host composing [0, 2], cursor at 2 (NOT 3!)
        tracker.onSetComposingText(textLength = 2, nowMs = 600L)
        assertTrue(
            tracker.onHostSelectionUpdate(
                oldSelStart = 1, oldSelEnd = 1,
                newSelStart = 2, newSelEnd = 2,
                candidatesStart = 0, candidatesEnd = 2,
                nowMs = 620L
            )
        )
        assertEquals(0, tracker.composingAnchor)
        assertEquals(2, tracker.current.end)

        // 3rd partial: "今天天气真好" (len 6) -> host composing [0, 6], cursor at 6
        tracker.onSetComposingText(textLength = 6, nowMs = 1100L)
        assertTrue(
            tracker.onHostSelectionUpdate(
                oldSelStart = 2, oldSelEnd = 2,
                newSelStart = 6, newSelEnd = 6,
                candidatesStart = 0, candidatesEnd = 6,
                nowMs = 1120L
            )
        )

        // Final Pass-2 SenseVoice commit replaces composing [0, 6] with "今天天气真好。" (len 7) -> cursor at 7 (NOT 13!)
        tracker.onCommitText(textLength = 7, nowMs = 1500L)
        assertTrue(
            tracker.onHostSelectionUpdate(
                oldSelStart = 6, oldSelEnd = 6,
                newSelStart = 7, newSelEnd = 7,
                candidatesStart = -1, candidatesEnd = -1,
                nowMs = 1530L
            )
        )
        assertEquals(-1, tracker.composingAnchor)
        assertEquals(7, tracker.current.end)
    }

    @Test
    fun streamingVoiceMatchesWhenHostInitiallyReportedUnknownCursor() {
        val tracker = CursorTracker()
        // Host reported initialSelStart = -1 (reset to 0), while real editor cursor is at 15
        tracker.resetTo(0, 0)

        // Stacked partials before host responds
        tracker.onSetComposingText(textLength = 1, nowMs = 1000L)
        tracker.onSetComposingText(textLength = 2, nowMs = 1050L)

        // Host reports real offset [15, 16] then [15, 17]
        assertTrue(
            tracker.onHostSelectionUpdate(
                oldSelStart = 15, oldSelEnd = 15,
                newSelStart = 16, newSelEnd = 16,
                candidatesStart = 15, candidatesEnd = 16,
                nowMs = 1080L
            )
        )
        assertEquals(15, tracker.composingAnchor)
        assertTrue(
            tracker.onHostSelectionUpdate(
                oldSelStart = 16, oldSelEnd = 16,
                newSelStart = 17, newSelEnd = 17,
                candidatesStart = 15, candidatesEnd = 17,
                nowMs = 1100L
            )
        )
        assertEquals(17, tracker.current.end)

        // Subsequent partial uses synced anchor 15 -> 15 + 4 = 19
        tracker.onSetComposingText(textLength = 4, nowMs = 1600L)
        assertTrue(
            tracker.onHostSelectionUpdate(
                oldSelStart = 17, oldSelEnd = 17,
                newSelStart = 19, newSelEnd = 19,
                candidatesStart = 15, candidatesEnd = 19,
                nowMs = 1620L
            )
        )
    }

    @Test
    fun genuineExternalCursorTapStillDetectedAsExternalJump() {
        val tracker = CursorTracker()
        tracker.resetTo(0, 0)

        tracker.onSetComposingText(textLength = 4, nowMs = 100L)
        assertTrue(
            tracker.onHostSelectionUpdate(
                oldSelStart = 0, oldSelEnd = 0,
                newSelStart = 4, newSelEnd = 4,
                candidatesStart = 0, candidatesEnd = 4,
                nowMs = 120L
            )
        )

        // User taps at offset 1 inside the text box; host clears composing span and jumps cursor to 1
        assertFalse(
            tracker.onHostSelectionUpdate(
                oldSelStart = 4, oldSelEnd = 4,
                newSelStart = 1, newSelEnd = 1,
                candidatesStart = -1, candidatesEnd = -1,
                nowMs = 200L
            )
        )
    }

    @Test
    fun burstConsecutiveCommitsAccumulateLengthForCoalescedHostUpdate() {
        val tracker = CursorTracker()
        // Tracker starts out of sync (e.g. initialSelStart=-1 fallback to 0 while real editor cursor is at 20)
        tracker.resetTo(0, 0)

        // Rapid burst: commit candidate (len 2) + punctuation (len 1) within 10ms
        tracker.onCommitText(textLength = 2, nowMs = 1000L)
        tracker.onCommitText(textLength = 1, nowMs = 1010L)

        // Host coalesces both commits into a single selection update 20 -> 23 (delta == 3)
        assertTrue(
            tracker.onHostSelectionUpdate(
                oldSelStart = 20, oldSelEnd = 20,
                newSelStart = 23, newSelEnd = 23,
                candidatesStart = -1, candidatesEnd = -1,
                nowMs = 1040L
            )
        )
        assertEquals(23, tracker.current.end)
    }
}
