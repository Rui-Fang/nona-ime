package org.fcitx.fcitx5.android.input.canvas

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.engine.PreeditSpan
import kotlin.math.ceil

/**
 * Translucent preedit bar displayed above the candidate row when composing.
 * Renders locked T9 syllables with an underline and uses a clean semi-transparent
 * surface without a hard bordered rectangle.
 */
class PreeditBarView(context: Context) : View(context) {

    private var theme: Theme? = null
    private var spans: List<PreeditSpan> = emptyList()
    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 14f * scaledDensity
    }
    private val underlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 1.6f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val pillRect = RectF()

    fun applyTheme(t: Theme, typeface: Typeface? = null) {
        theme = t
        val base = t.barColor
        val alpha = 0xCC
        bgPaint.color = (alpha shl 24) or (base and 0x00FFFFFF)
        textPaint.color = t.candidateTextColor
        underlinePaint.color = t.accentKeyBackgroundColor
        if (typeface != null) textPaint.typeface = typeface
        invalidate()
    }

    fun updateSpans(newSpans: List<PreeditSpan>) {
        spans = newSpans
        val shouldShow = spans.isNotEmpty()
        visibility = if (shouldShow) VISIBLE else GONE
        if (shouldShow) {
            invalidate()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = ceil(26f * density).toInt()
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        if (spans.isEmpty()) return
        val padH = 10f * density
        val padV = 2f * density
        val fm = textPaint.fontMetrics
        val baseline = height * 0.5f - (fm.ascent + fm.descent) * 0.5f

        var totalW = 0f
        for (i in spans.indices) {
            totalW += textPaint.measureText(spans[i].text)
            if (i < spans.lastIndex) totalW += 3f * density
        }
        val innerMaxW = (width - 12f * density) - padH * 2f
        val pillW = (totalW + padH * 2f).coerceAtMost(width - 12f * density)
        pillRect.set(6f * density, padV, 6f * density + pillW, height - padV)
        val radius = 8f * density
        canvas.drawRoundRect(pillRect, radius, radius, bgPaint)

        canvas.save()
        canvas.clipRect(pillRect.left + padH * 0.5f, 0f, pillRect.right - padH * 0.5f, height.toFloat())
        // Keep active typing tail visible when long sentence exceeds available bar width
        val overflow = (totalW - innerMaxW).coerceAtLeast(0f)
        var x = pillRect.left + padH - overflow
        val underlineY = baseline + 2.5f * density
        for (i in spans.indices) {
            val sp = spans[i]
            val sw = textPaint.measureText(sp.text)
            canvas.drawText(sp.text, x, baseline, textPaint)
            if (sp.locked) {
                canvas.drawLine(x, underlineY, x + sw, underlineY, underlinePaint)
            }
            x += sw + 3f * density
        }
        canvas.restore()
    }
}
