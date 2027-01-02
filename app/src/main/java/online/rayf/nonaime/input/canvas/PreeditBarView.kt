package online.rayf.nonaime.input.canvas

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import online.rayf.nonaime.data.theme.Theme
import online.rayf.nonaime.engine.PreeditSpan
import kotlin.math.ceil

/**
 * Translucent flush-left preedit tab displayed directly above the candidate bar when composing,
 * matching v0.1 (`PreeditComponent` + `PreeditUi`):
 * - Flush left (`x = paddingLeft`) and flush bottom (resting directly on top of the candidate bar)
 * - Only top-right corner rounded (`10dp`), remaining corners square
 * - `0.78f` alpha translucent surface (`barColor` when borderless builtin, else `backgroundColor`)
 * - Right area completely transparent over the host app; `INVISIBLE` when empty so IME height never jumps
 * - Underlines locked T9 syllables and separates pinyin spans with real space width
 */
class PreeditBarView(context: Context) : View(context) {

    private var theme: Theme? = null
    private var spans: List<PreeditSpan> = emptyList()
    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = (0.75f * density).coerceAtLeast(1f)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 14.5f * scaledDensity
    }
    private val underlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 1.6f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val tabRect = RectF()
    private val tabPath = Path()
    private val topRightRadius = 10f * density
    private val tabRadii = floatArrayOf(0f, 0f, topRightRadius, topRightRadius, 0f, 0f, 0f, 0f)

    fun applyTheme(t: Theme, typeface: Typeface? = null) {
        theme = t
        // Merge seamlessly into InputTopBarView's barColor at ~92% opacity (0xEB) so host text never bleeds through
        val baseColor = t.barColor
        bgPaint.color = (0xEB shl 24) or (baseColor and 0x00FFFFFF)
        borderPaint.color = t.dividerColor
        textPaint.color = t.keyTextColor
        underlinePaint.color = t.accentKeyBackgroundColor
        textPaint.typeface = typeface ?: Typeface.DEFAULT
        invalidate()
    }

    fun updateSpans(newSpans: List<PreeditSpan>) {
        val targetVis = if (newSpans.isEmpty()) INVISIBLE else VISIBLE
        if (spans == newSpans && visibility == targetVis) return
        spans = newSpans
        visibility = targetVis
        if (targetVis == VISIBLE) {
            invalidate()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val fm = textPaint.fontMetrics
        val textH = fm.bottom - fm.top
        val h = ceil(textH + (4f + 5f) * density).toInt().coerceAtLeast(ceil(28f * density).toInt())
        setMeasuredDimension(w, h)
    }

    private fun shouldInsertSpaceBetween(prev: PreeditSpan, next: PreeditSpan): Boolean {
        val pLast = prev.text.lastOrNull() ?: return false
        val nFirst = next.text.firstOrNull() ?: return false
        // Adjacent committed CJK segments need no space; pinyin segments are space-separated
        val prevIsCjk = pLast.code in 0x4E00..0x9FFF || pLast.code in 0x3400..0x4DBF
        val nextIsCjk = nFirst.code in 0x4E00..0x9FFF || nFirst.code in 0x3400..0x4DBF
        return !(prevIsCjk && nextIsCjk)
    }

    override fun onDraw(canvas: Canvas) {
        if (spans.isEmpty()) return
        val padLeft = 10f * density
        val padRight = 12f * density
        val padTop = 4f * density
        val padBottom = 5f * density
        val spaceW = textPaint.measureText(" ")
        val fm = textPaint.fontMetrics
        val contentTop = padTop
        val contentBottom = height - padBottom
        val baseline = (contentTop + contentBottom) * 0.5f - (fm.ascent + fm.descent) * 0.5f

        var totalW = 0f
        for (i in spans.indices) {
            totalW += textPaint.measureText(spans[i].text)
            if (i < spans.lastIndex && shouldInsertSpaceBetween(spans[i], spans[i + 1])) {
                totalW += spaceW
            }
        }

        val leftEdge = paddingLeft.toFloat()
        val availW = (width - paddingLeft - paddingRight).toFloat().coerceAtLeast(padLeft + padRight + 1f)
        val innerMaxW = (availW - padLeft - padRight).coerceAtLeast(1f)
        val tabW = (totalW + padLeft + padRight).coerceAtMost(availW)

        // Flush left, flush bottom, top-right corner rounded 10dp (exact v0.1 PreeditComponent shape)
        tabRect.set(leftEdge, 0f, leftEdge + tabW, height.toFloat())
        tabPath.reset()
        tabPath.addRoundRect(tabRect, tabRadii, Path.Direction.CW)
        canvas.drawPath(tabPath, bgPaint)
        canvas.drawPath(tabPath, borderPaint)

        canvas.save()
        canvas.clipRect(tabRect.left + padLeft * 0.5f, 0f, tabRect.right - padRight * 0.5f, height.toFloat())
        // Keep active typing tail visible when a long sentence exceeds available width
        val overflow = (totalW - innerMaxW).coerceAtLeast(0f)
        var x = tabRect.left + padLeft - overflow
        val underlineY = baseline + 2.2f * density
        for (i in spans.indices) {
            val sp = spans[i]
            val sw = textPaint.measureText(sp.text)
            canvas.drawText(sp.text, x, baseline, textPaint)
            if (sp.locked) {
                canvas.drawLine(x, underlineY, x + sw, underlineY, underlinePaint)
            }
            x += sw
            if (i < spans.lastIndex && shouldInsertSpaceBetween(sp, spans[i + 1])) {
                x += spaceW
            }
        }
        canvas.restore()
    }
}
