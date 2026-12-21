package online.rayf.nonaime.input.canvas

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.widget.OverScroller
import online.rayf.nonaime.data.InputFeedbacks
import online.rayf.nonaime.data.prefs.NonaPrefs
import online.rayf.nonaime.data.theme.Theme
import online.rayf.nonaime.engine.EngineCandidate
import online.rayf.nonaime.input.candidates.CandidateEmojiMode
import kotlin.math.abs

/**
 * Single-View horizontal candidate strip: zero RecyclerView inflation, smooth touch drag/fling,
 * respects `candidateFontSize`, `disableCandidateAutoScale`, and `candidateEmojiMode`.
 */
class CandidateStripView(context: Context) : View(context) {

    interface Listener {
        fun onCandidateClick(engineIndex: Int, candidate: EngineCandidate)
        fun onCandidateLongPress(engineIndex: Int, candidate: EngineCandidate)
    }

    var listener: Listener? = null

    private data class DisplayItem(
        val engineIndex: Int,
        val candidate: EngineCandidate,
        val displayLabel: String,
        var left: Float = 0f,
        var right: Float = 0f
    )

    companion object {
        fun isEmojiCandidate(s: String): Boolean {
            var i = 0
            while (i < s.length) {
                val cp = s.codePointAt(i)
                if (cp in 0x1F000..0x1FAFF ||
                    cp in 0x2300..0x23FF ||
                    cp in 0x2600..0x27BF ||
                    cp in 0x2B50..0x2B55 ||
                    cp == 0x20E3
                ) {
                    return true
                }
                i += Character.charCount(cp)
            }
            return false
        }

        fun sanitizeDisplay(raw: String, maxCodePoints: Int = 36): String {
            var needsClean = false
            for (ch in raw) {
                if (ch == '\n' || ch == '\r' || ch == '\t') {
                    needsClean = true
                    break
                }
            }
            val cleaned = if (needsClean) {
                raw.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ').replace('\t', ' ')
            } else {
                raw
            }
            if (cleaned.length <= maxCodePoints) return cleaned
            val cpCount = cleaned.codePointCount(0, cleaned.length)
            if (cpCount <= maxCodePoints) return cleaned
            val endIdx = cleaned.offsetByCodePoints(0, maxCodePoints - 1)
            return cleaned.substring(0, endIdx) + "…"
        }
    }

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
    private val scroller = OverScroller(context)
    private var velocityTracker: VelocityTracker? = null

    private val items = ArrayList<DisplayItem>(48)
    private var rawCandidates: List<EngineCandidate> = emptyList()
    private var contentWidth = 0f
    private var scrollXPos = 0f
    private var pressedIdx = -1
    private var downX = 0f
    private var lastX = 0f
    private var dragging = false
    private var longPressFired = false

    var onOverflowChanged: ((hasOverflow: Boolean, displayedCount: Int) -> Unit)? = null
    var onScrollNearEnd: (() -> Unit)? = null
    private var nearEndNotified = false

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val commentPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pressPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 1f * density
    }
    private val pressRect = RectF()
    private var theme: Theme? = null

    private val longPressRunnable = Runnable {
        if (!dragging && pressedIdx in items.indices) {
            longPressFired = true
            InputFeedbacks.hapticFeedback(this, longPress = true)
            val item = items[pressedIdx]
            listener?.onCandidateLongPress(item.engineIndex, item.candidate)
            pressedIdx = -1
            invalidate()
        }
    }

    fun applyTheme(t: Theme, typeface: Typeface? = null) {
        theme = t
        val fontSp = NonaPrefs.getInstance().keyboard.candidateFontSize.getValue().toFloat()
        textPaint.color = t.candidateTextColor
        textPaint.textSize = fontSp * scaledDensity
        commentPaint.color = t.candidateCommentColor
        commentPaint.textSize = (fontSp * 0.62f) * scaledDensity
        pressPaint.color = t.keyPressHighlightColor
        dividerPaint.color = t.dividerColor
        val effectiveTypeface = typeface ?: Typeface.DEFAULT
        textPaint.typeface = effectiveTypeface
        commentPaint.typeface = effectiveTypeface
        if (rawCandidates.isNotEmpty()) {
            updateCandidates(rawCandidates)
        } else {
            recomputeLayout()
            invalidate()
        }
    }

    fun updateCandidates(raw: List<EngineCandidate>, preserveScroll: Boolean = false) {
        rawCandidates = raw
        val emojiMode = NonaPrefs.getInstance().keyboard.candidateEmojiMode.getValue()
        val fontSp = NonaPrefs.getInstance().keyboard.candidateFontSize.getValue().toFloat()
        textPaint.textSize = fontSp * scaledDensity
        commentPaint.textSize = (fontSp * 0.62f) * scaledDensity

        items.clear()
        val demoted = ArrayList<DisplayItem>()
        for (i in raw.indices) {
            val c = raw[i]
            val hasEmoji = isEmojiCandidate(c.display)
            if (hasEmoji && emojiMode == CandidateEmojiMode.Off) continue
            val item = DisplayItem(i, c, sanitizeDisplay(c.display))
            if (hasEmoji && emojiMode == CandidateEmojiMode.Demoted) {
                demoted.add(item)
            } else {
                items.add(item)
            }
        }
        items.addAll(demoted)
        recomputeLayout()
        if (preserveScroll) {
            scrollXPos = scrollXPos.coerceIn(0f, maxScroll())
        } else {
            scroller.abortAnimation()
            scrollXPos = 0f
            pressedIdx = -1
        }
        nearEndNotified = false
        notifyOverflow()
        invalidate()
    }

    fun displayedItemCount(): Int = items.size

    fun firstEngineIndexOrZero(): Int = items.firstOrNull()?.engineIndex ?: 0

    override fun onDetachedFromWindow() {
        removeCallbacks(longPressRunnable)
        scroller.abortAnimation()
        velocityTracker?.recycle()
        velocityTracker = null
        pressedIdx = -1
        dragging = false
        super.onDetachedFromWindow()
    }

    /** Number of fully visible candidates from index 0 in the current bar width (used as expanded dedup offset). */
    fun visibleFullyFitCount(): Int {
        if (width <= 0 || items.isEmpty()) return 0
        var count = 0
        for (item in items) {
            if (item.right <= width + 2f * density) {
                count++
            } else {
                break
            }
        }
        return count
    }

    fun hasOverflow(): Boolean {
        if (items.isEmpty()) return false
        if (width <= 0) return items.size > 4
        return contentWidth > width + 2f * density
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        notifyOverflow()
    }

    private fun notifyOverflow() {
        onOverflowChanged?.invoke(hasOverflow(), items.size)
    }

    private fun recomputeLayout() {
        val padH = 12f * density
        val minW = 42f * density
        var x = 4f * density
        for (item in items) {
            val tw = textPaint.measureText(item.displayLabel)
            val cw = if (item.candidate.comment.isNotEmpty()) {
                commentPaint.measureText(item.candidate.comment) + 4f * density
            } else {
                0f
            }
            val w = (tw + cw + padH * 2f).coerceAtLeast(minW)
            item.left = x
            item.right = x + w
            x += w
        }
        contentWidth = x + 4f * density
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollXPos = scroller.currX.toFloat().coerceIn(0f, maxScroll())
            maybeNotifyNearEnd()
            postInvalidateOnAnimation()
        }
    }

    private fun maybeNotifyNearEnd() {
        val maxS = maxScroll()
        if (!nearEndNotified && maxS > 0f && scrollXPos >= maxS - 240f * density) {
            nearEndNotified = true
            onScrollNearEnd?.invoke()
        }
    }

    private fun maxScroll(): Float = (contentWidth - width).coerceAtLeast(0f)

    override fun onDraw(canvas: Canvas) {
        if (items.isEmpty()) return
        val fm = textPaint.fontMetrics
        val baseline = height * 0.5f - (fm.ascent + fm.descent) * 0.5f
        val divTop = height * 0.28f
        val divBot = height * 0.72f
        val radius = 6f * density
        val padH = 12f * density

        canvas.save()
        canvas.translate(-scrollXPos, 0f)
        val visLeft = scrollXPos
        val visRight = scrollXPos + width

        for (i in items.indices) {
            val item = items[i]
            if (item.right < visLeft) continue
            if (item.left > visRight) break

            if (i == pressedIdx) {
                pressRect.set(item.left + 2f * density, 4f * density, item.right - 2f * density, height - 4f * density)
                canvas.drawRoundRect(pressRect, radius, radius, pressPaint)
            }

            val disp = item.displayLabel
            val comm = item.candidate.comment
            val tw = textPaint.measureText(disp)
            val cw = if (comm.isNotEmpty()) commentPaint.measureText(comm) + 4f * density else 0f
            val totalTextW = tw + cw
            val startX = item.left + ((item.right - item.left) - totalTextW) * 0.5f

            val origColor = textPaint.color
            if (i == 0 && theme != null) {
                textPaint.color = theme!!.accentKeyBackgroundColor
            }
            canvas.drawText(disp, startX.coerceAtLeast(item.left + padH * 0.5f), baseline, textPaint)
            textPaint.color = origColor

            if (comm.isNotEmpty()) {
                canvas.drawText(comm, startX + tw + 4f * density, baseline, commentPaint)
            }

            if (i < items.lastIndex) {
                canvas.drawLine(item.right, divTop, item.right, divBot, dividerPaint)
            }
        }
        canvas.restore()
    }

    private fun findItemAt(rawX: Float): Int {
        val x = rawX + scrollXPos
        for (i in items.indices) {
            val it = items[i]
            if (x >= it.left && x < it.right) return i
        }
        return -1
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (items.isEmpty()) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                scroller.abortAnimation()
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().apply { addMovement(event) }
                downX = event.x
                lastX = event.x
                dragging = false
                longPressFired = false
                pressedIdx = findItemAt(event.x)
                removeCallbacks(longPressRunnable)
                if (pressedIdx >= 0) {
                    postDelayed(longPressRunnable, longPressTimeout)
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(event)
                val dxTotal = event.x - downX
                if (!dragging && abs(dxTotal) > touchSlop) {
                    dragging = true
                    pressedIdx = -1
                    removeCallbacks(longPressRunnable)
                }
                if (dragging) {
                    val delta = lastX - event.x
                    scrollXPos = (scrollXPos + delta).coerceIn(0f, maxScroll())
                    maybeNotifyNearEnd()
                    invalidate()
                }
                lastX = event.x
                return true
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPressRunnable)
                velocityTracker?.addMovement(event)
                if (dragging) {
                    velocityTracker?.computeCurrentVelocity(1000)
                    val vx = velocityTracker?.xVelocity ?: 0f
                    scroller.fling(
                        scrollXPos.toInt(), 0, (-vx).toInt(), 0,
                        0, maxScroll().toInt(), 0, 0
                    )
                    postInvalidateOnAnimation()
                } else if (!longPressFired && pressedIdx in items.indices) {
                    val item = items[pressedIdx]
                    InputFeedbacks.hapticFeedback(this)
                    listener?.onCandidateClick(item.engineIndex, item.candidate)
                }
                pressedIdx = -1
                dragging = false
                velocityTracker?.recycle()
                velocityTracker = null
                invalidate()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
                pressedIdx = -1
                dragging = false
                velocityTracker?.recycle()
                velocityTracker = null
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
