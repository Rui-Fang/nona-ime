package online.rayf.nonaime.input.canvas

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.os.Build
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
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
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
        fun onUndoDeleteClick(deletedText: String) {}
        fun onInlineSuggestionsDismissed() {}
        fun onEmojiSearchResultClick(emoji: String) {}
        fun onEmojiSearchClose() {}
    }

    var listener: Listener? = null

    private var theme: Theme? = null
    private var openCcMode: OpenCcModeOption = OpenCcModeOption.Off
    private var isExpanded = false
    private var panelTitle: String? = null
    private var titleActionLabel: String? = null
    private var titleActionCallback: (() -> Unit)? = null
    private var inlineVoiceVisible = false
    private var glideDeletePreviewText: String? = null
    private var emojiSearchActive = false
    private var emojiSearchQuery = ""
    private var emojiSearchResults: List<String> = emptyList()
    private var inlineSuggestionViews: List<View> = emptyList()
    private var undoDeletedText: String? = null
    private var clipSuggestionRaw: String? = null
    private var clipSuggestionDisplay: String? = null
    private val clipDismissRunnable = Runnable {
        clipSuggestionRaw = null
        clipSuggestionDisplay = null
        listener?.onClipboardSuggestionDismissed()
        rebuildIdleButtons()
    }
    private val undoDismissRunnable = Runnable {
        undoDeletedText = null
        rebuildIdleButtons()
    }

    private val idleRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private val inlineRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(6), dp(3), dp(4), dp(3))
        visibility = GONE
    }

    private val inlineChipsContainer = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private val inlineScrollView = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        addView(inlineChipsContainer, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        setOnScrollChangeListener { _, _, _, _, _ -> updateInlineChipClipBounds() }
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateInlineChipClipBounds() }
    }

    private val inlineDismissBtn = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setImageResource(R.drawable.ic_baseline_close_24)
        setOnClickListener {
            InputFeedbacks.hapticFeedback(this)
            clearInlineSuggestions()
            listener?.onInlineSuggestionsDismissed()
        }
    }

    private val glideDeleteRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(10), dp(4), dp(10), dp(4))
        visibility = GONE
    }

    private val glideDeleteLabel = TextView(context).apply {
        textSize = 13f
        gravity = Gravity.CENTER_VERTICAL
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.START
        setPadding(dp(10), dp(4), dp(12), dp(4))
        compoundDrawablePadding = dp(6)
    }

    private val emojiSearchRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(4), dp(3), dp(4), dp(3))
        visibility = GONE
    }

    private val emojiSearchBackBtn = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setImageResource(R.drawable.ic_baseline_arrow_back_24)
        setOnClickListener {
            InputFeedbacks.hapticFeedback(this)
            listener?.onEmojiSearchClose()
        }
    }

    private val emojiSearchQueryChip = TextView(context).apply {
        textSize = 13f
        gravity = Gravity.CENTER_VERTICAL
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(dp(10), dp(4), dp(10), dp(4))
        compoundDrawablePadding = dp(5)
    }

    private val emojiSearchResultsRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private val emojiSearchScroll = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        addView(emojiSearchResultsRow, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
    }

    private val undoChip = TextView(context).apply {
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(10), dp(4), dp(12), dp(4))
        compoundDrawablePadding = dp(5)
        visibility = GONE
        setOnClickListener {
            val txt = undoDeletedText ?: return@setOnClickListener
            InputFeedbacks.hapticFeedback(this)
            clearUndoDeleteChip()
            listener?.onUndoDeleteClick(txt)
        }
    }

    private val titleActionPill = TextView(context).apply {
        textSize = 12.5f
        gravity = Gravity.CENTER_VERTICAL
        maxLines = 1
        setPadding(dp(10), dp(4), dp(12), dp(4))
        compoundDrawablePadding = dp(5)
        visibility = GONE
        setOnClickListener {
            InputFeedbacks.hapticFeedback(this)
            titleActionCallback?.invoke()
        }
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
            if (!inlineVoiceVisible && glideDeletePreviewText == null && !emojiSearchActive && panelTitle == null) {
                if (displayedCount == 0 && !isExpanded) {
                    updateRowVisibility(hasCandidates = false)
                } else {
                    expandButton.visibility = if (isExpanded || hasOverflow) VISIBLE else INVISIBLE
                    if (isExpanded) {
                        listener?.onCandidateLayoutChanged(candidateStrip.visibleFullyFitCount())
                    }
                }
            }
        }

        inlineRow.addView(inlineScrollView, LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        inlineRow.addView(inlineDismissBtn, LinearLayout.LayoutParams(dp(36), dp(36)))

        glideDeleteRow.addView(
            glideDeleteLabel,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(30))
        )

        emojiSearchRow.addView(emojiSearchBackBtn, LinearLayout.LayoutParams(dp(38), dp(36)))
        emojiSearchRow.addView(
            emojiSearchQueryChip,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(30)).apply {
                marginEnd = dp(6)
            }
        )
        emojiSearchRow.addView(emojiSearchScroll, LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))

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
        titleRow.addView(
            titleActionPill,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(30)).apply {
                marginEnd = dp(8)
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
        addView(inlineRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(candidateRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(titleRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(emojiSearchRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(glideDeleteRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(voiceRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    private fun updateRowVisibility(hasCandidates: Boolean = candidateStrip.displayedItemCount() > 0) {
        idleRow.visibility = GONE
        inlineRow.visibility = GONE
        candidateRow.visibility = GONE
        titleRow.visibility = GONE
        emojiSearchRow.visibility = GONE
        glideDeleteRow.visibility = GONE
        voiceRow.visibility = GONE

        when {
            inlineVoiceVisible -> voiceRow.visibility = VISIBLE
            glideDeletePreviewText != null -> glideDeleteRow.visibility = VISIBLE
            emojiSearchActive -> emojiSearchRow.visibility = VISIBLE
            panelTitle != null -> titleRow.visibility = VISIBLE
            hasCandidates || isExpanded -> candidateRow.visibility = VISIBLE
            inlineSuggestionViews.isNotEmpty() -> inlineRow.visibility = VISIBLE
            else -> idleRow.visibility = VISIBLE
        }
    }

    private fun roundedTouchBg(t: Theme): RippleDrawable {
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(8).toFloat()
            setColor(0xFFFFFFFF.toInt())
        }
        return RippleDrawable(ColorStateList.valueOf(t.keyPressHighlightColor), null, mask)
    }

    private fun tintedIcon(@DrawableRes resId: Int, color: Int, sizeDp: Int): Drawable? {
        val raw = ContextCompat.getDrawable(context, resId) ?: return null
        val wrapped = DrawableCompat.wrap(raw.mutate())
        DrawableCompat.setTint(wrapped, color)
        val px = dp(sizeDp)
        wrapped.setBounds(0, 0, px, px)
        return wrapped
    }

    private fun stadiumPillBg(fillColor: Int, strokeColor: Int = 0, radiusDp: Float = 16f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp)
            setColor(fillColor)
            if (strokeColor != 0) {
                setStroke(dp(1), strokeColor)
            }
        }

    private fun updateInlineChipClipBounds() {
        val visLeft = inlineScrollView.scrollX
        val visRight = visLeft + inlineScrollView.width
        if (visRight <= visLeft) return
        for (i in 0 until inlineChipsContainer.childCount) {
            val child = inlineChipsContainer.getChildAt(i)
            val cLeft = (visLeft - child.left).coerceAtLeast(0)
            val cRight = (visRight - child.left).coerceIn(cLeft, child.width)
            child.clipBounds = Rect(cLeft, 0, cRight, child.height)
        }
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

        val chipFill = if (t.clipboardEntryColor == t.barColor) t.altKeyBackgroundColor else t.clipboardEntryColor
        clipChip.setTextColor(t.keyTextColor)
        clipChip.background = stadiumPillBg(chipFill, strokeColor = t.dividerColor)
        clipChip.setCompoundDrawablesRelative(tintedIcon(R.drawable.ic_clipboard, t.altKeyTextColor, 15), null, null, null)
        clipChip.compoundDrawablePadding = dp(6)

        val undoFill = ((if (t.isDark) 0x2E else 0x1E) shl 24) or (t.accentKeyBackgroundColor and 0x00FFFFFF)
        val undoStroke = (0x44 shl 24) or (t.accentKeyBackgroundColor and 0x00FFFFFF)
        undoChip.setTextColor(t.accentKeyBackgroundColor)
        undoChip.background = stadiumPillBg(undoFill, strokeColor = undoStroke)
        undoChip.setCompoundDrawablesRelative(tintedIcon(R.drawable.ic_baseline_undo_24, t.accentKeyBackgroundColor, 16), null, null, null)

        titleActionPill.setTextColor(t.altKeyTextColor)
        titleActionPill.background = stadiumPillBg(chipFill, strokeColor = t.dividerColor)
        titleActionPill.setCompoundDrawablesRelative(tintedIcon(R.drawable.ic_baseline_search_24, t.altKeyTextColor, 15), null, null, null)

        inlineDismissBtn.setColorFilter(t.altKeyTextColor)
        inlineDismissBtn.background = roundedTouchBg(t)
        applyGlideDeleteStyle(glideDeletePreviewText)
        emojiSearchBackBtn.setColorFilter(t.altKeyTextColor)
        emojiSearchBackBtn.background = roundedTouchBg(t)
        emojiSearchQueryChip.setTextColor(t.keyTextColor)
        emojiSearchQueryChip.background = stadiumPillBg(chipFill, strokeColor = t.dividerColor)
        emojiSearchQueryChip.setCompoundDrawablesRelative(tintedIcon(R.drawable.ic_baseline_search_24, t.altKeyTextColor, 15), null, null, null)
        applyVoiceRowTheme(t, inCancelZone = false)
        rebuildEmojiSearchResults()
        rebuildIdleButtons()
    }

    private fun applyGlideDeleteStyle(previewText: String?) {
        val t = theme ?: return
        if (!previewText.isNullOrEmpty()) {
            val dangerRed = 0xFFD93025.toInt()
            glideDeleteLabel.setTextColor(dangerRed)
            glideDeleteLabel.background = stadiumPillBg(
                fillColor = (0x1C shl 24) or (dangerRed and 0x00FFFFFF),
                strokeColor = (0x38 shl 24) or (dangerRed and 0x00FFFFFF)
            )
            glideDeleteLabel.setCompoundDrawablesRelative(
                tintedIcon(R.drawable.ic_baseline_backspace_24, dangerRed, 15),
                null,
                null,
                null
            )
        } else {
            glideDeleteLabel.setTextColor(t.altKeyTextColor)
            glideDeleteLabel.background = null
            glideDeleteLabel.setCompoundDrawablesRelative(
                tintedIcon(R.drawable.ic_baseline_backspace_24, t.altKeyTextColor, 15),
                null,
                null,
                null
            )
        }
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
        updateRowVisibility()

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
        updateRowVisibility(hasCandidates = hasCandidates)
    }

    fun showInlineSuggestions(views: List<View>) {
        inlineChipsContainer.removeAllViews()
        inlineSuggestionViews = views
        for (v in views) {
            (v.parent as? android.view.ViewGroup)?.removeView(v)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                (v as? android.widget.inline.InlineContentView)?.setZOrderedOnTop(false)
            }
            inlineChipsContainer.addView(
                v,
                LinearLayout.LayoutParams(
                    LayoutParams.WRAP_CONTENT,
                    dp(36)
                ).apply {
                    marginEnd = dp(4)
                }
            )
        }
        updateRowVisibility()
        inlineScrollView.post { updateInlineChipClipBounds() }
    }

    fun clearInlineSuggestions() {
        if (inlineSuggestionViews.isEmpty() && inlineChipsContainer.childCount == 0) return
        inlineChipsContainer.removeAllViews()
        inlineSuggestionViews = emptyList()
        updateRowVisibility()
    }

    fun showGlideDeletePreview(previewText: String?) {
        glideDeletePreviewText = previewText
        if (previewText != null) {
            glideDeleteLabel.text = if (previewText.isEmpty()) {
                "向左滑动选择要删除的文字"
            } else {
                val snippet = previewText.replace('\n', ' ').let {
                    if (it.length > 22) "…" + it.takeLast(22) else it
                }
                "松手删除：「$snippet」"
            }
            applyGlideDeleteStyle(previewText)
        }
        updateRowVisibility()
    }

    fun clearGlideDeletePreview() {
        if (glideDeletePreviewText == null) return
        glideDeletePreviewText = null
        updateRowVisibility()
    }

    fun showUndoDeleteChip(deletedText: String, timeoutMs: Long = 8000L) {
        if (deletedText.isEmpty()) return
        removeCallbacks(undoDismissRunnable)
        undoDeletedText = deletedText
        if (timeoutMs > 0L) {
            postDelayed(undoDismissRunnable, timeoutMs)
        }
        rebuildIdleButtons()
        updateRowVisibility()
    }

    fun clearUndoDeleteChip() {
        removeCallbacks(undoDismissRunnable)
        val had = undoDeletedText != null || undoChip.parent != null
        undoDeletedText = null
        undoChip.visibility = GONE
        if (had) {
            rebuildIdleButtons()
        }
    }

    fun showEmojiSearch(queryText: String, matchedEmojis: List<String>) {
        emojiSearchActive = true
        emojiSearchQuery = queryText
        emojiSearchResults = matchedEmojis
        emojiSearchQueryChip.text = if (queryText.isEmpty()) "搜索表情" else queryText
        rebuildEmojiSearchResults()
        updateRowVisibility()
    }

    fun hideEmojiSearch(hasCandidates: Boolean = candidateStrip.displayedItemCount() > 0) {
        if (!emojiSearchActive) return
        emojiSearchActive = false
        emojiSearchQuery = ""
        emojiSearchResults = emptyList()
        emojiSearchResultsRow.removeAllViews()
        updateRowVisibility(hasCandidates = hasCandidates)
    }

    private fun rebuildEmojiSearchResults() {
        emojiSearchResultsRow.removeAllViews()
        val t = theme ?: return
        if (!emojiSearchActive) return
        if (emojiSearchResults.isEmpty()) {
            val hint = TextView(context).apply {
                text = if (emojiSearchQuery.isEmpty()) "键入中文/拼音/英文" else "未找到匹配表情"
                textSize = 12.5f
                setTextColor(t.altKeyTextColor)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), 0, dp(6), 0)
            }
            emojiSearchResultsRow.addView(hint, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
            return
        }
        for (em in emojiSearchResults) {
            val btn = TextView(context).apply {
                text = em
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                gravity = Gravity.CENTER
                includeFontPadding = false
                setPadding(dp(8), 0, dp(8), 0)
                background = roundedTouchBg(t)
                setOnClickListener {
                    InputFeedbacks.hapticFeedback(this)
                    listener?.onEmojiSearchResultClick(em)
                }
            }
            emojiSearchResultsRow.addView(btn, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(36)))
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

        if (!undoDeletedText.isNullOrEmpty()) {
            val preview = undoDeletedText!!.replace('\n', ' ').let {
                if (it.length > 14) "…" + it.takeLast(14) else it
            }
            undoChip.text = "撤销「$preview」"
            undoChip.visibility = VISIBLE
            (undoChip.parent as? android.view.ViewGroup)?.removeView(undoChip)
            val holder = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    undoChip,
                    LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(32))
                )
            }
            idleRow.addView(
                holder,
                LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply {
                    marginStart = dp(8)
                    marginEnd = dp(4)
                }
            )
            val dismissBtn = makeIconButton(R.drawable.ic_baseline_close_24, t) {
                clearUndoDeleteChip()
            }
            idleRow.addView(dismissBtn, LinearLayout.LayoutParams(dp(38), dp(36)))
            val more = makeIconButton(R.drawable.ic_baseline_more_horiz_24, t) {
                listener?.onToolbarItemClick(ToolbarItem.BuiltinItem(ToolbarItem.Builtin.StatusArea))
            }
            idleRow.addView(more, LinearLayout.LayoutParams(dp(42), dp(36)))
            return
        }

        if (!clipSuggestionRaw.isNullOrEmpty()) {
            clipChip.text = clipSuggestionDisplay ?: clipSuggestionRaw
            clipChip.visibility = VISIBLE
            (clipChip.parent as? android.view.ViewGroup)?.removeView(clipChip)
            val holder = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    clipChip,
                    LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(32))
                )
            }
            idleRow.addView(
                holder,
                LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply {
                    marginStart = dp(8)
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
                        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f)
                        typeface = Typeface.DEFAULT_BOLD
                        includeFontPadding = false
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
            setPadding(0, dp(6), 0, dp(6))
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
        removeCallbacks(undoDismissRunnable)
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

    fun showCandidates(
        candidates: List<EngineCandidate>,
        expanded: Boolean,
        rawQuery: String = "",
        isComposing: Boolean = false,
        highlightFirst: Boolean = isComposing
    ) {
        isExpanded = expanded
        panelTitle = null
        titleActionLabel = null
        titleActionCallback = null
        titleActionPill.visibility = GONE
        if (candidates.isNotEmpty()) {
            candidateStrip.updateCandidates(
                candidates,
                rawQuery = rawQuery,
                isComposing = isComposing,
                highlightFirst = highlightFirst
            )
            val displayed = candidateStrip.displayedItemCount()
            if (displayed == 0 && !expanded) {
                updateRowVisibility(hasCandidates = false)
                return
            }
            expandButton.setImageResource(
                if (expanded) R.drawable.ic_baseline_expand_less_24
                else R.drawable.ic_baseline_expand_more_24
            )
            expandButton.visibility = if (expanded || candidateStrip.hasOverflow()) VISIBLE else INVISIBLE
            updateRowVisibility(hasCandidates = true)
        } else {
            candidateStrip.updateCandidates(emptyList())
            updateRowVisibility(hasCandidates = false)
        }
    }

    fun showPanelTitle(
        title: String,
        actionLabel: String? = null,
        onAction: (() -> Unit)? = null
    ) {
        panelTitle = title
        titleTextView.text = title
        titleActionLabel = actionLabel
        titleActionCallback = onAction
        if (!actionLabel.isNullOrEmpty() && onAction != null) {
            titleActionPill.text = actionLabel
            titleActionPill.visibility = VISIBLE
        } else {
            titleActionPill.visibility = GONE
        }
        updateRowVisibility()
    }

    fun clearPanelTitle(hasCandidates: Boolean) {
        panelTitle = null
        titleActionLabel = null
        titleActionCallback = null
        titleActionPill.visibility = GONE
        updateRowVisibility(hasCandidates = hasCandidates)
    }
}
