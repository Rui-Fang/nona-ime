package online.rayf.nonaime.input.canvas

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import online.rayf.nonaime.R
import online.rayf.nonaime.data.InputFeedbacks
import online.rayf.nonaime.data.prefs.NonaPrefs
import online.rayf.nonaime.data.theme.Theme
import online.rayf.nonaime.engine.EngineCandidate
import online.rayf.nonaime.engine.OpenCcModeOption
import online.rayf.nonaime.input.bar.ToolbarItem
import online.rayf.nonaime.input.voice.VoiceWaveformView
import online.rayf.nonaime.utils.dp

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
        fun onClipboardSuggestionDismissed() {}
        fun onToggleExpandCandidates()
        fun onSwipeDownHideKeyboard() {}
        fun onBackToKeyboard()
        fun onCandidateClick(engineIndex: Int, candidate: EngineCandidate)
        fun onCandidateLongPress(engineIndex: Int, candidate: EngineCandidate)
        fun onCandidateLayoutChanged(visibleFitCount: Int) {}
        fun onVoiceCancelClick() {}
        fun onVoiceDoneClick() {}
        fun onVoiceFallbackSystemClick() {}
        fun onVoiceOpenSettingsClick() {}
    }

    var listener: Listener? = null

    private var theme: Theme? = null
    private var openCcMode: OpenCcModeOption = OpenCcModeOption.Off
    private var isExpanded = false
    private var panelTitle: String? = null
    private var inlineVoiceVisible = false
    private var clipSuggestionRaw: String? = null
    private var clipSuggestionDisplay: String? = null
    private val clipDismissRunnable = Runnable {
        clipSuggestionRaw = null
        clipSuggestionDisplay = null
        listener?.onClipboardSuggestionDismissed()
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

    private val voiceRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(10), dp(4), dp(8), dp(4))
        visibility = GONE
    }

    val voiceWaveform = VoiceWaveformView(context, barCount = 5, barWidthDp = 3f, barGapDp = 3f)

    private val voiceStatusText = TextView(context).apply {
        textSize = 13.5f
        gravity = Gravity.CENTER_VERTICAL
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val voiceHoldHintText = TextView(context).apply {
        text = "上滑取消"
        textSize = 12f
        gravity = Gravity.CENTER
        setPadding(dp(8), dp(4), dp(8), dp(4))
        visibility = GONE
    }

    private val voiceCancelBtn = TextView(context).apply {
        text = "取消"
        textSize = 13f
        gravity = Gravity.CENTER
        setPadding(dp(10), dp(5), dp(10), dp(5))
        setOnClickListener {
            InputFeedbacks.hapticFeedback(this)
            listener?.onVoiceCancelClick()
        }
    }

    private val voiceDoneBtn = TextView(context).apply {
        text = "完成"
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(5), dp(12), dp(5))
        setOnClickListener {
            InputFeedbacks.hapticFeedback(this)
            listener?.onVoiceDoneClick()
        }
    }

    private val voiceSettingsBtn = TextView(context).apply {
        text = "配置模型"
        textSize = 12.5f
        gravity = Gravity.CENTER
        setPadding(dp(10), dp(5), dp(10), dp(5))
        visibility = GONE
        setOnClickListener {
            InputFeedbacks.hapticFeedback(this)
            listener?.onVoiceOpenSettingsClick()
        }
    }

    private val voiceSystemBtn = TextView(context).apply {
        text = "系统语音"
        textSize = 12.5f
        gravity = Gravity.CENTER
        setPadding(dp(10), dp(5), dp(10), dp(5))
        visibility = GONE
        setOnClickListener {
            InputFeedbacks.hapticFeedback(this)
            listener?.onVoiceFallbackSystemClick()
        }
    }

    val candidateStrip = CandidateStripView(context)

    private var expandDownY = 0f
    private var expandSwipedDown = false

    @SuppressLint("ClickableViewAccessibility")
    private val expandButton = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setImageResource(R.drawable.ic_baseline_expand_more_24)
        setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    expandDownY = ev.y
                    expandSwipedDown = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!expandSwipedDown && ev.y - expandDownY > dp(24)) {
                        expandSwipedDown = true
                        InputFeedbacks.hapticFeedback(v)
                        listener?.onSwipeDownHideKeyboard()
                        return@setOnTouchListener true
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (expandSwipedDown) {
                        expandSwipedDown = false
                        return@setOnTouchListener true
                    }
                }
            }
            false
        }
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
            clearClipboardSuggestion()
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

        candidateStrip.onOverflowChanged = { hasOverflow, displayedCount ->
            if (!inlineVoiceVisible && panelTitle == null) {
                if (displayedCount == 0 && !isExpanded) {
                    candidateRow.visibility = GONE
                    idleRow.visibility = VISIBLE
                } else {
                    expandButton.visibility = if (isExpanded || hasOverflow) VISIBLE else INVISIBLE
                    if (isExpanded) {
                        listener?.onCandidateLayoutChanged(candidateStrip.visibleFullyFitCount())
                    }
                }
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

        voiceRow.addView(voiceWaveform, LinearLayout.LayoutParams(dp(34), dp(24)).apply {
            marginEnd = dp(8)
        })
        voiceRow.addView(voiceStatusText, LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        voiceRow.addView(voiceHoldHintText, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        voiceRow.addView(voiceSettingsBtn, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(30)).apply {
            marginEnd = dp(6)
        })
        voiceRow.addView(voiceSystemBtn, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(30)).apply {
            marginEnd = dp(6)
        })
        voiceRow.addView(voiceCancelBtn, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(30)).apply {
            marginEnd = dp(6)
        })
        voiceRow.addView(voiceDoneBtn, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(30)))

        addView(idleRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(candidateRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(titleRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(voiceRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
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
        if (t is Theme.Custom) {
            background = null
        } else {
            setBackgroundColor(t.barColor)
        }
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
        applyVoiceRowTheme(t, inCancelZone = false)
        rebuildIdleButtons()
    }

    private fun pillBg(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(8).toFloat()
        setColor(color)
    }

    private fun applyVoiceRowTheme(t: Theme, inCancelZone: Boolean) {
        val cancelRed = 0xFFD93025.toInt()
        if (inCancelZone) {
            voiceRow.setBackgroundColor((0x24 shl 24) or (cancelRed and 0x00FFFFFF))
            voiceWaveform.setBarColor(cancelRed)
            voiceStatusText.setTextColor(cancelRed)
            voiceHoldHintText.setTextColor(0xFFFFFFFF.toInt())
            voiceHoldHintText.background = pillBg(cancelRed)
        } else {
            voiceRow.setBackgroundColor(t.barColor)
            voiceWaveform.setBarColor(t.accentKeyBackgroundColor)
            voiceStatusText.setTextColor(t.keyTextColor)
            voiceHoldHintText.setTextColor(t.altKeyTextColor)
            voiceHoldHintText.background = pillBg(t.altKeyBackgroundColor)
        }
        voiceCancelBtn.setTextColor(t.keyTextColor)
        voiceCancelBtn.background = pillBg(t.altKeyBackgroundColor)
        voiceDoneBtn.setTextColor(t.accentKeyTextColor)
        voiceDoneBtn.background = pillBg(t.accentKeyBackgroundColor)
        voiceSettingsBtn.setTextColor(t.accentKeyTextColor)
        voiceSettingsBtn.background = pillBg(t.accentKeyBackgroundColor)
        voiceSystemBtn.setTextColor(t.keyTextColor)
        voiceSystemBtn.background = pillBg(t.altKeyBackgroundColor)
    }

    fun showInlineVoice(
        status: String,
        holding: Boolean,
        inCancelZone: Boolean = false,
        refining: Boolean = false,
        missingModel: Boolean = false
    ) {
        inlineVoiceVisible = true
        idleRow.visibility = GONE
        candidateRow.visibility = GONE
        titleRow.visibility = GONE
        voiceRow.visibility = VISIBLE

        theme?.let { applyVoiceRowTheme(it, inCancelZone) }
        voiceStatusText.text = status
        voiceWaveform.visibility = if (missingModel) GONE else VISIBLE

        if (missingModel) {
            voiceHoldHintText.visibility = GONE
            voiceDoneBtn.visibility = GONE
            voiceSettingsBtn.visibility = VISIBLE
            voiceSystemBtn.visibility = VISIBLE
            voiceCancelBtn.visibility = VISIBLE
            voiceCancelBtn.isEnabled = true
        } else if (refining) {
            voiceHoldHintText.visibility = GONE
            voiceSettingsBtn.visibility = GONE
            voiceSystemBtn.visibility = GONE
            voiceCancelBtn.visibility = GONE
            voiceDoneBtn.visibility = GONE
        } else if (holding) {
            voiceHoldHintText.text = if (inCancelZone) "松开取消" else "上滑取消"
            voiceHoldHintText.visibility = VISIBLE
            voiceSettingsBtn.visibility = GONE
            voiceSystemBtn.visibility = GONE
            voiceCancelBtn.visibility = GONE
            voiceDoneBtn.visibility = GONE
        } else {
            voiceHoldHintText.visibility = GONE
            voiceSettingsBtn.visibility = GONE
            voiceSystemBtn.visibility = GONE
            voiceCancelBtn.visibility = VISIBLE
            voiceDoneBtn.visibility = VISIBLE
            voiceCancelBtn.isEnabled = true
            voiceDoneBtn.isEnabled = true
        }
    }

    fun hideInlineVoice(hasCandidates: Boolean) {
        inlineVoiceVisible = false
        voiceWaveform.setAnimating(false)
        voiceRow.visibility = GONE
        if (panelTitle != null) {
            titleRow.visibility = VISIBLE
        } else if (hasCandidates) {
            candidateRow.visibility = VISIBLE
            idleRow.visibility = GONE
        } else {
            candidateRow.visibility = GONE
            idleRow.visibility = VISIBLE
        }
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
        val items = NonaPrefs.getInstance().keyboard.toolbarItems.getValue()
            .filter { item ->
                item !is ToolbarItem.PinnedAction ||
                    item.actionName == ToolbarItem.ACTION_CHTTRANS ||
                    item.actionName == ToolbarItem.ACTION_PINYIN_PREDICTION
            }

        if (!clipSuggestionRaw.isNullOrEmpty()) {
            val icon = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setImageResource(R.drawable.ic_clipboard)
                setColorFilter(t.altKeyTextColor)
            }
            idleRow.addView(icon, LinearLayout.LayoutParams(dp(28), dp(28)).apply {
                marginStart = dp(8)
            })
            clipChip.text = clipSuggestionDisplay ?: clipSuggestionRaw
            clipChip.visibility = VISIBLE
            (clipChip.parent as? android.view.ViewGroup)?.removeView(clipChip)
            idleRow.addView(
                clipChip,
                LinearLayout.LayoutParams(0, dp(32), 1f).apply {
                    marginStart = dp(4)
                    marginEnd = dp(4)
                }
            )
            val dismissBtn = makeIconButton(R.drawable.ic_baseline_close_24, t) {
                clearClipboardSuggestion()
                listener?.onClipboardSuggestionDismissed()
            }
            idleRow.addView(dismissBtn, LinearLayout.LayoutParams(dp(38), dp(36)))
            val more = makeIconButton(R.drawable.ic_baseline_more_horiz_24, t) {
                listener?.onToolbarItemClick(ToolbarItem.BuiltinItem(ToolbarItem.Builtin.StatusArea))
            }
            idleRow.addView(more, LinearLayout.LayoutParams(dp(42), dp(36)))
            return
        }

        if (items.isEmpty()) return

        val needsScroll = items.size > 7
        val targetRow = if (needsScroll) {
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
        } else {
            idleRow
        }

        for (item in items) {
            val view: View = when (item) {
                is ToolbarItem.PinnedAction -> {
                    val label = when (item.actionName) {
                        ToolbarItem.ACTION_CHTTRANS -> if (openCcMode.isTraditional) "繁" else "简"
                        ToolbarItem.ACTION_PINYIN_PREDICTION -> "联"
                        else -> continue
                    }
                    val active = when (item.actionName) {
                        ToolbarItem.ACTION_CHTTRANS -> openCcMode.isTraditional
                        ToolbarItem.ACTION_PINYIN_PREDICTION ->
                            NonaPrefs.getInstance().engine.enablePrediction.getValue()
                        else -> false
                    }
                    TextView(context).apply {
                        text = label
                        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17f)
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
            val lp = if (needsScroll) {
                LinearLayout.LayoutParams(dp(46), dp(36)).apply {
                    marginStart = dp(2)
                    marginEnd = dp(2)
                }
            } else {
                LinearLayout.LayoutParams(0, dp(36), 1f).apply {
                    marginStart = dp(2)
                    marginEnd = dp(2)
                }
            }
            targetRow.addView(view, lp)
        }
        if (needsScroll) {
            val hsv = HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                addView(targetRow, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
            }
            idleRow.addView(hsv, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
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

    override fun onDetachedFromWindow() {
        removeCallbacks(clipDismissRunnable)
        super.onDetachedFromWindow()
    }

    fun clearClipboardSuggestion() {
        removeCallbacks(clipDismissRunnable)
        val hadSuggestion = clipSuggestionRaw != null || clipSuggestionDisplay != null || clipChip.parent != null
        clipSuggestionRaw = null
        clipSuggestionDisplay = null
        clipChip.visibility = GONE
        if (hadSuggestion) {
            rebuildIdleButtons()
        }
    }

    fun showCandidates(candidates: List<EngineCandidate>, expanded: Boolean) {
        isExpanded = expanded
        panelTitle = null
        if (inlineVoiceVisible) return
        titleRow.visibility = GONE
        if (candidates.isNotEmpty()) {
            candidateStrip.updateCandidates(candidates)
            val displayed = candidateStrip.displayedItemCount()
            if (displayed == 0 && !expanded) {
                candidateRow.visibility = GONE
                idleRow.visibility = VISIBLE
                return
            }
            expandButton.setImageResource(
                if (expanded) R.drawable.ic_baseline_expand_less_24
                else R.drawable.ic_baseline_expand_more_24
            )
            expandButton.visibility = if (expanded || candidateStrip.hasOverflow()) VISIBLE else INVISIBLE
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
        if (inlineVoiceVisible) return
        idleRow.visibility = GONE
        candidateRow.visibility = GONE
        titleRow.visibility = VISIBLE
    }

    fun clearPanelTitle(hasCandidates: Boolean) {
        panelTitle = null
        titleRow.visibility = GONE
        if (inlineVoiceVisible) return
        if (hasCandidates) {
            candidateRow.visibility = VISIBLE
            idleRow.visibility = GONE
        } else {
            candidateRow.visibility = GONE
            idleRow.visibility = VISIBLE
        }
    }
}
