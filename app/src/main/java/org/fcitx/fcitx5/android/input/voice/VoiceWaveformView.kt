/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.voice

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import splitties.dimensions.dp
import kotlin.math.abs
import kotlin.math.sin

class VoiceWaveformView(context: Context) : View(context) {

    private val barCount = 15
    private val barHeights = FloatArray(barCount) { 0.14f }
    private var targetLevel = 0f
    private var phase = 0f
    private var active = false

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val barRect = RectF()
    private val barWidthPx = dp(4f)
    private val barGapPx = dp(5f)
    private val cornerRadiusPx = dp(2f)

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!active) return
            phase += 0.28f
            val center = (barCount - 1) / 2f
            for (i in 0 until barCount) {
                val distNorm = abs(i - center) / center // 0 at center, 1 at edge
                val envelope = 1f - 0.68f * distNorm * distNorm
                val ripple = 0.72f + 0.28f * sin(phase + i * 0.72f).toFloat()
                val desired = (0.14f + targetLevel * 0.86f * envelope * ripple).coerceIn(0.12f, 1f)
                barHeights[i] += (desired - barHeights[i]) * 0.38f
            }
            invalidate()
            postDelayed(this, 33L)
        }
    }

    fun setBarColor(color: Int) {
        paint.color = color
        invalidate()
    }

    fun updateLevel(level: Float) {
        targetLevel = level.coerceIn(0f, 1f)
    }

    fun setAnimating(running: Boolean) {
        if (active == running) return
        active = running
        removeCallbacks(tickRunnable)
        if (running) {
            post(tickRunnable)
        } else {
            targetLevel = 0f
            for (i in 0 until barCount) {
                barHeights[i] = 0.14f
            }
            invalidate()
        }
    }

    override fun onDetachedFromWindow() {
        setAnimating(false)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val totalW = barCount * barWidthPx + (barCount - 1) * barGapPx
        var x = (width - totalW) / 2f
        val maxH = (height - paddingTop - paddingBottom).toFloat().coerceAtLeast(dp(8f))
        val cy = paddingTop + maxH / 2f
        for (i in 0 until barCount) {
            val h = (maxH * barHeights[i]).coerceAtLeast(dp(4f))
            barRect.set(x, cy - h / 2f, x + barWidthPx, cy + h / 2f)
            canvas.drawRoundRect(barRect, cornerRadiusPx, cornerRadiusPx, paint)
            x += barWidthPx + barGapPx
        }
    }
}
