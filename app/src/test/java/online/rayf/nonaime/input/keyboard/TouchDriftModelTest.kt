package online.rayf.nonaime.input.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchDriftModelTest {

    private fun makeQwertyKeys(): List<TouchDriftModel.KeyGeom> {
        val out = ArrayList<TouchDriftModel.KeyGeom>(26)
        val w = 100f
        val h = 120f
        "qwertyuiop".forEachIndexed { i, ch ->
            out.add(TouchDriftModel.KeyGeom(ch, i * w, 0f, (i + 1) * w, h))
        }
        "asdfghjkl".forEachIndexed { i, ch ->
            out.add(TouchDriftModel.KeyGeom(ch, (i + 0.5f) * w, h, (i + 1.5f) * w, 2 * h))
        }
        "zxcvbnm".forEachIndexed { i, ch ->
            out.add(TouchDriftModel.KeyGeom(ch, (i + 1.5f) * w, 2 * h, (i + 2.5f) * w, 3 * h))
        }
        return out
    }

    private fun makeT9Keys(): List<TouchDriftModel.KeyGeom> {
        val w = 260f
        val h = 140f
        return listOf(
            TouchDriftModel.KeyGeom('2', w, 0f, 2 * w, h),
            TouchDriftModel.KeyGeom('3', 2 * w, 0f, 3 * w, h),
            TouchDriftModel.KeyGeom('4', 0f, h, w, 2 * h),
            TouchDriftModel.KeyGeom('5', w, h, 2 * w, 2 * h),
            TouchDriftModel.KeyGeom('6', 2 * w, h, 3 * w, 2 * h),
            TouchDriftModel.KeyGeom('7', 0f, 2 * h, w, 3 * h),
            TouchDriftModel.KeyGeom('8', w, 2 * h, 2 * w, 3 * h),
            TouchDriftModel.KeyGeom('9', 2 * w, 2 * h, 3 * w, 3 * h),
        )
    }

    @Test
    fun packAltsMatchesRustWireFormat() {
        val packed = TouchDriftModel.packAlts('i'.code, -650, 'o'.code, -1200)
        assertEquals('i'.code.toLong(), packed and 0xFFL)
        assertEquals(650L, (packed ushr 8) and 0xFFFFL)
        assertEquals('o'.code.toLong(), (packed ushr 24) and 0xFFL)
        assertEquals(1200L, (packed ushr 32) and 0xFFFFL)
        assertEquals(0L, TouchDriftModel.packAlts(0, 0, 0, 0))
    }

    @Test
    fun qwertyCenterTapEmitsZeroAltsWhileEdgeSeamEmitsNeighbor() {
        val model = TouchDriftModel()
        val keys = makeQwertyKeys()
        val uKey = keys.first { it.codeChar == 'u' }
        val iKey = keys.first { it.codeChar == 'i' }

        val center = model.resolveSpatialKey(
            TouchDriftModel.BiasBucket.QWERTY_PORTRAIT,
            uKey.centerX,
            uKey.centerY,
            uKey,
            keys,
            isT9 = false
        )
        assertEquals('u', center.primaryChar)
        assertEquals(0L, center.altsPacked)

        val edge = model.resolveSpatialKey(
            TouchDriftModel.BiasBucket.QWERTY_PORTRAIT,
            uKey.right - 10f,
            uKey.centerY,
            uKey,
            keys,
            isT9 = false
        )
        assertEquals('u', edge.primaryChar)
        assertNotEquals(0L, edge.altsPacked)
        assertEquals(iKey.codeChar.code.toLong(), edge.altsPacked and 0xFFL)
        val mag = (edge.altsPacked ushr 8) and 0xFFFFL
        assertTrue("Expected moderate seam penalty, got $mag", mag in 450L..1200L)
    }

    @Test
    fun t9NeverRemapsPrimaryIgnoresDiagonalsAndGuardsSeamStrictly() {
        val model = TouchDriftModel()
        val keys = makeT9Keys()
        val key3 = keys.first { it.codeChar == '3' }
        val key5 = keys.first { it.codeChar == '5' }

        // Even 12% from right edge of '5' is still strictly safe interior (outer strip is 7%) -> zero alts
        val innerEdge = model.resolveSpatialKey(
            TouchDriftModel.BiasBucket.T9_PORTRAIT,
            key5.right - key5.width * 0.12f,
            key5.centerY,
            key5,
            keys,
            isT9 = true
        )
        assertEquals('5', innerEdge.primaryChar)
        assertEquals(0L, innerEdge.altsPacked)

        // Corner tap on '5' (near bottom-right corner): must NOT emit diagonal '9', only closest orthogonal ('6' or '8')
        val corner = model.resolveSpatialKey(
            TouchDriftModel.BiasBucket.T9_PORTRAIT,
            key5.right - 4f,
            key5.bottom - 4f,
            key5,
            keys,
            isT9 = true
        )
        assertEquals('5', corner.primaryChar)
        val cornerAlt = (corner.altsPacked and 0xFFL).toInt().toChar()
        assertTrue("Expected orthogonal alt '6' or '8', got '$cornerAlt'", cornerAlt == '6' || cornerAlt == '8')
        assertEquals(0L, (corner.altsPacked ushr 24) and 0xFFL)

        // Extreme bottom seam of '3' (5px above '6') -> single orthogonal alt '6' with strong penalty 3200..4200
        val seam = model.resolveSpatialKey(
            TouchDriftModel.BiasBucket.T9_PORTRAIT,
            key3.centerX,
            key3.bottom - 5f,
            key3,
            keys,
            isT9 = true
        )
        assertEquals('3', seam.primaryChar)
        assertEquals('6'.code.toLong(), seam.altsPacked and 0xFFL)
        assertEquals(0L, (seam.altsPacked ushr 24) and 0xFFL)
        val mag = (seam.altsPacked ushr 8) and 0xFFFFL
        assertTrue("Expected strong T9 seam penalty 3200..4200, got $mag", mag in 3200L..4200L)

        // Even under heavy learned bias, T9 must NEVER silently remap pressed primaryChar
        repeat(30) {
            model.recordSupervisedCommit(
                bucket = TouchDriftModel.BiasBucket.T9_PORTRAIT,
                taps = listOf(TouchDriftModel.RawTap(key5.centerX + 0.30f * key5.width, key5.centerY)),
                expectedKeys = "5",
                allCharKeys = keys,
                isT9 = true
            )
        }
        val biasedTap = model.resolveSpatialKey(
            TouchDriftModel.BiasBucket.T9_PORTRAIT,
            key5.left + 3f,
            key5.centerY,
            key5,
            keys,
            isT9 = true
        )
        assertEquals('5', biasedTap.primaryChar)
    }

    @Test
    fun perKeyGaussianCapturesOppositeThumbArcDriftsAndPersistsLosslessly() {
        val model = TouchDriftModel()
        val keys = makeQwertyKeys()
        val qKey = keys.first { it.codeChar == 'q' }
        val pKey = keys.first { it.codeChar == 'p' }
        val bucket = TouchDriftModel.BiasBucket.QWERTY_PORTRAIT

        // Simulate realistic right-thumb arc: 'q' drifts +0.20W right, 'p' drifts -0.20W left
        repeat(30) {
            val accepted = model.recordSupervisedCommit(
                bucket = bucket,
                taps = listOf(
                    TouchDriftModel.RawTap(qKey.centerX + 0.20f * qKey.width, qKey.centerY + 0.10f * qKey.height),
                    TouchDriftModel.RawTap(pKey.centerX - 0.20f * pKey.width, pKey.centerY - 0.10f * pKey.height)
                ),
                expectedKeys = "qp",
                allCharKeys = keys,
                isT9 = false
            )
            assertEquals(2, accepted)
        }

        val (qx, qy) = model.keyBiasFor(bucket, 'q')
        val (px, py) = model.keyBiasFor(bucket, 'p')
        assertTrue("Expected 'q' positive x drift, got $qx", qx > 0.10f)
        assertTrue("Expected 'q' positive y drift, got $qy", qy > 0.04f)
        assertTrue("Expected 'p' negative x drift, got $px", px < -0.10f)
        assertTrue("Expected 'p' negative y drift, got $py", py < -0.04f)

        // Serialize -> reload into fresh model and verify per-key memory persists
        val serialized = model.serialize()
        val restored = TouchDriftModel()
        assertTrue(restored.deserialize(serialized))
        val (rqx, _) = restored.keyBiasFor(bucket, 'q')
        val (rpx, _) = restored.keyBiasFor(bucket, 'p')
        assertTrue("Expected restored 'q' bias > 0.10, got $rqx", rqx > 0.10f)
        assertTrue("Expected restored 'p' bias < -0.10, got $rpx", rpx < -0.10f)
        assertEquals(60, restored.stats().totalSamples)
        assertEquals(2, restored.stats().learnedKeys)
    }

    @Test
    fun supervisedBoundarySlipLearningAndOutlierRejectionWork() {
        val model = TouchDriftModel()
        val keys = makeQwertyKeys()
        val uKey = keys.first { it.codeChar == 'u' }
        val iKey = keys.first { it.codeChar == 'i' }
        val bucket = TouchDriftModel.BiasBucket.QWERTY_PORTRAIT

        // Boundary-crossed tap that physically landed on 'i' (+0.55W from 'u') but committed as 'u'
        repeat(25) {
            model.recordSupervisedCommit(
                bucket = bucket,
                taps = listOf(TouchDriftModel.RawTap(uKey.centerX + 0.55f * uKey.width, uKey.centerY)),
                expectedKeys = "u",
                allCharKeys = keys,
                isT9 = false
            )
        }
        val (ux, _) = model.keyBiasFor(bucket, 'u')
        assertTrue("Expected supervised boundary drift to pull 'u' center right, got $ux", ux > 0.14f)
        assertTrue("Expected clamping <= 0.26, got $ux", ux <= 0.26f)

        // Far outlier (>0.75W) must be ignored
        val before = model.stats().totalSamples
        val rejected = model.recordSupervisedCommit(
            bucket = bucket,
            taps = listOf(TouchDriftModel.RawTap(iKey.centerX + 1.5f * iKey.width, iKey.centerY)),
            expectedKeys = "i",
            allCharKeys = keys,
            isT9 = false
        )
        assertEquals(0, rejected)
        assertEquals(before, model.stats().totalSamples)
    }

    @Test
    fun pinyinSpansToExpectedKeysMapsQwertyAndT9AndRejectsPartialCjk() {
        assertEquals("nihao", TouchDriftModel.pinyinSpansToExpectedKeys(listOf("ni", "hao"), isT9 = false))
        assertEquals("64426", TouchDriftModel.pinyinSpansToExpectedKeys(listOf("ni", "hao"), isT9 = true))
        assertNull(TouchDriftModel.pinyinSpansToExpectedKeys(listOf("你", "hao"), isT9 = false))
        assertNull(TouchDriftModel.pinyinSpansToExpectedKeys(emptyList(), isT9 = true))
    }
}
