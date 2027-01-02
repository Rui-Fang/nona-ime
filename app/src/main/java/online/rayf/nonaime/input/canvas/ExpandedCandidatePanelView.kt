package online.rayf.nonaime.input.canvas

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import online.rayf.nonaime.R
import online.rayf.nonaime.data.InputFeedbacks
import online.rayf.nonaime.data.prefs.NonaPrefs
import online.rayf.nonaime.data.theme.Theme
import online.rayf.nonaime.data.theme.ThemeManager
import online.rayf.nonaime.engine.EngineCandidate
import online.rayf.nonaime.engine.T9SyllableOption
import online.rayf.nonaime.input.candidates.CandidateEmojiMode
import online.rayf.nonaime.input.candidates.DynamicCandidateProvider
import online.rayf.nonaime.input.popup.EmojiModifier
import online.rayf.nonaime.utils.dp
import kotlin.math.ceil
import kotlin.math.max

/**
 * Expanded candidate panel matching v0.1 (`ExpandedCandidateLayout` + `BaseExpandedCandidateWindow`):
 * - Left column (16.5%): scrollable T9 syllable rail + pinned `解锁` (when locked) and `单字` filter toggle.
 * - Center adaptive grid: skips top-bar visible candidates (`offset`) to avoid duplication, renders comments,
 *   hairline cell dividers, press feedback, and dynamic row height matching `candidateFontSize`.
 * - Right action column (17.5%): Page Up (`↑`), Page Down (`↓`), hold-to-repeat Backspace (`⌫`), Return (`↵`).
 */
class ExpandedCandidatePanelView(context: Context) : LinearLayout(context) {

    interface Listener {
        fun onCandidateClick(engineIndex: Int, candidate: EngineCandidate)
        fun onCandidateLongPress(engineIndex: Int, candidate: EngineCandidate)
        fun onT9SyllableClick(option: T9SyllableOption)
        fun onUnlockLastSyllable()
        fun onBackspace()
        fun onEnter()
        fun onClose()
    }

    var listener: Listener? = null

    private data class DisplayCandidate(
        val engineIndex: Int,
        val candidate: EngineCandidate,
        val spanUnits: Int
    )

    private val handler = Handler(Looper.getMainLooper())
    private var theme: Theme? = null
    private var customTypeface: Typeface? = null
    private var rawCandidates: List<EngineCandidate> = emptyList()
    private var lastMeasuredGridWidth: Int = 0
    private var lastRawQuery: String = ""
    private var lastIsComposing: Boolean = false
    private var currentCandidates: List<DisplayCandidate> = emptyList()
    private var currentT9Options: List<T9SyllableOption> = emptyList()
    private var currentHasLocks: Boolean = false
    private var currentOffset: Int = 0
    private var primaryEngineIndex: Int = 0
    private var singleCharOnly: Boolean = false
    private var bsRepeating = false
    private var bsConsumed = false

    private val bsRepeatRunnable: Runnable = object : Runnable {
        override fun run() {
            if (!bsRepeating) return
            bsConsumed = true
            if (NonaPrefs.getInstance().keyboard.hapticOnRepeat.getValue()) {
                InputFeedbacks.hapticFeedback(rightBackspaceBtn)
            }
            listener?.onBackspace()
            handler.postDelayed(this, 55L)
        }
    }

    private fun touchRipple(t: Theme, radiusDp: Float = 6f): RippleDrawable {
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp)
            setColor(0xFFFFFFFF.toInt())
        }
        return RippleDrawable(ColorStateList.valueOf(t.keyPressHighlightColor), null, mask)
    }

    private class SylHolder(val root: LinearLayout, val tv: TextView, val divider: View) :
        RecyclerView.ViewHolder(root)

    private val syllableAdapter = object : RecyclerView.Adapter<SylHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SylHolder {
            val container = LinearLayout(parent.context).apply {
                orientation = VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(40)
                )
            }
            val tv = TextView(parent.context).apply {
                gravity = Gravity.CENTER
                textSize = 15.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val div = View(parent.context)
            container.addView(tv, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
            container.addView(
                div,
                LayoutParams(LayoutParams.MATCH_PARENT, dp(1)).apply {
                    leftMargin = dp(8)
                    rightMargin = dp(8)
                }
            )
            return SylHolder(container, tv, div)
        }

        override fun getItemCount(): Int = currentT9Options.size

        override fun onBindViewHolder(holder: SylHolder, position: Int) {
            val opt = currentT9Options[position]
            holder.tv.text = opt.label
            holder.tv.typeface = customTypeface ?: Typeface.DEFAULT
            theme?.let { t ->
                holder.tv.setTextColor(t.keyTextColor)
                holder.divider.setBackgroundColor(t.dividerColor)
                holder.root.background = touchRipple(t, 6f)
            }
            holder.divider.visibility = if (position < currentT9Options.lastIndex) VISIBLE else INVISIBLE
            holder.root.setOnClickListener {
                InputFeedbacks.hapticFeedback(holder.root)
                listener?.onT9SyllableClick(opt)
            }
        }
    }

    private val syllableRailView = RecyclerView(context).apply {
        layoutManager = LinearLayoutManager(context)
        adapter = syllableAdapter
        itemAnimator = null
    }

    private val pinnedDivider = View(context)

    private val unlockBtn = TextView(context).apply {
        text = "解锁"
        gravity = Gravity.CENTER
        textSize = 14f
        visibility = GONE
        setOnClickListener {
            InputFeedbacks.hapticFeedback(this)
            listener?.onUnlockLastSyllable()
        }
    }

    private val singleCharBtn = TextView(context).apply {
        text = "单字"
        gravity = Gravity.CENTER
        textSize = 14f
        setOnClickListener {
            InputFeedbacks.hapticFeedback(this)
            singleCharOnly = !singleCharOnly
            refreshPinnedStyle()
            rebuildCandidateList()
        }
    }

    private val leftColumn = LinearLayout(context).apply {
        orientation = VERTICAL
        addView(syllableRailView, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(pinnedDivider, LayoutParams(LayoutParams.MATCH_PARENT, dp(1)))
        addView(unlockBtn, LayoutParams(LayoutParams.MATCH_PARENT, dp(36)))
        addView(singleCharBtn, LayoutParams(LayoutParams.MATCH_PARENT, dp(36)))
    }

    private val railDivider = View(context)

    private class CandHolder(val root: LinearLayout, val tv: TextView, val commentTv: TextView) :
        RecyclerView.ViewHolder(root)

    private fun candidateRowHeightPx(): Int {
        val fontSp = NonaPrefs.getInstance().keyboard.candidateFontSize.getValue().toFloat()
        val fontPx = fontSp * resources.displayMetrics.scaledDensity
        return max(dp(42), ceil(fontPx + dp(20)).toInt())
    }

    private val gridAdapter = object : RecyclerView.Adapter<CandHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CandHolder {
            val box = LinearLayout(parent.context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(4), dp(6), dp(4))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    candidateRowHeightPx()
                )
            }
            val tv = TextView(parent.context).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val commentTv = TextView(parent.context).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                setPadding(dp(3), 0, 0, 0)
                visibility = GONE
            }
            box.addView(tv, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            box.addView(commentTv, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            return CandHolder(box, tv, commentTv)
        }

        override fun getItemCount(): Int = currentCandidates.size

        override fun onBindViewHolder(holder: CandHolder, position: Int) {
            val item = currentCandidates[position]
            val c = item.candidate
            val t = theme
            val rowH = candidateRowHeightPx()
            if (holder.root.layoutParams.height != rowH) {
                holder.root.layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    rowH
                )
            }
            val kb = NonaPrefs.getInstance().keyboard
            val fontSp = kb.candidateFontSize.getValue().toFloat()
            val tf = customTypeface ?: Typeface.DEFAULT
            val isPrimary = lastIsComposing && item.engineIndex >= 0 && item.engineIndex == primaryEngineIndex
            val useColor = isPrimary && kb.candidateHighlightFirst.getValue()
            val useBold = isPrimary && kb.candidateBoldFirst.getValue()
            holder.tv.text = CandidateStripView.sanitizeDisplay(c.display, maxCodePoints = 48)
            holder.tv.textSize = fontSp
            holder.tv.typeface = tf
            holder.tv.paint.isFakeBoldText = useBold
            if (c.comment.isNotEmpty()) {
                holder.commentTv.text = c.comment
                holder.commentTv.textSize = fontSp * 0.62f
                holder.commentTv.typeface = tf
                holder.commentTv.visibility = VISIBLE
            } else {
                holder.commentTv.visibility = GONE
            }
            if (t != null) {
                holder.tv.setTextColor(
                    if (useColor) t.accentKeyBackgroundColor else t.candidateTextColor
                )
                holder.commentTv.setTextColor(t.candidateCommentColor)
                holder.root.background = touchRipple(t, 6f)
            }
            holder.root.setOnClickListener {
                InputFeedbacks.hapticFeedback(holder.root)
                listener?.onCandidateClick(item.engineIndex, c)
            }
            holder.root.setOnLongClickListener {
                if (item.engineIndex < 0 || c.source == EngineCandidate.SOURCE_SYNTHETIC_DIRECT) {
                    return@setOnLongClickListener false
                }
                InputFeedbacks.hapticFeedback(holder.root, longPress = true)
                listener?.onCandidateLongPress(item.engineIndex, c)
                true
            }
        }
    }

    private val gridLayoutManager = GridLayoutManager(context, 12).apply {
        spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int {
                return currentCandidates.getOrNull(position)?.spanUnits ?: 2
            }
        }
    }

    private val gridDividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = max(1f, 0.6f * resources.displayMetrics.density)
    }

    private val recyclerView = RecyclerView(context).apply {
        addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ ->
            val w = r - l
            if (w > 0 && w != lastMeasuredGridWidth && rawCandidates.isNotEmpty()) {
                post {
                    if (isAttachedToWindow && width != lastMeasuredGridWidth && rawCandidates.isNotEmpty()) {
                        rebuildCandidateList(resetScroll = false)
                    }
                }
            }
        }
        layoutManager = gridLayoutManager
        adapter = gridAdapter
        itemAnimator = null
        addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun onDrawOver(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
                var lastBottom = Int.MIN_VALUE
                val inset = dp(8).toFloat()
                val rightEdge = parent.width - inset
                for (i in 0 until parent.childCount) {
                    val child = parent.getChildAt(i)
                    val b = child.bottom
                    if (b != lastBottom) {
                        lastBottom = b
                        c.drawLine(inset, b.toFloat(), rightEdge, b.toFloat(), gridDividerPaint)
                    }
                }
            }
        })
    }

    private val rightDivider = View(context)

    private val pageUpBtn = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setImageResource(R.drawable.ic_baseline_arrow_upward_24)
        setOnClickListener {
            InputFeedbacks.hapticFeedback(this)
            val delta = (recyclerView.height * 0.85f).toInt().coerceAtLeast(dp(80))
            recyclerView.smoothScrollBy(0, -delta)
        }
    }

    private val pageDownBtn = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setImageResource(R.drawable.ic_baseline_arrow_downward_24)
        setOnClickListener {
            InputFeedbacks.hapticFeedback(this)
            val delta = (recyclerView.height * 0.85f).toInt().coerceAtLeast(dp(80))
            recyclerView.smoothScrollBy(0, delta)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private val rightBackspaceBtn: ImageView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setImageResource(R.drawable.ic_baseline_backspace_24)
        setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    InputFeedbacks.hapticFeedback(v)
                    bsRepeating = true
                    bsConsumed = false
                    handler.removeCallbacks(bsRepeatRunnable)
                    handler.postDelayed(bsRepeatRunnable, 360L)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    bsRepeating = false
                    handler.removeCallbacks(bsRepeatRunnable)
                    if (!bsConsumed) {
                        listener?.onBackspace()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    bsRepeating = false
                    handler.removeCallbacks(bsRepeatRunnable)
                    true
                }
                else -> false
            }
        }
    }

    private val rightEnterBtn = TextView(context).apply {
        text = "换行"
        gravity = Gravity.CENTER
        textSize = 14.5f
        setOnClickListener {
            InputFeedbacks.hapticFeedback(this)
            listener?.onEnter()
        }
    }

    private val rightColumn = LinearLayout(context).apply {
        orientation = VERTICAL
        val pad = dp(3)
        setPadding(pad, pad, pad, pad)
        addView(pageUpBtn, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply { bottomMargin = dp(4) })
        addView(pageDownBtn, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply { bottomMargin = dp(4) })
        addView(rightBackspaceBtn, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply { bottomMargin = dp(4) })
        addView(rightEnterBtn, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1.15f))
    }

    init {
        orientation = HORIZONTAL
        addView(leftColumn, LayoutParams(0, LayoutParams.MATCH_PARENT, 0.165f))
        addView(railDivider, LayoutParams(dp(1), LayoutParams.MATCH_PARENT))
        addView(recyclerView, LayoutParams(0, LayoutParams.MATCH_PARENT, 0.66f))
        addView(rightDivider, LayoutParams(dp(1), LayoutParams.MATCH_PARENT))
        addView(rightColumn, LayoutParams(0, LayoutParams.MATCH_PARENT, 0.175f))
    }

    override fun onDetachedFromWindow() {
        bsRepeating = false
        handler.removeCallbacks(bsRepeatRunnable)
        super.onDetachedFromWindow()
    }

    fun setEnterLabel(label: String) {
        rightEnterBtn.text = label
    }

    private fun refreshPinnedStyle() {
        val t = theme ?: return
        unlockBtn.visibility = if (currentHasLocks) VISIBLE else GONE
        unlockBtn.setTextColor(t.altKeyTextColor)
        unlockBtn.background = touchRipple(t, 6f)
        singleCharBtn.setTextColor(if (singleCharOnly) t.accentKeyBackgroundColor else t.altKeyTextColor)
        singleCharBtn.typeface = if (singleCharOnly) Typeface.DEFAULT_BOLD else (customTypeface ?: Typeface.DEFAULT)
        singleCharBtn.background = if (singleCharOnly) {
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(6).toFloat()
                setColor(t.keyPressHighlightColor)
            }
        } else {
            touchRipple(t, 6f)
        }
    }

    private fun actionCardBg(color: Int, t: Theme): RippleDrawable {
        val radius = dp(ThemeManager.prefs.keyRadius.getValue().toFloat())
        val content = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(color)
        }
        return RippleDrawable(ColorStateList.valueOf(t.keyPressHighlightColor), content, content)
    }

    fun applyTheme(t: Theme, typeface: Typeface? = null) {
        theme = t
        customTypeface = typeface
        val keyBorder = ThemeManager.prefs.keyBorder.getValue()
        if (t is Theme.Custom) {
            background = null
        } else {
            setBackgroundColor(if (keyBorder) t.backgroundColor else t.keyboardColor)
        }
        val keyRadiusPx = dp(ThemeManager.prefs.keyRadius.getValue().toFloat())
        val leftLp = leftColumn.layoutParams as LayoutParams
        if (keyBorder) {
            val inset = dp(4)
            leftLp.setMargins(inset, inset, dp(2), inset)
            leftColumn.layoutParams = leftLp
            leftColumn.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = keyRadiusPx
                setColor(t.altKeyBackgroundColor)
            }
        } else {
            leftLp.setMargins(0, 0, 0, 0)
            leftColumn.layoutParams = leftLp
            leftColumn.background = null
        }
        railDivider.setBackgroundColor(t.dividerColor)
        pinnedDivider.setBackgroundColor(t.dividerColor)
        rightDivider.setBackgroundColor(t.dividerColor)
        rightDivider.visibility = if (keyBorder) GONE else VISIBLE
        railDivider.visibility = if (!keyBorder && leftColumn.visibility == VISIBLE) VISIBLE else GONE
        gridDividerPaint.color = t.dividerColor

        val altCard = if (keyBorder) actionCardBg(t.altKeyBackgroundColor, t) else touchRipple(t, 6f)
        pageUpBtn.setColorFilter(t.altKeyTextColor)
        pageUpBtn.background = altCard
        pageDownBtn.setColorFilter(t.altKeyTextColor)
        pageDownBtn.background = if (keyBorder) actionCardBg(t.altKeyBackgroundColor, t) else touchRipple(t, 6f)
        rightBackspaceBtn.setColorFilter(t.altKeyTextColor)
        rightBackspaceBtn.background = if (keyBorder) actionCardBg(t.altKeyBackgroundColor, t) else touchRipple(t, 6f)
        rightEnterBtn.setTextColor(t.accentKeyTextColor)
        rightEnterBtn.typeface = typeface ?: Typeface.DEFAULT
        rightEnterBtn.background = actionCardBg(t.accentKeyBackgroundColor, t)

        refreshPinnedStyle()
        val isLandscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val totalSpan = if (isLandscape) 16 else 12
        if (gridLayoutManager.spanCount != totalSpan) {
            gridLayoutManager.spanCount = totalSpan
        }
        if (rawCandidates.isNotEmpty()) {
            rebuildCandidateList()
        } else {
            syllableAdapter.notifyDataSetChanged()
            gridAdapter.notifyDataSetChanged()
        }
    }

    fun resetFilters() {
        singleCharOnly = false
        refreshPinnedStyle()
    }

    fun refreshFirstCandidateStyle() {
        if (currentCandidates.isNotEmpty()) {
            gridAdapter.notifyDataSetChanged()
        }
    }

    private var touchActive = false

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        touchActive = event.actionMasked != MotionEvent.ACTION_UP && event.actionMasked != MotionEvent.ACTION_CANCEL
        val handled = super.dispatchTouchEvent(event)
        if (!handled) touchActive = false
        return handled
    }

    fun isInteracting(): Boolean = touchActive || isUserScrolled()

    fun isUserScrolled(): Boolean =
        recyclerView.canScrollVertically(-1) || recyclerView.scrollState != RecyclerView.SCROLL_STATE_IDLE

    fun update(
        candidates: List<EngineCandidate>,
        t9Options: List<T9SyllableOption> = emptyList(),
        hasLocks: Boolean = false,
        offset: Int = 0,
        rawQuery: String = "",
        isComposing: Boolean = false
    ) {
        rawCandidates = candidates
        lastRawQuery = rawQuery
        lastIsComposing = isComposing
        currentHasLocks = hasLocks
        currentOffset = offset.coerceAtLeast(0)

        val isLandscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val totalSpan = if (isLandscape) 16 else 12
        if (gridLayoutManager.spanCount != totalSpan) {
            gridLayoutManager.spanCount = totalSpan
        }

        val optionsChanged = currentT9Options != t9Options
        currentT9Options = t9Options
        val showLeft = t9Options.isNotEmpty() || hasLocks || singleCharOnly || candidates.any { isSingleCjk(it.display) }
        val keyBorder = ThemeManager.prefs.keyBorder.getValue()
        leftColumn.visibility = if (showLeft) VISIBLE else GONE
        railDivider.visibility = if (showLeft && !keyBorder) VISIBLE else GONE
        rightDivider.visibility = if (keyBorder) GONE else VISIBLE
        syllableRailView.visibility = if (t9Options.isNotEmpty()) VISIBLE else GONE
        pinnedDivider.visibility = if (t9Options.isNotEmpty()) VISIBLE else GONE
        (recyclerView.layoutParams as LayoutParams).weight = if (showLeft) 0.66f else 0.825f
        leftColumn.requestLayout()
        syllableAdapter.notifyDataSetChanged()
        if (optionsChanged && t9Options.isNotEmpty()) {
            syllableRailView.scrollToPosition(0)
        }
        refreshPinnedStyle()
        rebuildCandidateList()
    }

    fun updateOffset(offset: Int) {
        val clamped = offset.coerceAtLeast(0)
        if (currentOffset != clamped && rawCandidates.isNotEmpty()) {
            currentOffset = clamped
            rebuildCandidateList()
        }
    }

    private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val commentPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)

    private fun rebuildCandidateList(resetScroll: Boolean = true) {
        val prefs = NonaPrefs.getInstance()
        val emojiMode = prefs.keyboard.candidateEmojiMode.getValue()
        val enableDateTime = prefs.engine.enableDynamicDateTime.getValue()
        val totalSpan = gridLayoutManager.spanCount
        val metrics = resources.displayMetrics
        lastMeasuredGridWidth = recyclerView.width
        val gridWidth = lastMeasuredGridWidth.takeIf { it > 0 }
            ?: (metrics.widthPixels * if (leftColumn.visibility == VISIBLE) 0.66f else 0.825f).toInt()
        val fontSp = prefs.keyboard.candidateFontSize.getValue().toFloat()
        labelPaint.typeface = customTypeface ?: Typeface.DEFAULT
        labelPaint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, fontSp, metrics)
        commentPaint.typeface = labelPaint.typeface
        commentPaint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, fontSp * 0.62f, metrics)
        val resolved = DynamicCandidateProvider.augment(
            rawCandidates = rawCandidates,
            rawQuery = lastRawQuery,
            isComposing = lastIsComposing,
            emojiMode = emojiMode,
            enableDateTime = enableDateTime,
            isEmojiCandidate = CandidateStripView::isEmojiCandidate,
            isValidEmoji = EmojiModifier::isValidEmoji
        )
        val primary = ArrayList<DisplayCandidate>(resolved.size)
        for (r in resolved) {
            val c = r.candidate
            if (singleCharOnly && !isSingleCjk(c.display)) continue
            val label = CandidateStripView.sanitizeDisplay(c.display, maxCodePoints = 48)
            val commentWidth = if (c.comment.isEmpty()) 0f else dp(3) + commentPaint.measureText(c.comment)
            val needed = labelPaint.measureText(label) + commentWidth + dp(12) + dp(4)
            primary.add(DisplayCandidate(r.engineIndex, c, chooseGridSpan(needed, gridWidth, totalSpan)))
        }
        primaryEngineIndex = primary.firstOrNull { it.engineIndex >= 0 }?.engineIndex ?: 0

        // Skip candidates already visible in top bar when not filtering (matching v0.1 dedup offset)
        val startIdx = if (!singleCharOnly && currentOffset in 1 until primary.size) currentOffset else 0
        currentCandidates = if (startIdx > 0) primary.subList(startIdx, primary.size) else primary
        gridAdapter.notifyDataSetChanged()
        if (resetScroll) recyclerView.scrollToPosition(0)
    }

    private fun isSingleCjk(text: String): Boolean {
        if (text.isEmpty()) return false
        val cpCount = text.codePointCount(0, text.length)
        if (cpCount != 1) return false
        val cp = text.codePointAt(0)
        return cp in 0x4E00..0x9FFF || cp in 0x3400..0x4DBF || cp in 0x20000..0x2A6DF
    }
}

private val portraitSpans = intArrayOf(2, 3, 4, 6, 12)
private val landscapeSpans = intArrayOf(2, 4, 8, 16)

internal fun chooseGridSpan(neededPx: Float, gridWidthPx: Int, totalSpan: Int): Int {
    val spans = if (totalSpan == 12) portraitSpans else landscapeSpans
    val unit = gridWidthPx / totalSpan.toFloat()
    return spans.firstOrNull { it * unit >= neededPx } ?: totalSpan
}
