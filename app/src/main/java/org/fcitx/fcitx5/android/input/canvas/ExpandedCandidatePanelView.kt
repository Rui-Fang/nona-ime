package org.fcitx.fcitx5.android.input.canvas

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.fcitx.fcitx5.android.data.InputFeedbacks
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.engine.EngineCandidate
import org.fcitx.fcitx5.android.engine.T9SyllableOption
import org.fcitx.fcitx5.android.input.candidates.CandidateEmojiMode
import splitties.dimensions.dp

/**
 * Expanded candidate panel:
 * - Preserves the left scrollable T9 syllable rail when T9 syllable options are available (matching v0.1.0).
 * - Uses an adaptive 12-unit GridLayoutManager so single characters pack densely while multi-character
 *   words and full sentences automatically span wider columns without truncation.
 * - No permanent stroke bar cluttering the top of the panel.
 */
class ExpandedCandidatePanelView(context: Context) : LinearLayout(context) {

    interface Listener {
        fun onCandidateClick(engineIndex: Int, candidate: EngineCandidate)
        fun onCandidateLongPress(engineIndex: Int, candidate: EngineCandidate)
        fun onT9SyllableClick(option: T9SyllableOption)
        fun onClose()
    }

    var listener: Listener? = null

    private data class DisplayCandidate(
        val engineIndex: Int,
        val candidate: EngineCandidate,
        val spanUnits: Int
    )

    private var theme: Theme? = null
    private var customTypeface: Typeface? = null
    private var currentCandidates: List<DisplayCandidate> = emptyList()
    private var currentT9Options: List<T9SyllableOption> = emptyList()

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
            customTypeface?.let { holder.tv.typeface = it }
            theme?.let { t ->
                holder.tv.setTextColor(t.keyTextColor)
                holder.divider.setBackgroundColor(t.dividerColor)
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
        visibility = GONE
    }

    private val railDivider = View(context).apply {
        visibility = GONE
    }

    private class CandHolder(val tv: TextView) : RecyclerView.ViewHolder(tv)

    private val gridAdapter = object : RecyclerView.Adapter<CandHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CandHolder {
            val tv = TextView(parent.context).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(8), dp(8), dp(8), dp(8))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(44)
                )
            }
            return CandHolder(tv)
        }

        override fun getItemCount(): Int = currentCandidates.size

        override fun onBindViewHolder(holder: CandHolder, position: Int) {
            val item = currentCandidates[position]
            val c = item.candidate
            val t = theme
            holder.tv.text = c.display
            holder.tv.textSize = AppPrefs.getInstance().keyboard.candidateFontSize.getValue().toFloat()
            customTypeface?.let { holder.tv.typeface = it }
            if (t != null) {
                holder.tv.setTextColor(if (position == 0) t.accentKeyBackgroundColor else t.candidateTextColor)
            }
            holder.tv.setOnClickListener {
                InputFeedbacks.hapticFeedback(holder.tv)
                listener?.onCandidateClick(item.engineIndex, c)
            }
            holder.tv.setOnLongClickListener {
                InputFeedbacks.hapticFeedback(holder.tv, longPress = true)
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

    private val recyclerView = RecyclerView(context).apply {
        layoutManager = gridLayoutManager
        adapter = gridAdapter
        itemAnimator = null
    }

    init {
        orientation = HORIZONTAL
        addView(syllableRailView, LayoutParams(0, LayoutParams.MATCH_PARENT, 0.165f))
        addView(railDivider, LayoutParams(dp(1), LayoutParams.MATCH_PARENT))
        addView(recyclerView, LayoutParams(0, LayoutParams.MATCH_PARENT, 0.835f))
    }

    fun applyTheme(t: Theme, typeface: Typeface? = null) {
        theme = t
        if (typeface != null) customTypeface = typeface
        val keyBorder = org.fcitx.fcitx5.android.data.theme.ThemeManager.prefs.keyBorder.getValue()
        if (t is Theme.Custom) {
            background = null
        } else {
            setBackgroundColor(if (keyBorder) t.backgroundColor else t.keyboardColor)
        }
        syllableRailView.background = if (keyBorder) {
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(t.altKeyBackgroundColor)
            }
        } else {
            null
        }
        railDivider.setBackgroundColor(t.dividerColor)
        syllableAdapter.notifyDataSetChanged()
        gridAdapter.notifyDataSetChanged()
    }

    fun update(
        candidates: List<EngineCandidate>,
        t9Options: List<T9SyllableOption> = emptyList()
    ) {
        val emojiMode = AppPrefs.getInstance().keyboard.candidateEmojiMode.getValue()
        val isLandscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val totalSpan = if (isLandscape) 16 else 12
        if (gridLayoutManager.spanCount != totalSpan) {
            gridLayoutManager.spanCount = totalSpan
        }

        val showRail = t9Options.isNotEmpty()
        val optionsChanged = currentT9Options != t9Options
        currentT9Options = t9Options
        syllableRailView.visibility = if (showRail) VISIBLE else GONE
        railDivider.visibility = if (showRail) VISIBLE else GONE
        (recyclerView.layoutParams as LayoutParams).weight = if (showRail) 0.835f else 1f
        syllableRailView.requestLayout()
        syllableAdapter.notifyDataSetChanged()
        if (showRail && optionsChanged) {
            syllableRailView.scrollToPosition(0)
        }

        val primary = ArrayList<DisplayCandidate>(candidates.size)
        val demoted = ArrayList<DisplayCandidate>()
        for (i in candidates.indices) {
            val c = candidates[i]
            val hasEmoji = isEmojiCandidate(c.display)
            if (hasEmoji && emojiMode == CandidateEmojiMode.Off) continue
            val item = DisplayCandidate(i, c, computeSpanUnits(c.display, totalSpan))
            if (hasEmoji && emojiMode == CandidateEmojiMode.Demoted) {
                demoted.add(item)
            } else {
                primary.add(item)
            }
        }
        primary.addAll(demoted)
        currentCandidates = primary
        gridAdapter.notifyDataSetChanged()
        recyclerView.scrollToPosition(0)
    }

    private fun computeSpanUnits(text: String, totalSpan: Int): Int {
        // Compute visual width in approximate CJK-character units (ASCII counts as ~0.6 char)
        var units = 0f
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            units += if (cp < 0x80) 0.62f else 1.0f
            i += Character.charCount(cp)
        }
        return when {
            units <= 1.6f -> 2
            units <= 2.6f -> 3
            units <= 4.2f -> 4
            units <= 6.5f -> 6
            units <= 9.5f -> (totalSpan / 2).coerceAtLeast(6)
            else -> totalSpan
        }.coerceAtMost(totalSpan)
    }

    private fun isEmojiCandidate(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            if (cp in 0x1F300..0x1FAFF || cp in 0x2600..0x27BF) return true
            i += Character.charCount(cp)
        }
        return false
    }
}
