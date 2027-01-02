package online.rayf.nonaime.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

class EngineSnapshotDecodeTest {

    @Test
    fun decodesFlatBinarySnapshotCorrectly() {
        val buf = ByteBuffer.allocateDirect(4096).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(32)

        val commit = "你好".toByteArray(StandardCharsets.UTF_8)
        val stroke = "12".toByteArray(StandardCharsets.UTF_8)
        buf.put(commit)
        buf.put(stroke)

        // 2 preedit spans (1 locked, 1 unlocked)
        val sp1 = "ni".toByteArray(StandardCharsets.UTF_8)
        buf.put(1.toByte())
        buf.putShort(sp1.size.toShort())
        buf.put(sp1)
        val sp2 = "hao".toByteArray(StandardCharsets.UTF_8)
        buf.put(0.toByte())
        buf.putShort(sp2.size.toShort())
        buf.put(sp2)

        // 1 t9 option
        val optLabel = "ni".toByteArray(StandardCharsets.UTF_8)
        buf.putShort(0.toShort())
        buf.putShort(2.toShort())
        buf.putShort(42.toShort())
        buf.put(optLabel.size.toByte())
        buf.put(optLabel)

        // 1 candidate
        val disp = "你好".toByteArray(StandardCharsets.UTF_8)
        val comm = "nǐ hǎo".toByteArray(StandardCharsets.UTF_8)
        buf.put(EngineCandidate.SOURCE_SENTENCE.toByte())
        buf.putShort(disp.size.toShort())
        buf.putShort(comm.size.toShort())
        buf.put(disp)
        buf.put(comm)

        val total = buf.position()
        buf.position(0)
        buf.putInt(NonaEngineBridge.SNAPSHOT_MAGIC)
        buf.putInt(
            NonaEngineBridge.FLAG_COMPOSING or
                NonaEngineBridge.FLAG_HAS_LOCKS or
                NonaEngineBridge.FLAG_NEURAL_ELIGIBLE or
                NonaEngineBridge.FLAG_HAS_COMMIT
        )
        buf.putLong(7L)
        buf.putShort(1.toShort()) // cand_count
        buf.putShort(2.toShort()) // preedit_count
        buf.putShort(1.toShort()) // t9_opt_count
        buf.putShort(stroke.size.toShort())
        buf.putInt(commit.size)
        buf.putInt(total)

        val snap = NonaEngineBridge.decodeSnapshot(buf, total, ByteArray(1024))
        assertTrue(snap.composing)
        assertTrue(snap.neuralEligible)
        assertEquals(false, EngineSnapshot.EMPTY.neuralEligible)
        assertTrue(snap.hasLocks)
        assertEquals(7L, snap.revision)
        assertEquals("你好", snap.commitText)
        assertEquals("12", snap.strokeFilter)
        assertEquals(2, snap.preeditSpans.size)
        assertTrue(snap.preeditSpans[0].locked)
        assertEquals("ni", snap.preeditSpans[0].text)
        assertEquals("hao", snap.preeditSpans[1].text)
        assertEquals(1, snap.t9Options.size)
        assertEquals("ni", snap.t9Options[0].label)
        assertEquals(42, snap.t9Options[0].sylId)
        assertEquals(1, snap.candidates.size)
        assertEquals("你好", snap.candidates[0].display)
        assertEquals("nǐ hǎo", snap.candidates[0].comment)
    }
}
