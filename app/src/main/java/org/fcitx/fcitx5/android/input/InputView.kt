package org.fcitx.fcitx5.android.input

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.InputFeedbacks
import org.fcitx.fcitx5.android.data.clipboard.ClipboardManager
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.FontManager
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.data.theme.ThemePrefs
import org.fcitx.fcitx5.android.engine.EngineCandidate
import org.fcitx.fcitx5.android.engine.EngineSnapshot
import org.fcitx.fcitx5.android.engine.NonaEngineManager
import org.fcitx.fcitx5.android.engine.NonaInputMode
import org.fcitx.fcitx5.android.engine.ShuangpinSchemeOption
import org.fcitx.fcitx5.android.engine.T9SyllableOption
import org.fcitx.fcitx5.android.input.bar.ToolbarItem
import org.fcitx.fcitx5.android.input.canvas.ClipboardPanelView
import org.fcitx.fcitx5.android.input.canvas.ExpandedCandidatePanelView
import org.fcitx.fcitx5.android.input.canvas.InputTopBarView
import org.fcitx.fcitx5.android.input.canvas.KeyboardCanvasView
import org.fcitx.fcitx5.android.input.canvas.PreeditBarView
import org.fcitx.fcitx5.android.input.canvas.QuickSettingsPanelView
import org.fcitx.fcitx5.android.input.canvas.SymbolPickerPanelView
import org.fcitx.fcitx5.android.input.canvas.TextEditingPanelView
import org.fcitx.fcitx5.android.input.keyboard.ChineseLayoutMode
import org.fcitx.fcitx5.android.input.keyboard.PairedSymbols
import org.fcitx.fcitx5.android.input.keyboard.SpaceLongPressBehavior
import org.fcitx.fcitx5.android.input.keyboard.T9LongPressComposingBehavior
import org.fcitx.fcitx5.android.input.voice.LocalVoiceEngine
import org.fcitx.fcitx5.android.input.voice.VoiceEngineStage
import org.fcitx.fcitx5.android.input.voice.VoiceInputEngine
import org.fcitx.fcitx5.android.input.voice.VoicePermissionActivity
import org.fcitx.fcitx5.android.ui.main.MainActivity
import org.fcitx.fcitx5.android.utils.DeviceUtil
import org.fcitx.fcitx5.android.utils.InputMethodUtil
import org.fcitx.fcitx5.android.utils.navbarFrameHeight
import splitties.dimensions.dp
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max

/**
 * Root IME View with explicit typed wiring (zero DI framework) and minimal view count (<= 14 in typing mode).
 */
class InputView(
    context: Context,
    private val service: FcitxInputMethodService,
    private val scope: CoroutineScope
) : LinearLayout(context) {

    enum class ActivePanel {
        KEYBOARD,
        EXPANDED_CANDIDATES,
        QUICK_SETTINGS,
        CLIPBOARD,
        SYMBOLS,
        TEXT_EDIT,
        VOICE
    }

    private var theme: Theme = ThemeManager.activeTheme
    private var activePanel: ActivePanel = ActivePanel.KEYBOARD
    private var lastNonNumberLayout: KeyboardCanvasView.LayoutKind = KeyboardCanvasView.LayoutKind.T9_ZH
    private var lastChineseLayout: KeyboardCanvasView.LayoutKind = KeyboardCanvasView.LayoutKind.T9_ZH
    private var lastSnapshot: EngineSnapshot = EngineSnapshot.EMPTY
    private var sensitiveField: Boolean = false
    private var passwordField: Boolean = false
    private var lastShiftTapTimeMs: Long = 0L

    // Inline Gboard-style voice dictation state (keyboard stays visible; live text streams via setComposingText)
    private var activeTouchPointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var lastTouchY: Float = 0f
    private var isPointerDown: Boolean = false
    private var voiceActive: Boolean = false
    private var voiceSessionId: Long = -1L
    private var voiceHoldActive: Boolean = false
    private var voiceHoldPointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var voiceHoldStartY: Float = 0f
    private var voiceHoldStartTimeMs: Long = 0L
    private var voiceInCancelZone: Boolean = false
    private var voiceHasSpeech: Boolean = false
    private var voiceComposingWritten: Boolean = false
    private var voicePendingFinishAfterLoad: Boolean = false
    private var voiceFinishing: Boolean = false
    private var voiceCurrentStage: VoiceEngineStage = VoiceEngineStage.Idle
    private var voiceListenStartMs: Long = 0L
    private var voiceLoadJob: Job? = null
    private var voiceTimerJob: Job? = null

    val preeditBar = PreeditBarView(context).apply { visibility = INVISIBLE }
    private val keyboardFrame = FrameLayout(context).apply {
        clipChildren = false
        clipToPadding = false
    }
    private val customBgImageView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        visibility = GONE
    }
    private val keyboardContainer = LinearLayout(context).apply {
        orientation = VERTICAL
        clipChildren = false
        clipToPadding = false
    }
    val topBar = InputTopBarView(context)
    private val bodySlot = FrameLayout(context).apply {
        clipChildren = false
        clipToPadding = false
    }
    val keyboardView = KeyboardCanvasView(context)
    private val keyboardLocScratch = IntArray(2)

    // Lazy sub-panels (inflated only when opened)
    private var expandedPanel: ExpandedCandidatePanelView? = null
    private var quickSettingsPanel: QuickSettingsPanelView? = null
    private var clipboardPanel: ClipboardPanelView? = null
    private var symbolPanel: SymbolPickerPanelView? = null
    private var textEditPanel: TextEditingPanelView? = null

    private var systemNavBarBottomPx: Int = 0
    private var systemNavLeftPx: Int = 0
    private var systemNavRightPx: Int = 0

    init {
        orientation = VERTICAL
        clipChildren = false
        clipToPadding = false
        // Keep outer InputView background transparent so the area to the right of preeditBar shows the host app (v0.1 style)
        background = null
        addView(preeditBar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        keyboardContainer.addView(topBar, LayoutParams(LayoutParams.MATCH_PARENT, computeTopBarHeightPx()))
        keyboardContainer.addView(bodySlot, LayoutParams(LayoutParams.MATCH_PARENT, computeKeyboardHeightPx()))
        keyboardFrame.addView(
            customBgImageView,
            FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
        keyboardFrame.addView(
            keyboardContainer,
            FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        )
        addView(keyboardFrame, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        bodySlot.addView(keyboardView, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            applyWindowInsets(insets)
            insets
        }

        wireCallbacks()
        applyTheme(ThemeManager.activeTheme)
        syncLayoutFromPrefs()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // Mandatory on Android 15 (SDK 35+) / OriginOS edge-to-edge IME windows so inset callback actually fires.
        ViewCompat.requestApplyInsets(this)
        ViewCompat.getRootWindowInsets(this)?.let { applyWindowInsets(it) }
    }

    private fun applyWindowInsets(insets: WindowInsetsCompat) {
        val ignore = AppPrefs.getInstance().advanced.ignoreSystemWindowInsets.getValue()
        val navBottom: Int
        val sideLeft: Int
        val sideRight: Int
        if (ignore) {
            navBottom = 0
            sideLeft = 0
            sideRight = 0
        } else {
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            val mand = insets.getInsets(WindowInsetsCompat.Type.mandatorySystemGestures())
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val cut = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val needsBottomInset = Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM ||
                ThemeManager.prefs.navbarBackground.getValue() == ThemePrefs.NavbarBackground.Full
            val rawBottom = if (needsBottomInset) maxOf(nav.bottom, mand.bottom) else 0
            navBottom = if (rawBottom > 0) {
                rawBottom
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM && !DeviceUtil.isSamsungOneUI) {
                // OriginOS / Android 15 edge-to-edge fallback when fitSides omits BOTTOM
                context.navbarFrameHeight()
            } else {
                0
            }
            sideLeft = maxOf(sys.left, cut.left)
            sideRight = maxOf(sys.right, cut.right)
        }
        if (navBottom != systemNavBarBottomPx || sideLeft != systemNavLeftPx || sideRight != systemNavRightPx) {
            systemNavBarBottomPx = navBottom
            systemNavLeftPx = sideLeft
            systemNavRightPx = sideRight
            updateKeyboardPaddingAndHeight()
        }
    }

    fun keyboardTopInWindow(): Int {
        keyboardFrame.getLocationInWindow(keyboardLocScratch)
        return keyboardLocScratch[1]
    }

    private fun computeTopBarHeightPx(): Int {
        val fontSp = AppPrefs.getInstance().keyboard.candidateFontSize.getValue().toFloat()
        val fontPx = fontSp * resources.displayMetrics.scaledDensity
        return max(dp(44), ceil(fontPx + dp(22)).toInt())
    }

    private fun computeKeyboardHeightPx(): Int {
        val dm = resources.displayMetrics
        val isLandscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val pct = if (isLandscape) {
            AppPrefs.getInstance().keyboard.keyboardHeightPercentLandscape.getValue()
        } else {
            AppPrefs.getInstance().keyboard.keyboardHeightPercent.getValue()
        }.coerceIn(15, 75)
        return (dm.heightPixels * pct / 100f).toInt().coerceAtLeast(dp(180))
    }

    private fun resolveTypeface(): Typeface? = runCatching {
        FontManager.getCustomTypeface()
    }.getOrNull()

    fun applyTheme(t: Theme) {
        theme = t
        val tf = resolveTypeface()
        val keyBorder = ThemeManager.prefs.keyBorder.getValue()
        // Outer InputView stays transparent so preeditBar floats cleanly over the host app (v0.1 style).
        // Custom image themes render via CENTER_CROP ImageView (matching KeyboardPreviewUi 1:1).
        background = null
        if (t is Theme.Custom) {
            keyboardFrame.setBackgroundColor(t.backgroundColor)
            keyboardContainer.background = null
            val d = t.backgroundDrawable(keyBorder)
            customBgImageView.setImageDrawable(d)
            customBgImageView.visibility = VISIBLE
        } else {
            customBgImageView.setImageDrawable(null)
            customBgImageView.visibility = GONE
            keyboardFrame.background = t.backgroundDrawable(keyBorder)
            keyboardContainer.background = null
        }
        preeditBar.applyTheme(t, tf)
        topBar.applyTheme(t, tf)
        topBar.updateOpenCcMode(AppPrefs.getInstance().engine.resolveOpenCcMode())
        keyboardView.applyTheme(t, tf)
        expandedPanel?.applyTheme(t, tf)
        quickSettingsPanel?.applyThemeAndRefresh(t)
        clipboardPanel?.applyTheme(t)
        symbolPanel?.applyTheme(t)
        textEditPanel?.applyTheme(t)
        updateKeyboardPaddingAndHeight()
    }

    fun updateKeyboardPaddingAndHeight() {
        val isLandscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val kb = AppPrefs.getInstance().keyboard
        val sideDp = if (isLandscape) kb.keyboardSidePaddingLandscape.getValue() else kb.keyboardSidePadding.getValue()
        val bottomDp = if (isLandscape) kb.keyboardBottomPaddingLandscape.getValue() else kb.keyboardBottomPadding.getValue()
        val leftPad = dp(sideDp) + systemNavLeftPx
        val rightPad = dp(sideDp) + systemNavRightPx
        preeditBar.setPadding(leftPad, 0, rightPad, 0)
        keyboardContainer.setPadding(
            leftPad,
            0,
            rightPad,
            dp(bottomDp) + systemNavBarBottomPx
        )
        val topBarH = computeTopBarHeightPx()
        val topLp = topBar.layoutParams as LayoutParams
        if (topLp.height != topBarH) {
            topLp.height = topBarH
            topBar.layoutParams = topLp
        }
        val targetH = computeKeyboardHeightPx()
        val lp = bodySlot.layoutParams as LayoutParams
        if (lp.height != targetH) {
            lp.height = targetH
            bodySlot.layoutParams = lp
        }
        requestLayout()
    }

    fun syncLayoutFromPrefs() {
        val prefs = AppPrefs.getInstance()
        val zhMode = prefs.keyboard.chineseLayoutMode.getValue()
        lastChineseLayout = when (zhMode) {
            ChineseLayoutMode.T9 -> KeyboardCanvasView.LayoutKind.T9_ZH
            ChineseLayoutMode.Qwerty -> KeyboardCanvasView.LayoutKind.QWERTY_ZH
            ChineseLayoutMode.Shuangpin -> KeyboardCanvasView.LayoutKind.SHUANGPIN_ZH
        }
        val spScheme = prefs.engine.shuangpinScheme.getValue()
        val needsSemicolon = spScheme == ShuangpinSchemeOption.Microsoft ||
            spScheme == ShuangpinSchemeOption.Sogou ||
            spScheme == ShuangpinSchemeOption.Ziguang
        keyboardView.setShuangpinConfig(
            badge = when (spScheme) {
                ShuangpinSchemeOption.Xiaohe -> "鹤"
                ShuangpinSchemeOption.Ziranma -> "自"
                ShuangpinSchemeOption.Microsoft -> "微"
                ShuangpinSchemeOption.Sogou -> "搜"
                ShuangpinSchemeOption.Ziguang -> "紫"
                ShuangpinSchemeOption.SmartAbc -> "智"
            },
            needsSemicolon = needsSemicolon
        )
        val prevLayout = keyboardView.layoutKind
        if (!sensitiveField && keyboardView.layoutKind != KeyboardCanvasView.LayoutKind.ENGLISH &&
            keyboardView.layoutKind != KeyboardCanvasView.LayoutKind.NUMBER
        ) {
            setActiveLayout(lastChineseLayout)
        }
        syncEngineConfig()
        topBar.updateOpenCcMode(prefs.engine.resolveOpenCcMode())
        updateKeyboardPaddingAndHeight()
        if (prevLayout != keyboardView.layoutKind || lastSnapshot.composing || lastSnapshot.candidates.isNotEmpty()) {
            val maxC = if (activePanel == ActivePanel.EXPANDED_CANDIDATES) 120 else 48
            renderSnapshot(NonaEngineManager.refreshSnapshot(maxCands = maxC))
        }
    }

    fun syncEngineConfig() {
        val prefs = AppPrefs.getInstance()
        val engMode = when (keyboardView.layoutKind) {
            KeyboardCanvasView.LayoutKind.T9_ZH -> NonaInputMode.T9
            KeyboardCanvasView.LayoutKind.QWERTY_ZH -> NonaInputMode.Qwerty
            KeyboardCanvasView.LayoutKind.SHUANGPIN_ZH -> NonaInputMode.Shuangpin
            KeyboardCanvasView.LayoutKind.ENGLISH -> NonaInputMode.English
            KeyboardCanvasView.LayoutKind.NUMBER -> NonaInputMode.English
        }
        NonaEngineManager.updateConfig(
            inputMode = engMode,
            shuangpinScheme = prefs.engine.shuangpinScheme.getValue(),
            openCcMode = prefs.engine.resolveOpenCcMode(),
            fuzzyBits = prefs.engine.computeFuzzyBits(),
            enablePrediction = !sensitiveField && prefs.engine.enablePrediction.getValue(),
            enableT9Mixed = prefs.engine.enableT9MixedEnglish.getValue(),
            enableEnglishComp = !passwordField && prefs.engine.enableEnglishCompletion.getValue(),
            enableLearning = !sensitiveField && prefs.engine.enableLearning.getValue()
        )
    }

    fun onStartInput(
        isSensitive: Boolean,
        isPassword: Boolean,
        preferEnglish: Boolean,
        preferNumber: Boolean,
        restarting: Boolean = false,
        enterActionLabel: String,
        surroundingBefore: String
    ) {
        sensitiveField = isSensitive
        passwordField = isPassword
        textEditPanel?.resetSelectionState()
        keyboardView.setEnterLabel(enterActionLabel)
        expandedPanel?.setEnterLabel(enterActionLabel)
        if (isSensitive) {
            ClipboardManager.clearLastEntry()
            topBar.clearClipboardSuggestion()
        } else if (AppPrefs.getInstance().clipboard.clipboardSuggestion.getValue()) {
            val lastClip = ClipboardManager.lastEntry
            if (lastClip != null && lastClip.text.isNotBlank()) {
                val timeout = AppPrefs.getInstance().clipboard.clipboardItemTimeout.getValue()
                val ageMs = System.currentTimeMillis() - lastClip.timestamp
                if (timeout <= 0 || ageMs < timeout * 1000L) {
                    val mask = AppPrefs.getInstance().clipboard.clipboardMaskSensitive.getValue()
                    val disp = if (lastClip.sensitive && mask) "••••••••" else lastClip.text
                    val remSec = if (timeout > 0) ((timeout * 1000L - ageMs) / 1000L).toInt().coerceAtLeast(1) else 0
                    topBar.showClipboardSuggestion(lastClip.text, disp, remSec)
                } else {
                    ClipboardManager.clearLastEntry()
                }
            }
        }
        val resetOnFocus = AppPrefs.getInstance().keyboard.focusChangeResetKeyboard.getValue()
        if (resetOnFocus || !restarting) {
            showPanel(ActivePanel.KEYBOARD)
            val targetLayout = when {
                preferNumber -> KeyboardCanvasView.LayoutKind.NUMBER
                preferEnglish -> KeyboardCanvasView.LayoutKind.ENGLISH
                else -> lastChineseLayout
            }
            setActiveLayout(targetLayout)
        } else {
            if (preferNumber) {
                setActiveLayout(KeyboardCanvasView.LayoutKind.NUMBER)
            } else if (preferEnglish) {
                setActiveLayout(KeyboardCanvasView.LayoutKind.ENGLISH)
            } else {
                syncEngineConfig()
            }
        }
        val snap = NonaEngineManager.reset()
        if (!isSensitive && surroundingBefore.isNotEmpty()) {
            NonaEngineManager.setSurroundingContext(surroundingBefore)
        } else {
            NonaEngineManager.setSurroundingContext("")
        }
        renderSnapshot(snap)
        ViewCompat.requestApplyInsets(this)
    }

    fun onFinishInput() {
        cancelVoiceIfRunning()
        topBar.clearClipboardSuggestion()
        textEditPanel?.resetSelectionState()
        NonaEngineManager.setSurroundingContext("")
        showPanel(ActivePanel.KEYBOARD)
        val snap = NonaEngineManager.reset()
        renderSnapshot(snap)
    }

    fun onExternalCursorJump(fromOwnCommit: Boolean = false) {
        if (voiceActive && !fromOwnCommit) {
            finalizeVoiceImmediatelyForTyping()
            return
        }
        if (lastSnapshot.composing || (!fromOwnCommit && lastSnapshot.candidates.isNotEmpty())) {
            NonaEngineManager.setSurroundingContext("")
            renderSnapshot(NonaEngineManager.reset())
            if (activePanel == ActivePanel.EXPANDED_CANDIDATES) {
                showPanel(ActivePanel.KEYBOARD)
            }
        }
    }

    private fun clearStalePredictions() {
        if (!lastSnapshot.composing && lastSnapshot.candidates.isNotEmpty()) {
            NonaEngineManager.setSurroundingContext("")
            renderSnapshot(NonaEngineManager.reset())
        }
    }

    fun handleBackKey(): Boolean {
        if (voiceActive) {
            cancelVoiceIfRunning()
            return true
        }
        if (activePanel != ActivePanel.KEYBOARD) {
            showPanel(ActivePanel.KEYBOARD)
            return true
        }
        if (lastSnapshot.composing) {
            renderSnapshot(NonaEngineManager.reset())
            return true
        }
        return false
    }

    fun showClipboardSuggestion(rawText: String?, displayText: String? = rawText, timeoutSeconds: Int = 30) {
        if (!sensitiveField && !lastSnapshot.composing) {
            topBar.showClipboardSuggestion(rawText, displayText, timeoutSeconds)
        }
    }

    private fun setActiveLayout(kind: KeyboardCanvasView.LayoutKind, shift: KeyboardCanvasView.ShiftState = KeyboardCanvasView.ShiftState.LOWER) {
        if (kind != KeyboardCanvasView.LayoutKind.NUMBER) {
            lastNonNumberLayout = kind
        }
        if (kind == KeyboardCanvasView.LayoutKind.T9_ZH ||
            kind == KeyboardCanvasView.LayoutKind.QWERTY_ZH ||
            kind == KeyboardCanvasView.LayoutKind.SHUANGPIN_ZH
        ) {
            lastChineseLayout = kind
        }
        keyboardView.setLayout(kind, shift)
        syncEngineConfig()
    }

    fun onSelectionStateChanged(selecting: Boolean) {
        textEditPanel?.setSelecting(selecting)
    }

    private fun showPanel(panel: ActivePanel, title: String? = null) {
        if (voiceActive && panel != ActivePanel.KEYBOARD) {
            cancelVoiceIfRunning()
        }
        activePanel = panel
        bodySlot.removeAllViews()
        val lp = FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        when (panel) {
            ActivePanel.KEYBOARD -> {
                expandedPanel?.resetFilters()
                bodySlot.addView(keyboardView, lp)
                topBar.clearPanelTitle(lastSnapshot.candidates.isNotEmpty())
                topBar.showCandidates(lastSnapshot.candidates, expanded = false)
            }
            ActivePanel.EXPANDED_CANDIDATES -> {
                val p = expandedPanel ?: ExpandedCandidatePanelView(context).also { ep ->
                    ep.applyTheme(theme, resolveTypeface())
                    ep.setEnterLabel(keyboardView.enterLabel)
                    ep.listener = object : ExpandedCandidatePanelView.Listener {
                        override fun onCandidateClick(engineIndex: Int, candidate: EngineCandidate) {
                            handleSelectCandidate(engineIndex)
                        }
                        override fun onCandidateLongPress(engineIndex: Int, candidate: EngineCandidate) {
                            handleForgetCandidate(engineIndex, candidate)
                        }
                        override fun onT9SyllableClick(option: T9SyllableOption) {
                            renderSnapshot(NonaEngineManager.lockT9Syllable(lastSnapshot.revision, option, maxCands = 120))
                        }
                        override fun onUnlockLastSyllable() {
                            renderSnapshot(NonaEngineManager.unlockLastT9Syllable(maxCands = 120))
                        }
                        override fun onBackspace() {
                            keyboardView.listener?.onBackspace()
                        }
                        override fun onEnter() {
                            keyboardView.listener?.onEnter()
                        }
                        override fun onClose() {
                            showPanel(ActivePanel.KEYBOARD)
                        }
                    }
                    expandedPanel = ep
                }
                p.resetFilters()
                val offset = topBar.candidateStrip.visibleFullyFitCount()
                val snap = NonaEngineManager.refreshSnapshot(maxCands = 120)
                lastSnapshot = snap
                keyboardView.setEngineState(snap.composing, snap.hasLocks, snap.t9Options)
                p.update(snap.candidates, snap.t9Options, hasLocks = snap.hasLocks, offset = offset)
                bodySlot.addView(p, lp)
                topBar.showCandidates(snap.candidates, expanded = true)
            }
            ActivePanel.QUICK_SETTINGS -> {
                val p = quickSettingsPanel ?: QuickSettingsPanelView(context).also { qp ->
                    qp.listener = object : QuickSettingsPanelView.Listener {
                        override fun onQuickAction(action: QuickSettingsPanelView.ActionId) {
                            handleQuickAction(action)
                        }
                    }
                    quickSettingsPanel = qp
                }
                p.applyThemeAndRefresh(theme)
                bodySlot.addView(p, lp)
                topBar.showPanelTitle(title ?: "快捷设置")
            }
            ActivePanel.CLIPBOARD -> {
                val p = clipboardPanel ?: ClipboardPanelView(
                    context = context,
                    scope = scope,
                    onCommitText = { text ->
                        commitTextDirect(text)
                        if (AppPrefs.getInstance().clipboard.clipboardReturnAfterPaste.getValue()) {
                            showPanel(ActivePanel.KEYBOARD)
                        }
                    },
                    onHideForActivity = { service.requestHideSelf(0) }
                ).also { clipboardPanel = it }
                p.applyTheme(theme)
                p.refresh()
                bodySlot.addView(p, lp)
                topBar.showPanelTitle(title ?: "剪贴板与常用语")
            }
            ActivePanel.SYMBOLS -> {
                val p = symbolPanel ?: SymbolPickerPanelView(
                    context = context,
                    onCommitSymbol = { sym, isSymbolMode ->
                        commitTextDirect(sym, checkPairedCursor = true)
                        if (isSymbolMode && AppPrefs.getInstance().symbols.symbolReturnAfterCommit.getValue()) {
                            showPanel(ActivePanel.KEYBOARD)
                        }
                    },
                    onBackspace = { service.sendBackspaceKey() },
                    onClose = { showPanel(ActivePanel.KEYBOARD) },
                    onModeChanged = { kind ->
                        topBar.showPanelTitle(kind.title)
                    }
                ).also { symbolPanel = it }
                val initialKind = when (title) {
                    "表情" -> SymbolPickerPanelView.PickerKind.EMOJI
                    "颜文字" -> SymbolPickerPanelView.PickerKind.EMOTICON
                    else -> SymbolPickerPanelView.PickerKind.SYMBOL
                }
                p.openMode(initialKind, theme)
                bodySlot.addView(p, lp)
                topBar.showPanelTitle(initialKind.title)
            }
            ActivePanel.TEXT_EDIT -> {
                val p = textEditPanel ?: TextEditingPanelView(context) { act ->
                    service.handleTextEditAction(act)
                }.also { textEditPanel = it }
                p.applyTheme(theme)
                p.setSelecting(service.isTextSelecting())
                bodySlot.addView(p, lp)
                topBar.showPanelTitle(title ?: "文本编辑")
            }
            ActivePanel.VOICE -> {
                // Inline voice mode keeps KeyboardCanvasView visible; fallback cleanly to keyboard
                activePanel = ActivePanel.KEYBOARD
                bodySlot.addView(keyboardView, lp)
            }
        }
    }

    private fun renderSnapshot(snap: EngineSnapshot) {
        lastSnapshot = snap
        if (snap.commitText.isNotEmpty()) {
            service.commitText(snap.commitText)
        }
        preeditBar.updateSpans(snap.preeditSpans)
        keyboardView.setEngineState(snap.composing, snap.hasLocks, snap.t9Options)

        if (activePanel == ActivePanel.EXPANDED_CANDIDATES) {
            if (snap.candidates.isEmpty()) {
                showPanel(ActivePanel.KEYBOARD)
            } else {
                topBar.showCandidates(snap.candidates, expanded = true)
                val offset = topBar.candidateStrip.visibleFullyFitCount()
                expandedPanel?.update(snap.candidates, snap.t9Options, hasLocks = snap.hasLocks, offset = offset)
            }
        } else if (activePanel == ActivePanel.KEYBOARD) {
            topBar.showCandidates(snap.candidates, expanded = false)
        }
    }

    private fun handleForgetCandidate(engineIndex: Int, candidate: EngineCandidate) {
        if (candidate.display.isEmpty()) return
        val anchor: View = if (activePanel == ActivePanel.EXPANDED_CANDIDATES) {
            expandedPanel ?: topBar
        } else {
            topBar.candidateStrip
        }
        val popup = PopupMenu(context, anchor)
        popup.menu.add(0, 1, 0, "遗忘「${candidate.display}」")
        popup.setOnMenuItemClickListener {
            val maxC = if (activePanel == ActivePanel.EXPANDED_CANDIDATES) 120 else 48
            val snap = NonaEngineManager.forgetCandidate(engineIndex, maxCands = maxC)
            Toast.makeText(context, "已遗忘「${candidate.display}」", Toast.LENGTH_SHORT).show()
            renderSnapshot(snap)
            true
        }
        popup.show()
    }

    private fun handleSelectCandidate(index: Int, appendEnglishSpace: Boolean = true) {
        val wasEnglish = keyboardView.layoutKind == KeyboardCanvasView.LayoutKind.ENGLISH
        val maxC = if (activePanel == ActivePanel.EXPANDED_CANDIDATES) 120 else 48
        val snap = NonaEngineManager.selectCandidate(index, maxCands = maxC)
        renderSnapshot(snap)
        if (wasEnglish && appendEnglishSpace && snap.commitText.isNotEmpty()) {
            service.commitText(" ")
        }
        if (!snap.composing && activePanel == ActivePanel.EXPANDED_CANDIDATES) {
            showPanel(ActivePanel.KEYBOARD)
        }
    }

    private fun commitTextDirect(text: String, checkPairedCursor: Boolean = false) {
        if (lastSnapshot.composing) {
            val rawSnap = NonaEngineManager.selectCandidate(0)
            renderSnapshot(rawSnap)
            if (rawSnap.composing) return
        }
        service.commitText(text)
        clearStalePredictions()
        if (checkPairedCursor && PairedSymbols.isPaired(text)) {
            service.moveCursorBy(-1)
        }
    }

    private fun wireCallbacks() {
        topBar.listener = object : InputTopBarView.Listener {
            override fun onToolbarItemClick(item: ToolbarItem) {
                when (item) {
                    is ToolbarItem.PinnedAction -> when (item.actionName) {
                        ToolbarItem.ACTION_CHTTRANS -> toggleOpenCcTraditional()
                        ToolbarItem.ACTION_PINYIN_PREDICTION -> {
                            val pref = AppPrefs.getInstance().engine.enablePrediction
                            pref.setValue(!pref.getValue())
                            syncEngineConfig()
                            topBar.rebuildIdleButtons()
                        }
                    }
                    is ToolbarItem.BuiltinItem -> when (item.builtin) {
                        ToolbarItem.Builtin.Undo -> service.sendCtrlKey(android.view.KeyEvent.KEYCODE_Z)
                        ToolbarItem.Builtin.Redo -> service.sendRedoKey()
                        ToolbarItem.Builtin.TextEditing -> showPanel(ActivePanel.TEXT_EDIT, "文本编辑")
                        ToolbarItem.Builtin.Clipboard -> showPanel(ActivePanel.CLIPBOARD, "剪贴板与常用语")
                        ToolbarItem.Builtin.Emoji -> showPanel(ActivePanel.SYMBOLS, "表情")
                        ToolbarItem.Builtin.StatusArea -> showPanel(ActivePanel.QUICK_SETTINGS, "快捷设置")
                        ToolbarItem.Builtin.HideKeyboard -> service.requestHideSelf(0)
                        ToolbarItem.Builtin.SwitchInputMethod -> InputMethodUtil.showPicker()
                        ToolbarItem.Builtin.VoiceInput -> triggerVoiceEntry(fromSpaceHold = false)
                    }
                }
            }

            override fun onClipboardSuggestionClick(text: String) {
                ClipboardManager.clearLastEntry()
                commitTextDirect(text)
            }

            override fun onClipboardSuggestionDismissed() {
                ClipboardManager.clearLastEntry()
            }

            override fun onToggleExpandCandidates() {
                if (activePanel == ActivePanel.EXPANDED_CANDIDATES) {
                    showPanel(ActivePanel.KEYBOARD)
                } else {
                    showPanel(ActivePanel.EXPANDED_CANDIDATES)
                }
            }

            override fun onSwipeDownHideKeyboard() {
                service.requestHideSelf(0)
            }

            override fun onBackToKeyboard() {
                showPanel(ActivePanel.KEYBOARD)
            }

            override fun onCandidateClick(engineIndex: Int, candidate: EngineCandidate) {
                handleSelectCandidate(engineIndex)
            }

            override fun onCandidateLongPress(engineIndex: Int, candidate: EngineCandidate) {
                handleForgetCandidate(engineIndex, candidate)
            }

            override fun onVoiceCancelClick() {
                cancelVoiceIfRunning()
            }

            override fun onVoiceDoneClick() {
                finishVoiceAndCommit()
            }

            override fun onVoiceFallbackSystemClick() {
                cancelVoiceIfRunning()
                switchToSystemVoiceIme()
            }

            override fun onVoiceOpenSettingsClick() {
                cancelVoiceIfRunning()
                launchSettings("keyboard")
            }
        }

        keyboardView.listener = object : KeyboardCanvasView.Listener {
            override fun onT9Digit(digit: Char) {
                if (voiceActive) finalizeVoiceImmediatelyForTyping()
                // In T9, key '1' (分词) is a syllable separator during composing only; ignore when idle
                if (digit == '1' && !lastSnapshot.composing) {
                    clearStalePredictions()
                    return
                }
                renderSnapshot(NonaEngineManager.pushChar(digit))
            }

            override fun onAlphaChar(ch: Char) {
                if (voiceActive) finalizeVoiceImmediatelyForTyping()
                if (keyboardView.layoutKind == KeyboardCanvasView.LayoutKind.ENGLISH) {
                    // Static read-only en_words.ntab works everywhere except password fields
                    if (!AppPrefs.getInstance().engine.enableEnglishCompletion.getValue() || passwordField) {
                        service.commitText(ch.toString())
                    } else {
                        renderSnapshot(NonaEngineManager.pushChar(ch))
                    }
                    if (keyboardView.shiftState == KeyboardCanvasView.ShiftState.UPPER) {
                        keyboardView.setLayout(KeyboardCanvasView.LayoutKind.ENGLISH, KeyboardCanvasView.ShiftState.LOWER)
                    }
                } else {
                    renderSnapshot(NonaEngineManager.pushChar(ch.lowercaseChar()))
                }
            }

            override fun onDirectCommit(text: String, fromLongPressPopup: Boolean) {
                if (voiceActive) finalizeVoiceImmediatelyForTyping()
                val isT9 = keyboardView.layoutKind == KeyboardCanvasView.LayoutKind.T9_ZH
                if (lastSnapshot.composing) {
                    val snap = if (fromLongPressPopup && isT9 &&
                        AppPrefs.getInstance().keyboard.t9LongPressComposingBehavior.getValue() ==
                        T9LongPressComposingBehavior.ClearAndCommit
                    ) {
                        NonaEngineManager.reset()
                    } else if (lastSnapshot.candidates.isNotEmpty()) {
                        NonaEngineManager.selectCandidate(0)
                    } else {
                        NonaEngineManager.commitRawInput()
                    }
                    renderSnapshot(snap)
                    if (snap.composing) return
                }
                service.commitText(text)
                clearStalePredictions()
                if (PairedSymbols.isPaired(text)) {
                    service.moveCursorBy(-1)
                }
            }

            override fun onBackspace() {
                if (voiceActive) {
                    // Tapping Backspace during hands-free inline voice cancels the unconfirmed speech draft
                    cancelVoiceIfRunning()
                    return
                }
                if (lastSnapshot.composing) {
                    renderSnapshot(NonaEngineManager.backspace())
                } else if (lastSnapshot.candidates.isNotEmpty()) {
                    // Match fcitx5 two-stage Backspace: 1st tap dismisses next-word predictions without deleting text
                    clearStalePredictions()
                } else {
                    service.sendBackspaceKey()
                }
            }

            override fun onBackspaceSwipeLeft() {
                if (voiceActive) {
                    cancelVoiceIfRunning()
                    return
                }
                if (lastSnapshot.composing || lastSnapshot.candidates.isNotEmpty()) {
                    NonaEngineManager.setSurroundingContext("")
                    renderSnapshot(NonaEngineManager.reset())
                } else {
                    service.sendBackspaceKey()
                }
            }

            override fun onEnter() {
                if (voiceActive) {
                    finishVoiceAndCommit()
                    return
                }
                if (lastSnapshot.composing) {
                    when (keyboardView.layoutKind) {
                        KeyboardCanvasView.LayoutKind.T9_ZH -> {
                            // Match v0.1 fcitx5 T9: Enter selects top Chinese candidate (never raw digits)
                            if (lastSnapshot.candidates.isNotEmpty()) {
                                handleSelectCandidate(0)
                            } else {
                                renderSnapshot(NonaEngineManager.reset())
                            }
                        }
                        KeyboardCanvasView.LayoutKind.ENGLISH -> {
                            // Match v0.1 English: commit word and immediately execute Enter/Search/Send
                            renderSnapshot(NonaEngineManager.commitRawInput())
                            service.sendEnterKey()
                        }
                        else -> {
                            renderSnapshot(NonaEngineManager.commitRawInput())
                        }
                    }
                } else {
                    service.sendEnterKey()
                    clearStalePredictions()
                }
            }

            override fun onSpace() {
                if (voiceActive) {
                    finishVoiceAndCommit()
                    return
                }
                if (lastSnapshot.composing) {
                    if (lastSnapshot.candidates.isNotEmpty()) {
                        handleSelectCandidate(0, appendEnglishSpace = true)
                    } else {
                        renderSnapshot(NonaEngineManager.commitRawInput())
                    }
                } else {
                    service.commitText(" ")
                    clearStalePredictions()
                }
            }

            override fun onSpaceLongPress() {
                when (AppPrefs.getInstance().keyboard.spaceKeyLongPressBehavior.getValue()) {
                    SpaceLongPressBehavior.VoiceInput -> triggerVoiceEntry(fromSpaceHold = true)
                    SpaceLongPressBehavior.None -> {}
                    else -> InputMethodUtil.showPicker()
                }
            }

            override fun onSpaceSwipeCursor(steps: Int) {
                if (!lastSnapshot.composing) {
                    service.moveCursorBy(steps)
                }
            }

            override fun onUnlockLastSyllable() {
                renderSnapshot(NonaEngineManager.unlockLastT9Syllable())
            }

            override fun onT9SyllableClick(option: T9SyllableOption) {
                renderSnapshot(NonaEngineManager.lockT9Syllable(lastSnapshot.revision, option))
            }

            override fun onToggleNumberLayout() {
                if (lastSnapshot.composing) {
                    renderSnapshot(NonaEngineManager.selectCandidate(0))
                } else {
                    clearStalePredictions()
                }
                if (keyboardView.layoutKind == KeyboardCanvasView.LayoutKind.NUMBER) {
                    setActiveLayout(lastNonNumberLayout)
                } else {
                    setActiveLayout(KeyboardCanvasView.LayoutKind.NUMBER)
                }
            }

            override fun onToggleLang() {
                if (lastSnapshot.composing) {
                    if (keyboardView.layoutKind == KeyboardCanvasView.LayoutKind.T9_ZH && lastSnapshot.candidates.isNotEmpty()) {
                        renderSnapshot(NonaEngineManager.selectCandidate(0))
                    } else {
                        renderSnapshot(NonaEngineManager.commitRawInput())
                    }
                } else {
                    clearStalePredictions()
                }
                if (keyboardView.layoutKind == KeyboardCanvasView.LayoutKind.ENGLISH) {
                    setActiveLayout(lastChineseLayout)
                } else {
                    setActiveLayout(KeyboardCanvasView.LayoutKind.ENGLISH)
                }
            }

            override fun onLangLongPress() {
                InputMethodUtil.showPicker()
            }

            override fun onOpenSymbolPicker() {
                showPanel(ActivePanel.SYMBOLS, "符号")
            }

            override fun onShiftLongPress() {
                if (keyboardView.layoutKind == KeyboardCanvasView.LayoutKind.ENGLISH) {
                    keyboardView.setLayout(KeyboardCanvasView.LayoutKind.ENGLISH, KeyboardCanvasView.ShiftState.LOCKED)
                }
            }

            override fun onShiftToggle() {
                when (keyboardView.layoutKind) {
                    KeyboardCanvasView.LayoutKind.ENGLISH -> {
                        val now = android.os.SystemClock.uptimeMillis()
                        val next = when (keyboardView.shiftState) {
                            KeyboardCanvasView.ShiftState.LOWER -> KeyboardCanvasView.ShiftState.UPPER
                            KeyboardCanvasView.ShiftState.UPPER ->
                                if (now - lastShiftTapTimeMs <= 300L) KeyboardCanvasView.ShiftState.LOCKED
                                else KeyboardCanvasView.ShiftState.LOWER
                            KeyboardCanvasView.ShiftState.LOCKED -> KeyboardCanvasView.ShiftState.LOWER
                        }
                        lastShiftTapTimeMs = now
                        keyboardView.setLayout(KeyboardCanvasView.LayoutKind.ENGLISH, next)
                    }
                    KeyboardCanvasView.LayoutKind.QWERTY_ZH -> {
                        if (lastSnapshot.composing) {
                            renderSnapshot(NonaEngineManager.pushChar('\''))
                        } else {
                            service.commitText("'")
                        }
                    }
                    KeyboardCanvasView.LayoutKind.SHUANGPIN_ZH -> {
                        if (!lastSnapshot.composing) {
                            val all = ShuangpinSchemeOption.entries
                            val cur = AppPrefs.getInstance().engine.shuangpinScheme.getValue()
                            val next = all[(cur.ordinal + 1) % all.size]
                            AppPrefs.getInstance().engine.shuangpinScheme.setValue(next)
                            syncLayoutFromPrefs()
                            Toast.makeText(context, context.getString(next.stringRes), Toast.LENGTH_SHORT).show()
                        } else {
                            renderSnapshot(NonaEngineManager.pushChar('\''))
                        }
                    }
                    else -> {}
                }
            }
        }
    }

    private fun toggleOpenCcTraditional() {
        val eng = AppPrefs.getInstance().engine
        eng.traditionalEnabled.setValue(!eng.traditionalEnabled.getValue())
        val resolved = eng.resolveOpenCcMode()
        syncEngineConfig()
        topBar.updateOpenCcMode(resolved)
        if (lastSnapshot.composing || lastSnapshot.candidates.isNotEmpty()) {
            val maxC = if (activePanel == ActivePanel.EXPANDED_CANDIDATES) 120 else 48
            renderSnapshot(NonaEngineManager.refreshSnapshot(maxCands = maxC))
        }
    }

    private fun handleQuickAction(action: QuickSettingsPanelView.ActionId) {
        val prefs = AppPrefs.getInstance()
        when (action) {
            QuickSettingsPanelView.ActionId.CYCLE_LAYOUT -> {
                val all = ChineseLayoutMode.entries
                val next = all[(prefs.keyboard.chineseLayoutMode.getValue().ordinal + 1) % all.size]
                prefs.keyboard.chineseLayoutMode.setValue(next)
                syncLayoutFromPrefs()
                setActiveLayout(lastChineseLayout)
                showPanel(ActivePanel.KEYBOARD)
            }
            QuickSettingsPanelView.ActionId.CYCLE_OPENCC -> {
                toggleOpenCcTraditional()
                quickSettingsPanel?.rebuildGrid()
            }
            QuickSettingsPanelView.ActionId.VOICE -> triggerVoiceEntry(fromSpaceHold = false)
            QuickSettingsPanelView.ActionId.CLIPBOARD -> showPanel(ActivePanel.CLIPBOARD, "剪贴板与常用语")
            QuickSettingsPanelView.ActionId.TEXT_EDIT -> showPanel(ActivePanel.TEXT_EDIT, "文本编辑")
            QuickSettingsPanelView.ActionId.THEMES -> launchSettings("theme")
            QuickSettingsPanelView.ActionId.EXTERNAL_DICTS -> launchSettings("external_dicts")
            QuickSettingsPanelView.ActionId.USER_DICT -> launchSettings("user_dict")
            QuickSettingsPanelView.ActionId.TOGGLE_PREDICTION -> {
                val p = prefs.engine.enablePrediction
                p.setValue(!p.getValue())
                syncEngineConfig()
                quickSettingsPanel?.rebuildGrid()
            }
            QuickSettingsPanelView.ActionId.TOGGLE_BORDER -> {
                val p = ThemeManager.prefs.keyBorder
                p.setValue(!p.getValue())
                applyTheme(ThemeManager.activeTheme)
                quickSettingsPanel?.rebuildGrid()
            }
            QuickSettingsPanelView.ActionId.TOGGLE_T9_MIXED -> {
                val p = prefs.engine.enableT9MixedEnglish
                p.setValue(!p.getValue())
                syncEngineConfig()
                quickSettingsPanel?.rebuildGrid()
            }
            QuickSettingsPanelView.ActionId.TOOLBAR_SETTINGS -> launchSettings("toolbar")
            QuickSettingsPanelView.ActionId.EMOJI -> showPanel(ActivePanel.SYMBOLS, "表情")
            QuickSettingsPanelView.ActionId.SWITCH_IME -> InputMethodUtil.showPicker()
            QuickSettingsPanelView.ActionId.MORE_SETTINGS -> launchSettings(null)
        }
    }

    private fun launchSettings(route: String?) {
        val intent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (route != null) putExtra(MainActivity.EXTRA_SETTINGS_ROUTE, route)
        }
        context.startActivity(intent)
        service.requestHideSelf(0)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activeTouchPointerId = ev.getPointerId(0)
                lastTouchY = ev.y
                isPointerDown = true
            }
            MotionEvent.ACTION_MOVE -> {
                if (voiceHoldActive) {
                    val idx = ev.findPointerIndex(voiceHoldPointerId)
                    if (idx >= 0) {
                        val y = ev.getY(idx)
                        lastTouchY = y
                        onVoiceHoldMove(y - voiceHoldStartY)
                    }
                    return true
                }
                val idx = ev.findPointerIndex(activeTouchPointerId)
                if (idx >= 0) {
                    lastTouchY = ev.getY(idx)
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val upIdx = ev.actionIndex
                val upPid = ev.getPointerId(upIdx)
                if (voiceHoldActive && upPid == voiceHoldPointerId) {
                    val y = ev.getY(upIdx)
                    val heldMs = SystemClock.uptimeMillis() - voiceHoldStartTimeMs
                    onVoiceHoldRelease(y - voiceHoldStartY, heldMs, isSystemCancel = false)
                    return true
                }
                if (upPid == activeTouchPointerId) {
                    isPointerDown = false
                    activeTouchPointerId = MotionEvent.INVALID_POINTER_ID
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasCancel = ev.actionMasked == MotionEvent.ACTION_CANCEL
                isPointerDown = false
                if (voiceHoldActive) {
                    val idx = ev.findPointerIndex(voiceHoldPointerId)
                    val y = if (idx >= 0) ev.getY(idx) else lastTouchY
                    val heldMs = SystemClock.uptimeMillis() - voiceHoldStartTimeMs
                    activeTouchPointerId = MotionEvent.INVALID_POINTER_ID
                    onVoiceHoldRelease(y - voiceHoldStartY, heldMs, isSystemCancel = wasCancel)
                    return true
                }
                activeTouchPointerId = MotionEvent.INVALID_POINTER_ID
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun switchToSystemVoiceIme() {
        val preferred = AppPrefs.getInstance().keyboard.preferredVoiceInput.getValue()
        val target = InputMethodUtil.findVoiceSubtype(preferred)
        if (target != null) {
            InputMethodUtil.switchInputMethod(service, target.first, target.second)
        } else {
            Toast.makeText(context, R.string.voice_input_not_enabled, Toast.LENGTH_SHORT).show()
            InputMethodUtil.showPicker()
        }
    }

    private fun triggerVoiceEntry(fromSpaceHold: Boolean = false) {
        if (sensitiveField || passwordField) return
        val engine = AppPrefs.getInstance().keyboard.voiceInputEngine.getValue()
        if (engine == VoiceInputEngine.SystemVoiceIme || !BuildConfig.VOICE_FEATURE_ENABLED) {
            if (!BuildConfig.VOICE_FEATURE_ENABLED) {
                Toast.makeText(context, R.string.voice_lite_unavailable, Toast.LENGTH_SHORT).show()
            } else {
                switchToSystemVoiceIme()
            }
            return
        }
        if (!LocalVoiceEngine.hasRecordPermission(context)) {
            VoicePermissionActivity.launch(context)
            return
        }
        // If already in hands-free voice, tapping the voice icon again finishes & refines
        if (voiceActive && !fromSpaceHold) {
            finishVoiceAndCommit()
            return
        }
        // Commit any active composing preedit (not predictions) before recording
        if (lastSnapshot.composing) {
            renderSnapshot(NonaEngineManager.selectCandidate(0))
        }
        renderSnapshot(NonaEngineManager.reset())

        // Keep keyboard visible (return from any sub-panel such as Quick Settings)
        if (activePanel != ActivePanel.KEYBOARD) {
            showPanel(ActivePanel.KEYBOARD)
        }
        keyboardView.clearPressedState()

        val hold = fromSpaceHold && isPointerDown
        voiceActive = true
        voiceHoldActive = hold
        voiceHoldPointerId = if (hold) activeTouchPointerId else MotionEvent.INVALID_POINTER_ID
        voiceHoldStartY = lastTouchY
        voiceHoldStartTimeMs = SystemClock.uptimeMillis()
        voiceInCancelZone = false
        startInlineVoiceInput(triggeredByHold = hold)
    }

    private fun startInlineVoiceInput(triggeredByHold: Boolean) {
        voiceLoadJob?.cancel()
        voiceTimerJob?.cancel()
        voiceSessionId = -1L
        voiceHasSpeech = false
        voiceComposingWritten = false
        voicePendingFinishAfterLoad = false
        voiceFinishing = false
        voiceInCancelZone = false
        voiceCurrentStage = VoiceEngineStage.Idle
        voiceListenStartMs = 0L

        topBar.showInlineVoice(
            status = context.getString(R.string.voice_status_loading),
            holding = triggeredByHold,
            inCancelZone = false
        )
        topBar.voiceWaveform.setAnimating(true)

        voiceLoadJob = scope.launch {
            val inv = withContext(Dispatchers.IO) { LocalVoiceEngine.inspectModels(context) }
            if (!voiceActive) return@launch
            val refine = AppPrefs.getInstance().keyboard.voiceTwoPassRefine.getValue()
            val runMode = LocalVoiceEngine.resolveRunMode(inv, refine)
            if (runMode == org.fcitx.fcitx5.android.input.voice.VoiceRunMode.Unavailable) {
                voiceHoldActive = false
                voiceCurrentStage = VoiceEngineStage.Error
                topBar.voiceWaveform.setAnimating(false)
                topBar.showInlineVoice(
                    status = context.getString(R.string.voice_model_missing_title),
                    holding = false,
                    missingModel = true
                )
                return@launch
            }
            val hotwords = if (AppPrefs.getInstance().keyboard.voiceHotwordsEnabled.getValue()) {
                NonaEngineManager.exportVoiceHotwords(200)
            } else {
                emptyList()
            }
            val id = LocalVoiceEngine.startSession(
                context = context,
                enableRefinePass = refine,
                preInspectedInventory = inv,
                hotwordPhrases = hotwords,
                onStage = { stage ->
                    post {
                        if (voiceActive) applyVoiceStageUi(stage)
                    }
                },
                onPartial = { text ->
                    post {
                        if (voiceActive && !voiceFinishing) {
                            if (text.isNotEmpty()) {
                                voiceHasSpeech = true
                                voiceComposingWritten = true
                                // Stream directly into host editor with composing underline (Gboard-style)
                                service.setComposingText(text)
                            }
                        }
                    }
                },
                onLevel = { lvl ->
                    post {
                        if (voiceActive) topBar.voiceWaveform.updateLevel(lvl)
                    }
                },
                onError = { msg ->
                    post {
                        if (!voiceActive) return@post
                        stopVoiceTimer()
                        voiceHoldActive = false
                        voiceCurrentStage = VoiceEngineStage.Error
                        topBar.voiceWaveform.setAnimating(false)
                        topBar.showInlineVoice(status = msg, holding = false, missingModel = true)
                    }
                },
                onMaxDuration = {
                    post {
                        if (voiceActive && !voiceFinishing) {
                            finishVoiceAndCommit()
                        }
                    }
                }
            )
            voiceSessionId = id
            if (id > 0L) {
                topBar.voiceWaveform.setAnimating(true)
                if (voicePendingFinishAfterLoad) {
                    voicePendingFinishAfterLoad = false
                    finishVoiceAndCommit()
                }
            } else {
                voicePendingFinishAfterLoad = false
            }
        }
    }

    private fun startVoiceTimer() {
        if (voiceTimerJob?.isActive == true) return
        if (voiceListenStartMs == 0L) {
            voiceListenStartMs = SystemClock.uptimeMillis()
        }
        voiceTimerJob = scope.launch {
            while (isActive && voiceActive && !voiceFinishing && voiceCurrentStage == VoiceEngineStage.Listening) {
                updateVoiceListeningStatus()
                delay(500L)
            }
        }
    }

    private fun stopVoiceTimer() {
        voiceTimerJob?.cancel()
        voiceTimerJob = null
    }

    private fun formatVoiceListeningStatus(): String {
        val base = context.getString(
            when {
                voiceInCancelZone -> R.string.voice_release_to_cancel
                voiceHoldActive -> R.string.voice_status_listening_hold
                else -> R.string.voice_status_listening
            }
        )
        val elapsedSec = if (voiceListenStartMs > 0L) {
            ((SystemClock.uptimeMillis() - voiceListenStartMs) / 1000L).coerceAtLeast(0L)
        } else 0L
        return if (voiceInCancelZone || elapsedSec <= 0L) {
            base
        } else {
            val mm = elapsedSec / 60L
            val ss = elapsedSec % 60L
            String.format(Locale.US, "%s · %02d:%02d", base, mm, ss)
        }
    }

    private fun updateVoiceListeningStatus() {
        if (!voiceActive || voiceCurrentStage != VoiceEngineStage.Listening) return
        topBar.showInlineVoice(
            status = formatVoiceListeningStatus(),
            holding = voiceHoldActive,
            inCancelZone = voiceInCancelZone
        )
    }

    private fun applyVoiceStageUi(stage: VoiceEngineStage) {
        voiceCurrentStage = stage
        when (stage) {
            VoiceEngineStage.LoadingModel -> {
                stopVoiceTimer()
                topBar.showInlineVoice(
                    status = context.getString(R.string.voice_status_loading),
                    holding = voiceHoldActive
                )
                topBar.voiceWaveform.setAnimating(true)
            }
            VoiceEngineStage.Listening -> {
                topBar.voiceWaveform.setAnimating(true)
                startVoiceTimer()
                updateVoiceListeningStatus()
            }
            VoiceEngineStage.Refining -> {
                stopVoiceTimer()
                topBar.voiceWaveform.setAnimating(false)
                topBar.showInlineVoice(
                    status = context.getString(R.string.voice_status_refining),
                    holding = false,
                    refining = true
                )
            }
            VoiceEngineStage.Idle, VoiceEngineStage.Error -> {
                stopVoiceTimer()
                topBar.voiceWaveform.setAnimating(false)
            }
        }
    }

    private fun onVoiceHoldMove(dyPx: Float) {
        if (!voiceActive || !voiceHoldActive || voiceFinishing) return
        val cancelThreshold = -dp(64f)
        val nowCancel = dyPx < cancelThreshold
        if (nowCancel != voiceInCancelZone) {
            voiceInCancelZone = nowCancel
            InputFeedbacks.hapticFeedback(this)
            topBar.showInlineVoice(
                status = if (voiceCurrentStage == VoiceEngineStage.Listening) {
                    formatVoiceListeningStatus()
                } else if (voiceInCancelZone) {
                    context.getString(R.string.voice_release_to_cancel)
                } else {
                    context.getString(R.string.voice_status_loading)
                },
                holding = true,
                inCancelZone = voiceInCancelZone
            )
        }
    }

    private fun onVoiceHoldRelease(dyPx: Float, heldMs: Long, isSystemCancel: Boolean) {
        if (!voiceActive || !voiceHoldActive || voiceFinishing) return
        voiceHoldActive = false
        voiceHoldPointerId = MotionEvent.INVALID_POINTER_ID
        val cancelThreshold = -dp(64f)
        if (isSystemCancel || dyPx < cancelThreshold || voiceInCancelZone) {
            cancelVoiceIfRunning()
            return
        }
        val speechDetected = voiceHasSpeech || (voiceSessionId > 0L && LocalVoiceEngine.hasSpeechEnergy(voiceSessionId))
        if ((heldMs < VOICE_QUICK_RELEASE_LOCK_MS || voiceSessionId <= 0L) && !speechDetected) {
            // Quick release before speaking (or while model is loading): stay inline in hands-free mode
            voiceInCancelZone = false
            InputFeedbacks.hapticFeedback(this)
            topBar.showInlineVoice(
                status = if (voiceCurrentStage == VoiceEngineStage.Listening) {
                    formatVoiceListeningStatus()
                } else {
                    context.getString(R.string.voice_status_loading)
                },
                holding = false,
                inCancelZone = false
            )
            return
        }
        // Released after speaking -> immediately trigger Pass 2 SenseVoice refine & replace composing text!
        finishVoiceAndCommit()
    }

    /**
     * Finalize live partial text immediately when the user starts typing manually during hands-free voice.
     */
    private fun finalizeVoiceImmediatelyForTyping() {
        if (!voiceActive) return
        val hadDraft = voiceComposingWritten
        voiceActive = false
        voiceHoldActive = false
        voiceHoldPointerId = MotionEvent.INVALID_POINTER_ID
        voiceInCancelZone = false
        voicePendingFinishAfterLoad = false
        voiceFinishing = false
        voiceComposingWritten = false
        voiceLoadJob?.cancel()
        voiceLoadJob = null
        stopVoiceTimer()
        val sid = voiceSessionId
        if (sid > 0L) {
            voiceSessionId = -1L
            LocalVoiceEngine.cancelSession(sid)
        }
        if (hadDraft) {
            service.finishComposingText()
        }
        topBar.hideInlineVoice(lastSnapshot.candidates.isNotEmpty())
    }

    private fun finishVoiceAndCommit() {
        if (!voiceActive || voiceFinishing) return
        val sid = voiceSessionId
        if (sid <= 0L) {
            if (voiceLoadJob?.isActive == true) {
                voicePendingFinishAfterLoad = true
            } else {
                cancelVoiceIfRunning()
            }
            return
        }
        voiceFinishing = true
        voiceHoldActive = false
        stopVoiceTimer()
        topBar.voiceWaveform.setAnimating(false)
        topBar.showInlineVoice(
            status = context.getString(R.string.voice_status_refining),
            holding = false,
            refining = true
        )
        scope.launch {
            val res = withContext(Dispatchers.Default) {
                LocalVoiceEngine.finishSession(sid)
            }
            voiceSessionId = -1L
            if (voiceActive) {
                val text = res?.finalText.orEmpty()
                if (text.isNotBlank()) {
                    // Atomically replaces the live setComposingText draft with Pass 2 refined + punctuated text
                    service.commitText(text)
                    if (!sensitiveField) {
                        val clause = SurroundingContextExtractor.extract(text)
                        if (clause.isNotEmpty()) {
                            NonaEngineManager.setSurroundingContext(clause)
                        }
                    }
                } else if (voiceComposingWritten) {
                    service.setComposingText("")
                    service.finishComposingText()
                }
                voiceComposingWritten = false
                voiceFinishing = false
                voiceActive = false
                topBar.hideInlineVoice(lastSnapshot.candidates.isNotEmpty())
            }
        }
    }

    private fun cancelVoiceIfRunning() {
        val hadDraft = voiceComposingWritten
        voiceActive = false
        voiceHoldActive = false
        voiceHoldPointerId = MotionEvent.INVALID_POINTER_ID
        voiceInCancelZone = false
        voicePendingFinishAfterLoad = false
        voiceFinishing = false
        voiceComposingWritten = false
        voiceLoadJob?.cancel()
        voiceLoadJob = null
        stopVoiceTimer()
        val sid = voiceSessionId
        if (sid > 0L) {
            voiceSessionId = -1L
            LocalVoiceEngine.cancelSession(sid)
        }
        if (hadDraft) {
            service.setComposingText("")
            service.finishComposingText()
        }
        topBar.hideInlineVoice(lastSnapshot.candidates.isNotEmpty())
    }

    companion object {
        private const val VOICE_QUICK_RELEASE_LOCK_MS = 550L
    }
}
