package org.fcitx.fcitx5.android.input.canvas

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.InputFeedbacks
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.engine.EngineCandidate
import org.fcitx.fcitx5.android.engine.OpenCcModeOption
import org.fcitx.fcitx5.android.input.bar.ToolbarItem
import splitties.dimensions.dp

/**
 * Top 44dp bar of Nona IME:
 * - Idle mode: customizable toolbar items with rounded-rect touch feedback (no circular ripple)
 *   and properly sized `简`/`繁` label without underline, plus optional clipboard suggestion pill.
 * - Composing/Prediction mode: single-view horizontal [CandidateStripView] + expand chevron button.
 * - Sub-panel mode: panel title + back button.
 */
class InputTopBarView(context: Context) : FrameLayout(context) {

    interface Listener {
        fun onToolbarItemClick(item: ToolbarItem)
        fun onClipboardSuggestionClick(text: String)
        fun onToggleExpandCandidates()
        fun onBackToKeyboard()
        fun onCandidateClick(engineIndex: Int, candidate: EngineCandidate)
        fun onCandidateLongPress(engineIndex: Int, candidate: EngineCandidate)
    }

    var listener: Listener? = null

    private var theme: Theme? = null
    private var openCcMode: OpenCcModeOption = OpenCcModeOption.Off
    private var isExpanded = false
    private var panelTitle: String? = null
    private var clipSuggestionRaw: String? = null
    private var clipSuggestionDisplay: String? = null
    private val clipDismissRunnable = Runnable {
        clipSuggestionRaw = null
        clipSuggestionDisplay = null
        rebuildIdleButtons()
    }

    private val idleRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private val candidateRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = GONE
    }

    private val titleRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = GONE
    }

    val candidateStrip = CandidateStripView(context)

    private val expandButton = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setImageResource(R.drawable.ic_baseline_expand_more_24)
        setOnClickListener {
            InputFeedbacks.hapticFeedback(this)
            listener?.onToggleExpandCandidates()
        }
    }

    private val titleBackBtn = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setImageResource(R.drawable.ic_baseline_arrow_back_24)
        setOnClickListener {
            InputFeedbacks.hapticFeedback(this)
            listener?.onBackToKeyboard()
        }
    }

    private val titleTextView = TextView(context).apply {
        textSize = 15f
        gravity = Gravity.CENTER_VERTICAL
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val clipChip = TextView(context).apply {
        textSize = 13f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(10), dp(4), dp(10), dp(4))
        visibility = GONE
        setOnClickListener {
            val txt = clipSuggestionRaw ?: return@setOnClickListener
            InputFeedbacks.hapticFeedback(this)
            removeCallbacks(clipDismissRunnable)
            clipSuggestionRaw = null
            clipSuggestionDisplay = null
            visibility = GONE
            listener?.onClipboardSuggestionClick(txt)
        }
    }

    init {
        candidateStrip.listener = object : CandidateStripView.Listener {
            override fun onCandidateClick(engineIndex: Int, candidate: EngineCandidate) {
                listener?.onCandidateClick(engineIndex, candidate)
            }

            override fun onCandidateLongPress(engineIndex: Int, candidate: EngineCandidate) {
                listener?.onCandidateLongPress(engineIndex, candidate)
            }
        }

        candidateRow.addView(
            candidateStrip,
            LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f)
        )
        candidateRow.addView(
            expandButton,
            LinearLayout.LayoutParams(dp(42), LayoutParams.MATCH_PARENT)
        )

        titleRow.addView(
            titleBackBtn,
            LinearLayout.LayoutParams(dp(44), LayoutParams.MATCH_PARENT)
        )
        titleRow.addView(
            titleTextView,
            LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply {
                marginStart = dp(4)
            }
        )

        val h = dp(44)
        addView(idleRow, LayoutParams(LayoutParams.MATCH_PARENT, h))
        addView(candidateRow, LayoutParams(LayoutParams.MATCH_PARENT, h))
        addView(titleRow, LayoutParams(LayoutParams.MATCH_PARENT, h))
    }

    private fun roundedTouchBg(t: Theme): RippleDrawable {
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(8).toFloat()
            setColor(0xFFFFFFFF.toInt())
        }
        return RippleDrawable(ColorStateList.valueOf(t.keyPressHighlightColor), null, mask)
    }

    fun applyTheme(t: Theme, typeface: Typeface? = null) {
        theme = t
        setBackgroundColor(t.barColor)
        candidateStrip.applyTheme(t, typeface)
        expandButton.setColorFilter(t.altKeyTextColor)
        expandButton.background = roundedTouchBg(t)
        titleBackBtn.setColorFilter(t.altKeyTextColor)
        titleBackBtn.background = roundedTouchBg(t)
        titleTextView.setTextColor(t.keyTextColor)
        clipChip.setTextColor(t.keyTextColor)
        clipChip.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(8).toFloat()
            setColor(t.clipboardEntryColor)
        }
        rebuildIdleButtons()
    }

    fun updateOpenCcMode(mode: OpenCcModeOption) {
        if (openCcMode != mode) {
            openCcMode = mode
            rebuildIdleButtons()
        }
    }

    fun rebuildIdleButtons() {
        idleRow.removeAllViews()
        val t = theme ?: return
        val items = AppPrefs.getInstance().keyboard.toolbarItems.getValue()
            .ifEmpty { ToolbarItem.DEFAULT_ITEMS }

        if (!clipSuggestionRaw.isNullOrEmpty()) {
            clipChip.text = clipSuggestionDisplay ?: clipSuggestionRaw
            clipChip.visibility = VISIBLE
            idleRow.addView(
                clipChip,
                LinearLayout.LayoutParams(0, dp(32), 1f).apply {
                    marginStart = dp(8)
                    marginEnd = dp(4)
                }
            )
            // Keep hide/more button on right when clipboard chip is shown
            val more = makeIconButton(R.drawable.ic_baseline_more_horiz_24, t) {
                listener?.onToolbarItemClick(ToolbarItem.BuiltinItem(ToolbarItem.Builtin.StatusArea))
            }
            idleRow.addView(more, LinearLayout.LayoutParams(dp(44), dp(36)))
            return
        }

        for (item in items) {
            val view: View = when (item) {
                is ToolbarItem.PinnedAction -> {
                    val label = when (item.actionName) {
                        ToolbarItem.ACTION_CHTTRANS -> if (openCcMode.isTraditional) "繁" else "简"
                        ToolbarItem.ACTION_PINYIN_PREDICTION -> "联"
                        else -> item.actionName.take(1)
                    }
                    val active = when (item.actionName) {
                        ToolbarItem.ACTION_CHTTRANS -> openCcMode.isTraditional
                        ToolbarItem.ACTION_PINYIN_PREDICTION ->
                            AppPrefs.getInstance().engine.enablePrediction.getValue()
                        else -> false
                    }
                    TextView(context).apply {
                        text = label
                        // Matched cap-height with surrounding 24dp icons, no underline
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                        typeface = Typeface.DEFAULT_BOLD
                        gravity = Gravity.CENTER
                        setTextColor(if (active) t.accentKeyBackgroundColor else t.altKeyTextColor)
                        background = roundedTouchBg(t)
                        setOnClickListener {
                            InputFeedbacks.hapticFeedback(this)
                            listener?.onToolbarItemClick(item)
                        }
                    }
                }
                is ToolbarItem.BuiltinItem -> {
                    makeIconButton(item.builtin.iconRes, t) {
                        listener?.onToolbarItemClick(item)
                    }
                }
            }
            idleRow.addView(
                view,
                LinearLayout.LayoutParams(0, dp(36), 1f).apply {
                    marginStart = dp(2)
                    marginEnd = dp(2)
                }
            )
        }
    }

    private fun makeIconButton(iconRes: Int, t: Theme, onClick: () -> Unit): ImageView =
        ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setImageResource(iconRes)
            setColorFilter(t.altKeyTextColor)
            background = roundedTouchBg(t)
            setOnClickListener {
                InputFeedbacks.hapticFeedback(this)
                onClick()
            }
        }

    fun showClipboardSuggestion(rawText: String?, displayText: String? = rawText, timeoutSeconds: Int = 30) {
        removeCallbacks(clipDismissRunnable)
        clipSuggestionRaw = rawText?.takeIf { it.isNotBlank() }
        clipSuggestionDisplay = displayText?.takeIf { it.isNotBlank() }
        if (clipSuggestionRaw != null && timeoutSeconds > 0) {
            postDelayed(clipDismissRunnable, timeoutSeconds * 1000L)
        }
        rebuildIdleButtons()
    }

    fun clearClipboardSuggestion() {
        removeCallbacks(clipDismissRunnable)
        if (clipSuggestionRaw != null) {
            clipSuggestionRaw = null
            clipSuggestionDisplay = null
            rebuildIdleButtons()
        }
    }

    fun showCandidates(candidates: List<EngineCandidate>, expanded: Boolean) {
        isExpanded = expanded
        panelTitle = null
        titleRow.visibility = GONE
        if (candidates.isNotEmpty()) {
            candidateStrip.updateCandidates(candidates)
            expandButton.setImageResource(
                if (expanded) R.drawable.ic_baseline_expand_less_24
                else R.drawable.ic_baseline_expand_more_24
            )
            idleRow.visibility = GONE
            candidateRow.visibility = VISIBLE
        } else {
            candidateRow.visibility = GONE
            idleRow.visibility = VISIBLE
        }
    }

    fun showPanelTitle(title: String) {
        panelTitle = title
        titleTextView.text = title
        idleRow.visibility = GONE
        candidateRow.visibility = GONE
        titleRow.visibility = VISIBLE
    }

    fun clearPanelTitle(hasCandidates: Boolean) {
        panelTitle = null
        titleRow.visibility = GONE
        if (hasCandidates) {
            candidateRow.visibility = VISIBLE
            idleRow.visibility = GONE
        } else {
            candidateRow.visibility = GONE
            idleRow.visibility = VISIBLE
        }
    }
}
