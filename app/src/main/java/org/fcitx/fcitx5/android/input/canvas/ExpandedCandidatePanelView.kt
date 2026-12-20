package org.fcitx.fcitx5.android.input.canvas

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.fcitx.fcitx5.android.data.InputFeedbacks
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.engine.EngineCandidate
import splitties.dimensions.dp

/**
 * Expanded multi-column candidate panel with integrated 5-stroke filter bar (`一 丨 丿 丶 乙`).
 */
class ExpandedCandidatePanelView(context: Context) : LinearLayout(context) {

    interface Listener {
        fun onCandidateClick(engineIndex: Int, candidate: EngineCandidate)
        fun onPushStroke(digit: Char)
        fun onClearStroke()
        fun onClose()
    }

    var listener: Listener? = null

    private var theme: Theme? = null
    private var currentCandidates: List<EngineCandidate> = emptyList()

    private val strokeBar = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(6), dp(4), dp(6), dp(4))
    }

    private val strokeStatusText = TextView(context).apply {
        textSize = 13f
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(6), 0, dp(6), 0)
    }

    private val clearStrokeBtn = TextView(context).apply {
        text = "清空"
        textSize = 13f
        gravity = Gravity.CENTER
        setPadding(dp(10), dp(4), dp(10), dp(4))
        visibility = GONE
        setOnClickListener {
            InputFeedbacks.hapticFeedback(this)
            listener?.onClearStroke()
        }
    }

    private val strokeButtons = ArrayList<TextView>(5)

    private val gridAdapter = object : RecyclerView.Adapter<CandHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CandHolder {
            val tv = TextView(parent.context).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                setPadding(dp(6), dp(10), dp(6), dp(10))
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(44)
                )
            }
            return CandHolder(tv)
        }

        override fun getItemCount(): Int = currentCandidates.size

        override fun onBindViewHolder(holder: CandHolder, position: Int) {
            val c = currentCandidates[position]
            val t = theme
            holder.tv.text = c.display
            holder.tv.textSize = AppPrefs.getInstance().keyboard.candidateFontSize.getValue().toFloat()
            if (t != null) {
                holder.tv.setTextColor(if (position == 0) t.accentKeyBackgroundColor else t.candidateTextColor)
            }
            holder.tv.setOnClickListener {
                InputFeedbacks.hapticFeedback(holder.tv)
                listener?.onCandidateClick(position, c)
            }
        }
    }

    private class CandHolder(val tv: TextView) : RecyclerView.ViewHolder(tv)

    private val recyclerView = RecyclerView(context).apply {
        val spanCount = AppPrefs.getInstance().keyboard.expandedCandidateGridSpanCount.getValue().coerceIn(4, 10)
        layoutManager = GridLayoutManager(context, spanCount)
        adapter = gridAdapter
        itemAnimator = null
    }

    init {
        orientation = VERTICAL
        val strokes = listOf('1' to "一", '2' to "丨", '3' to "丿", '4' to "丶", '5' to "乙")
        for ((digit, label) in strokes) {
            val btn = TextView(context).apply {
                text = label
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(4), dp(10), dp(4))
                setOnClickListener {
                    InputFeedbacks.hapticFeedback(this)
                    listener?.onPushStroke(digit)
                }
            }
            strokeButtons.add(btn)
            strokeBar.addView(
                btn,
                LayoutParams(0, dp(34), 1f).apply {
                    marginStart = dp(2)
                    marginEnd = dp(2)
                }
            )
        }
        strokeBar.addView(strokeStatusText, LayoutParams(LayoutParams.WRAP_CONTENT, dp(34)))
        strokeBar.addView(clearStrokeBtn, LayoutParams(LayoutParams.WRAP_CONTENT, dp(34)))

        addView(strokeBar, LayoutParams(LayoutParams.MATCH_PARENT, dp(42)))
        addView(recyclerView, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
    }

    fun applyTheme(t: Theme) {
        theme = t
        setBackgroundColor(t.keyboardColor)
        strokeBar.setBackgroundColor(t.barColor)
        strokeStatusText.setTextColor(t.accentKeyBackgroundColor)
        clearStrokeBtn.setTextColor(t.altKeyTextColor)
        for (btn in strokeButtons) {
            btn.setTextColor(t.keyTextColor)
            btn.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(6).toFloat()
                setColor(t.keyBackgroundColor)
            }
        }
        gridAdapter.notifyDataSetChanged()
    }

    fun update(candidates: List<EngineCandidate>, strokeFilter: String, composing: Boolean) {
        currentCandidates = candidates
        strokeBar.visibility = if (composing) VISIBLE else GONE
        if (strokeFilter.isNotEmpty()) {
            val pretty = strokeFilter.map {
                when (it) {
                    '1' -> '一'
                    '2' -> '丨'
                    '3' -> '丿'
                    '4' -> '丶'
                    '5' -> '乙'
                    else -> it
                }
            }.joinToString("")
            strokeStatusText.text = pretty
            clearStrokeBtn.visibility = VISIBLE
        } else {
            strokeStatusText.text = ""
            clearStrokeBtn.visibility = GONE
        }
        val span = AppPrefs.getInstance().keyboard.expandedCandidateGridSpanCount.getValue().coerceIn(4, 10)
        (recyclerView.layoutManager as? GridLayoutManager)?.spanCount = span
        gridAdapter.notifyDataSetChanged()
        recyclerView.scrollToPosition(0)
    }
}
