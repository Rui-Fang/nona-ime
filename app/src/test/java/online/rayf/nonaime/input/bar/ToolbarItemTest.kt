package online.rayf.nonaime.input.bar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolbarItemTest {

    @Test
    fun defaultItemsRoundTrip() {
        val encoded = ToolbarItem.ListCodec.encode(ToolbarItem.DEFAULT_ITEMS)
        assertEquals(
            "action:chttrans,builtin:voice_input,builtin:clipboard,builtin:text_editing,builtin:emoji,builtin:status_area",
            encoded
        )
        val decoded = ToolbarItem.ListCodec.decode(encoded)
        assertEquals(ToolbarItem.DEFAULT_ITEMS, decoded)
    }

    @Test
    fun explicitEmptyListPreserved() {
        val encoded = ToolbarItem.ListCodec.encode(emptyList())
        assertEquals("", encoded)
        assertEquals(emptyList<ToolbarItem>(), ToolbarItem.ListCodec.decode(encoded))
    }

    @Test
    fun deduplicatesPreservingOrder() {
        val raw = "action:chttrans,builtin:emoji,action:chttrans,builtin:clipboard,builtin:emoji"
        val decoded = ToolbarItem.ListCodec.decode(raw)
        assertEquals(
            listOf(
                ToolbarItem.PinnedAction("chttrans"),
                ToolbarItem.BuiltinItem(ToolbarItem.Builtin.Emoji),
                ToolbarItem.BuiltinItem(ToolbarItem.Builtin.Clipboard)
            ),
            decoded
        )
    }

    @Test
    fun ignoresUnknownTokensAndFallsBackOnCorruptData() {
        assertNull(ToolbarItem.ListCodec.decode("builtin:unknown,garbage,action:   "))
        assertNull(ToolbarItem.ListCodec.decode("   "))
    }

    @Test
    fun allCandidatesContainsBuiltinsAndKnownActionsWithoutDuplicates() {
        val candidates = ToolbarItem.allCandidates()
        assertEquals(candidates.size, candidates.toSet().size)
        assertTrue(ToolbarItem.PinnedAction("chttrans") in candidates)
        assertTrue(ToolbarItem.BuiltinItem(ToolbarItem.Builtin.HideKeyboard) in candidates)
        assertEquals(
            listOf(ToolbarItem.BuiltinItem(ToolbarItem.Builtin.HideKeyboard)),
            ToolbarItem.ListCodec.decode("builtin:hide_keyboard")
        )
        assertEquals(
            ToolbarItem.Builtin.entries.size + ToolbarItem.KNOWN_ACTIONS.size,
            candidates.size
        )
    }
}
