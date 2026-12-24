/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Nona IME Contributors
 */
package online.rayf.nonaime.input.keyboard

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Learned spatial touch-coordinate drift model with:
 * 1. **Persistent per-key 2D Gaussian memory** `(meanX, meanY, varX, varY)` per `(layout, orientation)`
 *    bucket shrunk hierarchically toward a persistent global prior, capturing non-uniform thumb-arc
 *    geometry (e.g. opposite horizontal drifts on left vs right edges of the screen) in normalized
 *    key coordinates so keyboard resizing stays valid.
 * 2. **Dual-timescale adaptation**: a slow persistent per-key prior combined with a fast transient
 *    session residual (adapts in ~6–10 taps) so switching between one-handed and two-handed typing
 *    converges quickly without overwriting long-term per-key memory.
 * 3. **Supervised commit feedback**: aligns buffered raw taps against committed Top-1 pinyin/T9 key
 *    sequences so boundary-drifted taps rescued by the language model also train the per-key model.
 * 4. **Zero-allocation boundary soft alternatives**: packs up to 2 (QWERTY) or 1 extreme-seam (T9)
 *    adjacent keys and calibrated log10 spatial penalties into a 64-bit wire `Long` for Rust.
 */
class TouchDriftModel {

    enum class BiasBucket {
        T9_PORTRAIT,
        T9_LANDSCAPE,
        QWERTY_PORTRAIT,
        QWERTY_LANDSCAPE
    }

    data class KeyGeom(
        val codeChar: Char,
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    ) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
        val centerX: Float get() = (left + right) * 0.5f
        val centerY: Float get() = (top + bottom) * 0.5f
    }

    data class RawTap(
        val rawX: Float,
        val rawY: Float
    )

    data class SpatialResolution(
        val primaryChar: Char,
        val altsPacked: Long
    )

    data class MemoryStats(
        val totalSamples: Int,
        val learnedKeys: Int
    )

    private class KeyGaussian {
        var meanX: Float = 0f
        var meanY: Float = 0f
        var varX: Float = DEFAULT_VAR
        var varY: Float = DEFAULT_VAR
        var samples: Int = 0
    }

    private class BucketState {
        // Persistent slow global prior
        var globalMeanX: Float = 0f
        var globalMeanY: Float = 0f
        var globalSamples: Int = 0

        // Persistent slow per-key 2D Gaussians (normalized by key width / height)
        val perKey = HashMap<Char, KeyGaussian>(32)

        // Transient fast posture residual (session-only; never persisted)
        var fastResX: Float = 0f
        var fastResY: Float = 0f
        var fastSamples: Int = 0
    }

    private val lock = Any()
    private val buckets = Array(BiasBucket.entries.size) { BucketState() }
    private var dirtyUpdates: Int = 0

    fun biasFor(bucket: BiasBucket): Pair<Float, Float> = synchronized(lock) {
        val st = buckets[bucket.ordinal]
        val fastGain = (st.fastSamples.toFloat() / FAST_RAMP_SAMPLES).coerceIn(0f, 1f)
        val bx = (st.globalMeanX + fastGain * st.fastResX).coerceIn(-MAX_EFF_BIAS_X, MAX_EFF_BIAS_X)
        val by = (st.globalMeanY + fastGain * st.fastResY).coerceIn(-MAX_EFF_BIAS_Y, MAX_EFF_BIAS_Y)
        bx to by
    }

    fun keyBiasFor(bucket: BiasBucket, keyChar: Char): Pair<Float, Float> = synchronized(lock) {
        val st = buckets[bucket.ordinal]
        val ch = keyChar.lowercaseChar()
        effectiveMeanLocked(st, ch)
    }

    fun stats(): MemoryStats = synchronized(lock) {
        var total = 0
        var keys = 0
        for (st in buckets) {
            total += st.globalSamples
            keys += st.perKey.size
        }
        MemoryStats(totalSamples = total, learnedKeys = keys)
    }

    fun pendingDirtyUpdates(): Int = synchronized(lock) { dirtyUpdates }

    fun markPersisted() = synchronized(lock) {
        dirtyUpdates = 0
    }

    fun resetBias(bucket: BiasBucket? = null) = synchronized(lock) {
        if (bucket == null) {
            for (st in buckets) {
                st.globalMeanX = 0f
                st.globalMeanY = 0f
                st.globalSamples = 0
                st.perKey.clear()
                st.fastResX = 0f
                st.fastResY = 0f
                st.fastSamples = 0
            }
        } else {
            val st = buckets[bucket.ordinal]
            st.globalMeanX = 0f
            st.globalMeanY = 0f
            st.globalSamples = 0
            st.perKey.clear()
            st.fastResX = 0f
            st.fastResY = 0f
            st.fastSamples = 0
        }
        dirtyUpdates = 0
    }

    /**
     * Update online model from a confident interior tap on [key].
     * Boundary slips (`|offset| >= 0.35`) are ignored here; they are instead learned via
     * [recordSupervisedCommit] once the user confirms the intended candidate.
     */
    fun recordConfidentTap(bucket: BiasBucket, rawX: Float, rawY: Float, key: KeyGeom) {
        val w = key.width
        val h = key.height
        if (w <= 1f || h <= 1f) return
        val dx = (rawX - key.centerX) / w
        val dy = (rawY - key.centerY) / h
        if (abs(dx) >= INTERIOR_LIMIT || abs(dy) >= INTERIOR_LIMIT) return
        synchronized(lock) {
            recordSampleLocked(buckets[bucket.ordinal], key.codeChar.lowercaseChar(), dx, dy, supervised = false)
        }
    }

    /**
     * Supervised commit feedback: align buffered raw touches [taps] with the confirmed
     * [expectedKeys] sequence (pinyin letters for QWERTY or digits `'2'..'9'` for T9)
     * so boundary-drifted taps rescued by the LM actively train per-key Gaussians.
     */
    fun recordSupervisedCommit(
        bucket: BiasBucket,
        taps: List<RawTap>,
        expectedKeys: String,
        allCharKeys: List<KeyGeom>,
        isT9: Boolean
    ): Int {
        if (taps.isEmpty() || taps.size != expectedKeys.length || allCharKeys.isEmpty()) return 0
        val keyMap = HashMap<Char, KeyGeom>(allCharKeys.size * 2)
        for (k in allCharKeys) {
            keyMap[k.codeChar.lowercaseChar()] = k
        }
        var accepted = 0
        synchronized(lock) {
            val st = buckets[bucket.ordinal]
            for (i in taps.indices) {
                val expectedCh = expectedKeys[i].lowercaseChar()
                if (isT9 && (expectedCh < '2' || expectedCh > '9')) continue
                if (!isT9 && (expectedCh < 'a' || expectedCh > 'z')) continue
                val key = keyMap[expectedCh] ?: continue
                val w = key.width
                val h = key.height
                if (w <= 1f || h <= 1f) continue
                val dx = (taps[i].rawX - key.centerX) / w
                val dy = (taps[i].rawY - key.centerY) / h
                if (abs(dx) > MAX_SUPERVISED_OFFSET || abs(dy) > MAX_SUPERVISED_OFFSET) continue
                recordSampleLocked(st, expectedCh, dx, dy, supervised = true)
                accepted++
            }
        }
        return accepted
    }

    /**
     * Resolve primary character and packed spatial alternatives (`KeyAlts` 64-bit wire format)
     * for a touch at `(rawX, rawY)` given all character keys in the active layout.
     */
    fun resolveSpatialKey(
        bucket: BiasBucket,
        rawX: Float,
        rawY: Float,
        pressedKey: KeyGeom,
        allCharKeys: List<KeyGeom>,
        isT9: Boolean,
        allowLearning: Boolean = true
    ): SpatialResolution {
        val primaryChar = pressedKey.codeChar
        if (isT9 && (primaryChar < '2' || primaryChar > '9')) {
            return SpatialResolution(primaryChar, 0L)
        }
        if (!isT9 && !primaryChar.lowercaseChar().let { it in 'a'..'z' }) {
            return SpatialResolution(primaryChar, 0L)
        }

        return synchronized(lock) {
            val st = buckets[bucket.ordinal]
            if (isT9) {
                return resolveT9SpatialKeyLocked(st, rawX, rawY, pressedKey, allCharKeys, allowLearning)
            }

            var bestKey = pressedKey
            var bestDist = mahalanobisDistSqLocked(st, rawX, rawY, pressedKey)
            for (k in allCharKeys) {
                if (!k.codeChar.lowercaseChar().let { it in 'a'..'z' }) continue
                val d = mahalanobisDistSqLocked(st, rawX, rawY, k)
                if (d < bestDist) {
                    bestDist = d
                    bestKey = k
                }
            }

            // Restrict learned primary-key remapping strictly to adjacent QWERTY keys AND only when
            // raw touch is outside the key's clear interior core (never hijack a centered tap).
            val rawDx = abs((rawX - pressedKey.centerX) / pressedKey.width.coerceAtLeast(1f))
            val rawDy = abs((rawY - pressedKey.centerY) / pressedKey.height.coerceAtLeast(1f))
            val allowPrimaryRemap = rawDx > 0.25f || rawDy > 0.25f
            val effectivePrimary = if (allowPrimaryRemap && isAdjacent(pressedKey, bestKey)) {
                bestKey
            } else {
                pressedKey
            }
            val d0 = mahalanobisDistSqLocked(st, rawX, rawY, effectivePrimary)

            var alt0Ch = 0
            var alt0Pen = Int.MIN_VALUE
            var alt1Ch = 0
            var alt1Pen = Int.MIN_VALUE

            for (k in allCharKeys) {
                val ch = k.codeChar.lowercaseChar()
                if (ch == effectivePrimary.codeChar.lowercaseChar()) continue
                if (ch < 'a' || ch > 'z') continue
                if (!isAdjacent(effectivePrimary, k)) continue
                val di = mahalanobisDistSqLocked(st, rawX, rawY, k)
                val delta = (di - d0).coerceAtLeast(0f)
                if (delta >= QWERTY_DELTA_THRESHOLD) continue

                val pen = -(450f + 2200f * delta).roundToInt().coerceIn(450, 2600)
                if (pen > alt0Pen) {
                    alt1Ch = alt0Ch
                    alt1Pen = alt0Pen
                    alt0Ch = ch.code
                    alt0Pen = pen
                } else if (pen > alt1Pen) {
                    alt1Ch = ch.code
                    alt1Pen = pen
                }
            }

            val packed = packAlts(alt0Ch, alt0Pen, alt1Ch, alt1Pen)
            if (allowLearning && packed == 0L && effectivePrimary.codeChar == pressedKey.codeChar) {
                val w = effectivePrimary.width
                val h = effectivePrimary.height
                if (w > 1f && h > 1f) {
                    val dx = (rawX - effectivePrimary.centerX) / w
                    val dy = (rawY - effectivePrimary.centerY) / h
                    if (abs(dx) < INTERIOR_LIMIT && abs(dy) < INTERIOR_LIMIT) {
                        recordSampleLocked(st, effectivePrimary.codeChar.lowercaseChar(), dx, dy, supervised = false)
                    }
                }
            }
            SpatialResolution(effectivePrimary.codeChar, packed)
        }
    }

    /**
     * Ultra-conservative T9 spatial resolution:
     * 1. NEVER silently remaps `primaryChar` — the large T9 key visually pressed by the user is sacred.
     * 2. Considers strictly 4-connected orthogonal neighbors (no diagonals).
     * 3. Emits a single neighbor alternative ONLY when the bias-calibrated touch falls within the
     *    extreme outer physical seam strip (`<= 7%` key width horizontally, `<= 10%` key height vertically),
     *    with a strong conservative penalty (`-3200..-4200` q1000) so valid exact-digit words are never hijacked.
     */
    private fun resolveT9SpatialKeyLocked(
        st: BucketState,
        rawX: Float,
        rawY: Float,
        pressedKey: KeyGeom,
        allCharKeys: List<KeyGeom>,
        allowLearning: Boolean
    ): SpatialResolution {
        val w = pressedKey.width.coerceAtLeast(1f)
        val h = pressedKey.height.coerceAtLeast(1f)
        val ch = pressedKey.codeChar
        val (mx, my) = effectiveMeanLocked(st, ch)
        // Subtract conservatively clamped learned bias so a user's natural landing center stays interior
        val adjX = rawX - mx.coerceIn(-T9_MAX_BIAS_X, T9_MAX_BIAS_X) * w
        val adjY = rawY - my.coerceIn(-T9_MAX_BIAS_Y, T9_MAX_BIAS_Y) * h

        var bestAltCh = 0
        var bestAltPen = Int.MIN_VALUE
        var bestSeamRatio = Float.MAX_VALUE

        for (k in allCharKeys) {
            val nch = k.codeChar
            if (nch == ch || nch < '2' || nch > '9') continue
            val dxCenter = k.centerX - pressedKey.centerX
            val dyCenter = k.centerY - pressedKey.centerY
            val horizAdj = abs(dyCenter) <= 0.35f * h && abs(dxCenter) in (0.65f * w)..(1.35f * w)
            val vertAdj = abs(dxCenter) <= 0.35f * w && abs(dyCenter) in (0.65f * h)..(1.35f * h)
            if (!horizAdj && !vertAdj) continue

            val rawEdgeFrac = when {
                horizAdj && dxCenter > 0f -> (pressedKey.right - rawX) / w
                horizAdj -> (rawX - pressedKey.left) / w
                dyCenter > 0f -> (pressedKey.bottom - rawY) / h
                else -> (rawY - pressedKey.top) / h
            }
            val rawMaxFrac = if (horizAdj) T9_RAW_SEAM_GUARD_X else T9_RAW_SEAM_GUARD_Y
            if (rawEdgeFrac > rawMaxFrac) continue

            val seamRatio = when {
                horizAdj && dxCenter > 0f -> (pressedKey.right - adjX) / (w * T9_SEAM_STRIP_X)
                horizAdj -> (adjX - pressedKey.left) / (w * T9_SEAM_STRIP_X)
                dyCenter > 0f -> (pressedKey.bottom - adjY) / (h * T9_SEAM_STRIP_Y)
                else -> (adjY - pressedKey.top) / (h * T9_SEAM_STRIP_Y)
            }
            if (seamRatio > 1.0f) continue
            val clamped = seamRatio.coerceIn(0f, 1f)
            if (clamped < bestSeamRatio) {
                bestSeamRatio = clamped
                bestAltCh = nch.code
                bestAltPen = -(T9_SEAM_MIN_PEN + T9_SEAM_SPAN_PEN * clamped).roundToInt()
                    .coerceIn(T9_SEAM_MIN_PEN, T9_SEAM_MIN_PEN + T9_SEAM_SPAN_PEN)
            }
        }

        val packed = packAlts(bestAltCh, bestAltPen, 0, Int.MIN_VALUE)
        if (allowLearning && packed == 0L) {
            val dx = (rawX - pressedKey.centerX) / w
            val dy = (rawY - pressedKey.centerY) / h
            if (abs(dx) < INTERIOR_LIMIT && abs(dy) < INTERIOR_LIMIT) {
                recordSampleLocked(st, ch, dx, dy, supervised = false)
            }
        }
        return SpatialResolution(ch, packed)
    }

    fun serialize(): String = synchronized(lock) {
        val sb = StringBuilder(1024)
        sb.append(FORMAT_HEADER).append('\n')
        for (b in buckets.indices) {
            val st = buckets[b]
            if (st.globalSamples > 0) {
                sb.append("G\t").append(b).append('\t')
                    .append(st.globalMeanX).append('\t')
                    .append(st.globalMeanY).append('\t')
                    .append(st.globalSamples).append('\n')
            }
            for ((ch, kg) in st.perKey) {
                if (kg.samples <= 0) continue
                sb.append("K\t").append(b).append('\t')
                    .append(ch.code).append('\t')
                    .append(kg.meanX).append('\t')
                    .append(kg.meanY).append('\t')
                    .append(kg.varX).append('\t')
                    .append(kg.varY).append('\t')
                    .append(kg.samples).append('\n')
            }
        }
        sb.toString()
    }

    fun deserialize(raw: String): Boolean = synchronized(lock) {
        val lines = raw.lineSequence().iterator()
        if (!lines.hasNext() || lines.next().trim() != FORMAT_HEADER) return false
        resetBias(null)
        while (lines.hasNext()) {
            val line = lines.next().trim()
            if (line.isEmpty()) continue
            val cols = line.split('\t')
            when (cols[0]) {
                "G" -> {
                    if (cols.size < 5) continue
                    val b = cols[1].toIntOrNull() ?: continue
                    if (b !in buckets.indices) continue
                    val mx = cols[2].toFloatOrNull()?.takeIf { it.isFinite() } ?: continue
                    val my = cols[3].toFloatOrNull()?.takeIf { it.isFinite() } ?: continue
                    val n = cols[4].toIntOrNull()?.coerceIn(0, MAX_SAMPLES) ?: continue
                    val st = buckets[b]
                    st.globalMeanX = mx.coerceIn(-MAX_GLOBAL_BIAS_X, MAX_GLOBAL_BIAS_X)
                    st.globalMeanY = my.coerceIn(-MAX_GLOBAL_BIAS_Y, MAX_GLOBAL_BIAS_Y)
                    st.globalSamples = n
                }
                "K" -> {
                    if (cols.size < 8) continue
                    val b = cols[1].toIntOrNull() ?: continue
                    if (b !in buckets.indices) continue
                    val code = cols[2].toIntOrNull() ?: continue
                    val ch = code.toChar().lowercaseChar()
                    if (ch !in 'a'..'z' && ch !in '2'..'9') continue
                    val mx = cols[3].toFloatOrNull()?.takeIf { it.isFinite() } ?: continue
                    val my = cols[4].toFloatOrNull()?.takeIf { it.isFinite() } ?: continue
                    val vx = cols[5].toFloatOrNull()?.takeIf { it.isFinite() } ?: continue
                    val vy = cols[6].toFloatOrNull()?.takeIf { it.isFinite() } ?: continue
                    val n = cols[7].toIntOrNull()?.coerceIn(0, MAX_SAMPLES) ?: continue
                    if (n <= 0) continue
                    val kg = KeyGaussian().apply {
                        meanX = mx.coerceIn(-MAX_KEY_BIAS_X, MAX_KEY_BIAS_X)
                        meanY = my.coerceIn(-MAX_KEY_BIAS_Y, MAX_KEY_BIAS_Y)
                        varX = vx.coerceIn(MIN_STORED_VAR, MAX_STORED_VAR)
                        varY = vy.coerceIn(MIN_STORED_VAR, MAX_STORED_VAR)
                        samples = n
                    }
                    buckets[b].perKey[ch] = kg
                }
            }
        }
        dirtyUpdates = 0
        true
    }

    private fun slowMeanLocked(st: BucketState, ch: Char): Pair<Float, Float> {
        val globalGain = (st.globalSamples.toFloat() / GLOBAL_RAMP_SAMPLES).coerceIn(0f, 1f)
        val gx = st.globalMeanX * globalGain
        val gy = st.globalMeanY * globalGain
        val kg = st.perKey[ch] ?: return gx to gy
        val w = kg.samples.toFloat() / (kg.samples.toFloat() + KEY_PRIOR_STRENGTH)
        val sx = w * kg.meanX + (1f - w) * gx
        val sy = w * kg.meanY + (1f - w) * gy
        return sx to sy
    }

    private fun effectiveMeanLocked(st: BucketState, ch: Char): Pair<Float, Float> {
        val (sx, sy) = slowMeanLocked(st, ch)
        val fastGain = (st.fastSamples.toFloat() / FAST_RAMP_SAMPLES).coerceIn(0f, 1f)
        val mx = (sx + fastGain * st.fastResX).coerceIn(-MAX_EFF_BIAS_X, MAX_EFF_BIAS_X)
        val my = (sy + fastGain * st.fastResY).coerceIn(-MAX_EFF_BIAS_Y, MAX_EFF_BIAS_Y)
        return mx to my
    }

    private fun effectiveVarLocked(st: BucketState, ch: Char): Pair<Float, Float> {
        val kg = st.perKey[ch] ?: return DEFAULT_VAR to DEFAULT_VAR
        val n = kg.samples.toFloat()
        val vx = ((n * kg.varX + VAR_PRIOR_STRENGTH * DEFAULT_VAR) / (n + VAR_PRIOR_STRENGTH))
            .coerceIn(MIN_EFF_VAR, MAX_EFF_VAR)
        val vy = ((n * kg.varY + VAR_PRIOR_STRENGTH * DEFAULT_VAR) / (n + VAR_PRIOR_STRENGTH))
            .coerceIn(MIN_EFF_VAR, MAX_EFF_VAR)
        return vx to vy
    }

    private fun mahalanobisDistSqLocked(st: BucketState, rawX: Float, rawY: Float, k: KeyGeom): Float {
        val w = k.width.coerceAtLeast(1f)
        val h = k.height.coerceAtLeast(1f)
        val ch = k.codeChar.lowercaseChar()
        val (mx, my) = effectiveMeanLocked(st, ch)
        val (vx, vy) = effectiveVarLocked(st, ch)
        val dx = (rawX - (k.centerX + mx * w)) / w
        val dy = (rawY - (k.centerY + my * h)) / h
        return (DEFAULT_VAR / vx) * dx * dx + (DEFAULT_VAR / vy) * dy * dy
    }

    private fun recordSampleLocked(st: BucketState, ch: Char, dx: Float, dy: Float, supervised: Boolean) {
        // 1. Update fast posture residual against current slow expectation (tracks one-hand / two-hand switch)
        val (slowX, slowY) = slowMeanLocked(st, ch)
        val resX = (dx - slowX).coerceIn(-0.35f, 0.35f)
        val resY = (dy - slowY).coerceIn(-0.35f, 0.35f)
        val fastAlpha = if (supervised) FAST_RES_ALPHA else FAST_RES_ALPHA * 0.7f
        st.fastResX = (st.fastResX + fastAlpha * (resX - st.fastResX))
            .coerceIn(-MAX_FAST_RES_X, MAX_FAST_RES_X)
        st.fastResY = (st.fastResY + fastAlpha * (resY - st.fastResY))
            .coerceIn(-MAX_FAST_RES_Y, MAX_FAST_RES_Y)
        st.fastSamples = (st.fastSamples + 1).coerceAtMost(MAX_SAMPLES)

        // 2. Update persistent per-key 2D Gaussian (mean + variance)
        val kg = st.perKey.getOrPut(ch) { KeyGaussian() }
        val baseKeyAlpha = if (kg.samples < 15) 0.08f else 0.03f
        val keyAlpha = if (supervised) baseKeyAlpha else baseKeyAlpha * 0.55f
        val prevMx = kg.meanX
        val prevMy = kg.meanY
        kg.meanX = (prevMx + keyAlpha * (dx - prevMx)).coerceIn(-MAX_KEY_BIAS_X, MAX_KEY_BIAS_X)
        kg.meanY = (prevMy + keyAlpha * (dy - prevMy)).coerceIn(-MAX_KEY_BIAS_Y, MAX_KEY_BIAS_Y)
        val errX = dx - kg.meanX
        val errY = dy - kg.meanY
        val varAlpha = keyAlpha * 0.75f
        kg.varX = (kg.varX + varAlpha * (errX * errX - kg.varX)).coerceIn(MIN_STORED_VAR, MAX_STORED_VAR)
        kg.varY = (kg.varY + varAlpha * (errY * errY - kg.varY)).coerceIn(MIN_STORED_VAR, MAX_STORED_VAR)
        kg.samples = (kg.samples + 1).coerceAtMost(MAX_SAMPLES)

        // 3. Update persistent global prior
        val baseGlobalAlpha = if (st.globalSamples < 20) 0.06f else 0.025f
        val globalAlpha = if (supervised) baseGlobalAlpha else baseGlobalAlpha * 0.55f
        st.globalMeanX = (st.globalMeanX + globalAlpha * (dx - st.globalMeanX))
            .coerceIn(-MAX_GLOBAL_BIAS_X, MAX_GLOBAL_BIAS_X)
        st.globalMeanY = (st.globalMeanY + globalAlpha * (dy - st.globalMeanY))
            .coerceIn(-MAX_GLOBAL_BIAS_Y, MAX_GLOBAL_BIAS_Y)
        st.globalSamples = (st.globalSamples + 1).coerceAtMost(MAX_SAMPLES)

        dirtyUpdates++
    }

    companion object {
        private const val FORMAT_HEADER = "NONA_TOUCH_BIAS_V1"
        private const val MAX_SAMPLES = 1_000_000

        private const val INTERIOR_LIMIT = 0.35f
        private const val MAX_SUPERVISED_OFFSET = 0.75f

        private const val GLOBAL_RAMP_SAMPLES = 8f
        private const val KEY_PRIOR_STRENGTH = 6f
        private const val FAST_RAMP_SAMPLES = 6f
        private const val FAST_RES_ALPHA = 0.14f

        private const val MAX_GLOBAL_BIAS_X = 0.16f
        private const val MAX_GLOBAL_BIAS_Y = 0.14f
        private const val MAX_KEY_BIAS_X = 0.25f
        private const val MAX_KEY_BIAS_Y = 0.22f
        private const val MAX_FAST_RES_X = 0.14f
        private const val MAX_FAST_RES_Y = 0.12f
        private const val MAX_EFF_BIAS_X = 0.26f
        private const val MAX_EFF_BIAS_Y = 0.22f

        private const val DEFAULT_VAR = 0.10f
        private const val VAR_PRIOR_STRENGTH = 12f
        private const val MIN_STORED_VAR = 0.04f
        private const val MAX_STORED_VAR = 0.25f
        private const val MIN_EFF_VAR = 0.055f
        private const val MAX_EFF_VAR = 0.20f

        private const val QWERTY_DELTA_THRESHOLD = 0.55f
        private const val T9_MAX_BIAS_X = 0.14f
        private const val T9_MAX_BIAS_Y = 0.12f
        private const val T9_SEAM_STRIP_X = 0.07f
        private const val T9_SEAM_STRIP_Y = 0.10f
        private const val T9_RAW_SEAM_GUARD_X = 0.09f
        private const val T9_RAW_SEAM_GUARD_Y = 0.12f
        private const val T9_SEAM_MIN_PEN = 3200
        private const val T9_SEAM_SPAN_PEN = 1000

        @JvmStatic
        fun pinyinSpansToExpectedKeys(spans: List<String>, isT9: Boolean): String? {
            if (spans.isEmpty()) return null
            val sb = StringBuilder(24)
            for (span in spans) {
                for (ch in span) {
                    when {
                        ch in 'a'..'z' -> sb.append(if (isT9) letterToT9Digit(ch) else ch)
                        ch in 'A'..'Z' -> {
                            val lc = ch.lowercaseChar()
                            sb.append(if (isT9) letterToT9Digit(lc) else lc)
                        }
                        ch == '\'' || ch == ' ' -> {}
                        else -> return null // CJK committed prefix or symbol -> skip supervision cleanly
                    }
                }
            }
            return if (sb.isEmpty()) null else sb.toString()
        }

        @JvmStatic
        fun letterToT9Digit(ch: Char): Char = when (ch.lowercaseChar()) {
            'a', 'b', 'c' -> '2'
            'd', 'e', 'f' -> '3'
            'g', 'h', 'i' -> '4'
            'j', 'k', 'l' -> '5'
            'm', 'n', 'o' -> '6'
            'p', 'q', 'r', 's' -> '7'
            't', 'u', 'v' -> '8'
            'w', 'x', 'y', 'z' -> '9'
            else -> '0'
        }

        @JvmStatic
        fun packAlts(alt0Ch: Int, alt0Pen: Int, alt1Ch: Int, alt1Pen: Int): Long {
            var raw = 0L
            if (alt0Ch in 1..127 && alt0Pen < 0) {
                val m0 = (-alt0Pen).coerceIn(1, 30_000).toLong()
                raw = raw or (alt0Ch.toLong() and 0xFFL) or (m0 shl 8)
            }
            if (alt1Ch in 1..127 && alt1Pen < 0) {
                val m1 = (-alt1Pen).coerceIn(1, 30_000).toLong()
                raw = raw or ((alt1Ch.toLong() and 0xFFL) shl 24) or (m1 shl 32)
            }
            return raw
        }

        private fun isAdjacent(a: KeyGeom, b: KeyGeom): Boolean {
            val w = a.width.coerceAtLeast(1f)
            val h = a.height.coerceAtLeast(1f)
            return abs(a.centerX - b.centerX) <= 1.28f * w &&
                abs(a.centerY - b.centerY) <= 1.28f * h
        }
    }
}
