package org.fcitx.fcitx5.android.input

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.FontManager
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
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
import org.fcitx.fcitx5.android.input.keyboard.SpaceLongPressBehavior
import org.fcitx.fcitx5.android.input.keyboard.T9LongPressComposingBehavior
import org.fcitx.fcitx5.android.input.voice.LocalVoiceEngine
import org.fcitx.fcitx5.android.input.voice.VoiceEngineStage
import org.fcitx.fcitx5.android.input.voice.VoiceInputEngine
import org.fcitx.fcitx5.android.input.voice.VoiceInputUi
import org.fcitx.fcitx5.android.input.voice.VoicePermissionActivity
import org.fcitx.fcitx5.android.ui.main.MainActivity
import org.fcitx.fcitx5.android.utils.DeviceUtil
import org.fcitx.fcitx5.android.utils.InputMethodUtil
import org.fcitx.fcitx5.android.utils.navbarFrameHeight
import splitties.dimensions.dp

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
    private var voiceSessionId: Long = -1L
    private var lastShiftTapTimeMs: Long = 0L

    val preeditBar = PreeditBarView(context).apply { visibility = GONE }
    val topBar = InputTopBarView(context)
    private val bodySlot = FrameLayout(context).apply {
        clipChildren = false
        clipToPadding = false
    }
    val keyboardView = KeyboardCanvasView(context)

    // Lazy sub-panels (inflated only when opened)
    private var expandedPanel: ExpandedCandidatePanelView? = null
    private var quickSettingsPanel: QuickSettingsPanelView? = null
    private var clipboardPanel: ClipboardPanelView? = null
    private var symbolPanel: SymbolPickerPanelView? = null
    private var textEditPanel: TextEditingPanelView? = null
    private var voiceUi: VoiceInputUi? = null

    private var systemNavBarBottomPx: Int = 0
    private var systemNavLeftPx: Int = 0
    private var systemNavRightPx: Int = 0

    init {
        orientation = VERTICAL
        clipChildren = false
        clipToPadding = false
        addView(preeditBar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(topBar, LayoutParams(LayoutParams.MATCH_PARENT, dp(44)))
        addView(bodySlot, LayoutParams(LayoutParams.MATCH_PARENT, computeKeyboardHeightPx()))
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
            val rawBottom = maxOf(nav.bottom, mand.bottom)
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

    fun topBarTopInWindow(): Int = topBar.top

    fun preeditTopInWindow(): Int = if (preeditBar.visibility == VISIBLE) preeditBar.top else topBar.top

    private fun computeKeyboardHeightPx(): Int {
        val dm = resources.displayMetrics
        val isLandscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val pct = if (isLandscape) {
            AppPrefs.getInstance().keyboard.keyboardHeightPercentLandscape.getValue()
        } else {
            AppPrefs.getInstance().keyboard.keyboardHeightPercent.getValue()
        }.coerceIn(18, 65)
        return (dm.heightPixels * pct / 100f).toInt().coerceAtLeast(dp(180))
    }

    private fun resolveTypeface(): Typeface? = runCatching {
        FontManager.getCustomTypeface()
    }.getOrNull()

    fun applyTheme(t: Theme) {
        theme = t
        val tf = resolveTypeface()
        val keyBorder = ThemeManager.prefs.keyBorder.getValue()
        background = t.backgroundDrawable(keyBorder)
        preeditBar.applyTheme(t, tf)
        topBar.applyTheme(t, tf)
        topBar.updateOpenCcMode(AppPrefs.getInstance().engine.resolveOpenCcMode())
        keyboardView.applyTheme(t, tf)
        expandedPanel?.applyTheme(t, tf)
        quickSettingsPanel?.applyThemeAndRefresh(t)
        clipboardPanel?.applyTheme(t)
        textEditPanel?.applyTheme(t)
        updateKeyboardPaddingAndHeight()
    }

    fun updateKeyboardPaddingAndHeight() {
        val isLandscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val kb = AppPrefs.getInstance().keyboard
        val sideDp = if (isLandscape) kb.keyboardSidePaddingLandscape.getValue() else kb.keyboardSidePadding.getValue()
        val bottomDp = if (isLandscape) kb.keyboardBottomPaddingLandscape.getValue() else kb.keyboardBottomPadding.getValue()
        setPadding(
            dp(sideDp) + systemNavLeftPx,
            0,
            dp(sideDp) + systemNavRightPx,
            dp(bottomDp) + systemNavBarBottomPx
        )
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
        if (!sensitiveField && keyboardView.layoutKind != KeyboardCanvasView.LayoutKind.ENGLISH &&
            keyboardView.layoutKind != KeyboardCanvasView.LayoutKind.NUMBER
        ) {
            setActiveLayout(lastChineseLayout)
        }
        syncEngineConfig()
        topBar.updateOpenCcMode(prefs.engine.resolveOpenCcMode())
        updateKeyboardPaddingAndHeight()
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
        enterActionLabel: String,
        surroundingBefore: String
    ) {
        sensitiveField = isSensitive
        passwordField = isPassword
        textEditPanel?.resetSelectionState()
        keyboardView.setEnterLabel(enterActionLabel)
        showPanel(ActivePanel.KEYBOARD)
        val targetLayout = when {
            preferNumber -> KeyboardCanvasView.LayoutKind.NUMBER
            preferEnglish -> KeyboardCanvasView.LayoutKind.ENGLISH
            else -> lastChineseLayout
        }
        setActiveLayout(targetLayout)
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

    private fun showPanel(panel: ActivePanel, title: String? = null) {
        if (activePanel == ActivePanel.VOICE && panel != ActivePanel.VOICE) {
            cancelVoiceIfRunning()
        }
        activePanel = panel
        bodySlot.removeAllViews()
        val lp = FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        when (panel) {
            ActivePanel.KEYBOARD -> {
                bodySlot.addView(keyboardView, lp)
                topBar.clearPanelTitle(lastSnapshot.candidates.isNotEmpty())
                topBar.showCandidates(lastSnapshot.candidates, expanded = false)
            }
            ActivePanel.EXPANDED_CANDIDATES -> {
                val p = expandedPanel ?: ExpandedCandidatePanelView(context).also { ep ->
                    ep.applyTheme(theme, resolveTypeface())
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
                        override fun onClose() {
                            showPanel(ActivePanel.KEYBOARD)
                        }
                    }
                    expandedPanel = ep
                }
                val snap = NonaEngineManager.refreshSnapshot(maxCands = 120)
                lastSnapshot = snap
                p.update(snap.candidates, snap.t9Options)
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
                val p = clipboardPanel ?: ClipboardPanelView(context, scope) { text ->
                    commitTextDirect(text)
                    if (AppPrefs.getInstance().clipboard.clipboardReturnAfterPaste.getValue()) {
                        showPanel(ActivePanel.KEYBOARD)
                    }
                }.also { clipboardPanel = it }
                p.applyTheme(theme)
                p.refresh()
                bodySlot.addView(p, lp)
                topBar.showPanelTitle(title ?: "剪贴板与常用语")
            }
            ActivePanel.SYMBOLS -> {
                val p = symbolPanel ?: SymbolPickerPanelView(
                    context = context,
                    onCommitSymbol = { sym ->
                        commitTextDirect(sym, checkPairedCursor = true)
                        if (AppPrefs.getInstance().symbols.symbolReturnAfterCommit.getValue()) {
                            showPanel(ActivePanel.KEYBOARD)
                        }
                    },
                    onBackspace = { service.sendBackspaceKey() },
                    onClose = { showPanel(ActivePanel.KEYBOARD) },
                    onModeChanged = { isEmoji ->
                        topBar.showPanelTitle(if (isEmoji) "表情" else "符号")
                    }
                ).also { symbolPanel = it }
                p.openMode(emoji = (title == "表情"), t = theme)
                bodySlot.addView(p, lp)
                topBar.showPanelTitle(title ?: "符号")
            }
            ActivePanel.TEXT_EDIT -> {
                val p = textEditPanel ?: TextEditingPanelView(context) { act ->
                    service.handleTextEditAction(act)
                }.also { textEditPanel = it }
                p.applyTheme(theme)
                bodySlot.addView(p, lp)
                topBar.showPanelTitle(title ?: "文本编辑")
            }
            ActivePanel.VOICE -> {
                val ui = VoiceInputUi(context, theme)
                voiceUi = ui
                bodySlot.addView(ui.root, lp)
                topBar.showPanelTitle(title ?: "离线语音输入")
                startVoiceInput(ui)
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
                expandedPanel?.update(snap.candidates, snap.t9Options)
                topBar.showCandidates(snap.candidates, expanded = true)
            }
        } else if (activePanel == ActivePanel.KEYBOARD) {
            topBar.showCandidates(snap.candidates, expanded = false)
        }
    }

    private fun handleForgetCandidate(engineIndex: Int, candidate: EngineCandidate) {
        if (candidate.display.isNotEmpty()) {
            val maxC = if (activePanel == ActivePanel.EXPANDED_CANDIDATES) 120 else 48
            val snap = NonaEngineManager.forgetCandidate(engineIndex, maxCands = maxC)
            Toast.makeText(context, "已遗忘「${candidate.display}」", Toast.LENGTH_SHORT).show()
            renderSnapshot(snap)
        }
    }

    private fun handleSelectCandidate(index: Int) {
        val snap = NonaEngineManager.selectCandidate(index, maxCands = 48)
        renderSnapshot(snap)
        if (!snap.composing && activePanel == ActivePanel.EXPANDED_CANDIDATES) {
            showPanel(ActivePanel.KEYBOARD)
        }
    }

    private fun commitTextDirect(text: String, checkPairedCursor: Boolean = false) {
        if (lastSnapshot.composing) {
            val rawSnap = NonaEngineManager.selectCandidate(0)
            renderSnapshot(rawSnap)
        }
        service.commitText(text)
        if (checkPairedCursor && text in PAIRED_BRACKETS) {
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
                        ToolbarItem.Builtin.Redo -> service.sendCtrlKey(android.view.KeyEvent.KEYCODE_Y)
                        ToolbarItem.Builtin.TextEditing -> showPanel(ActivePanel.TEXT_EDIT, "文本编辑")
                        ToolbarItem.Builtin.Clipboard -> showPanel(ActivePanel.CLIPBOARD, "剪贴板与常用语")
                        ToolbarItem.Builtin.Emoji -> showPanel(ActivePanel.SYMBOLS, "表情")
                        ToolbarItem.Builtin.StatusArea -> showPanel(ActivePanel.QUICK_SETTINGS, "快捷设置")
                        ToolbarItem.Builtin.HideKeyboard -> service.requestHideSelf(0)
                        ToolbarItem.Builtin.SwitchInputMethod -> InputMethodUtil.showPicker()
                        ToolbarItem.Builtin.VoiceInput -> triggerVoiceEntry()
                    }
                }
            }

            override fun onClipboardSuggestionClick(text: String) {
                commitTextDirect(text)
            }

            override fun onToggleExpandCandidates() {
                if (activePanel == ActivePanel.EXPANDED_CANDIDATES) {
                    showPanel(ActivePanel.KEYBOARD)
                } else {
                    showPanel(ActivePanel.EXPANDED_CANDIDATES)
                }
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
        }

        keyboardView.listener = object : KeyboardCanvasView.Listener {
            override fun onT9Digit(digit: Char) {
                renderSnapshot(NonaEngineManager.pushChar(digit))
            }

            override fun onAlphaChar(ch: Char) {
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
                if (fromLongPressPopup && lastSnapshot.composing) {
                    val behavior = AppPrefs.getInstance().keyboard.t9LongPressComposingBehavior.getValue()
                    if (behavior == T9LongPressComposingBehavior.ClearAndCommit) {
                        renderSnapshot(NonaEngineManager.reset())
                    } else {
                        renderSnapshot(NonaEngineManager.selectCandidate(0))
                    }
                } else if (lastSnapshot.composing) {
                    renderSnapshot(NonaEngineManager.selectCandidate(0))
                }
                service.commitText(text)
                clearStalePredictions()
            }

            override fun onBackspace() {
                if (lastSnapshot.composing) {
                    renderSnapshot(NonaEngineManager.backspace())
                } else {
                    service.sendBackspaceKey()
                    clearStalePredictions()
                }
            }

            override fun onBackspaceSwipeLeft() {
                if (lastSnapshot.composing) {
                    renderSnapshot(NonaEngineManager.reset())
                } else {
                    service.sendBackspaceKey()
                    clearStalePredictions()
                }
            }

            override fun onEnter() {
                if (lastSnapshot.composing) {
                    renderSnapshot(NonaEngineManager.commitRawInput())
                } else {
                    service.sendEnterKey()
                    clearStalePredictions()
                }
            }

            override fun onSpace() {
                if (lastSnapshot.composing && lastSnapshot.candidates.isNotEmpty()) {
                    handleSelectCandidate(0)
                    if (keyboardView.layoutKind == KeyboardCanvasView.LayoutKind.ENGLISH) {
                        service.commitText(" ")
                    }
                } else {
                    service.commitText(" ")
                    clearStalePredictions()
                }
            }

            override fun onSpaceLongPress() {
                when (AppPrefs.getInstance().keyboard.spaceKeyLongPressBehavior.getValue()) {
                    SpaceLongPressBehavior.VoiceInput -> triggerVoiceEntry()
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
                }
                if (keyboardView.layoutKind == KeyboardCanvasView.LayoutKind.NUMBER) {
                    setActiveLayout(lastNonNumberLayout)
                } else {
                    setActiveLayout(KeyboardCanvasView.LayoutKind.NUMBER)
                }
            }

            override fun onToggleLang() {
                if (lastSnapshot.composing) {
                    renderSnapshot(NonaEngineManager.commitRawInput())
                }
                if (keyboardView.layoutKind == KeyboardCanvasView.LayoutKind.ENGLISH) {
                    setActiveLayout(lastChineseLayout)
                } else {
                    setActiveLayout(KeyboardCanvasView.LayoutKind.ENGLISH)
                }
            }

            override fun onOpenSymbolPicker() {
                showPanel(ActivePanel.SYMBOLS, "符号")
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
            QuickSettingsPanelView.ActionId.VOICE -> triggerVoiceEntry()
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
            QuickSettingsPanelView.ActionId.NUMBER_PAD -> {
                setActiveLayout(KeyboardCanvasView.LayoutKind.NUMBER)
                showPanel(ActivePanel.KEYBOARD)
            }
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

    private fun triggerVoiceEntry() {
        val engine = AppPrefs.getInstance().keyboard.voiceInputEngine.getValue()
        if (engine == VoiceInputEngine.SystemVoiceIme || !BuildConfig.VOICE_FEATURE_ENABLED) {
            if (!BuildConfig.VOICE_FEATURE_ENABLED) {
                Toast.makeText(context, R.string.voice_lite_unavailable, Toast.LENGTH_SHORT).show()
            } else {
                InputMethodUtil.showPicker()
            }
            return
        }
        if (!LocalVoiceEngine.hasRecordPermission(context)) {
            context.startActivity(
                Intent(context, VoicePermissionActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
            return
        }
        showPanel(ActivePanel.VOICE, "离线语音输入")
    }

    private fun startVoiceInput(ui: VoiceInputUi) {
        ui.setHoldMode(holding = false)
        ui.setNormalPreviewStyle()
        ui.setLivePreviewText("")
        ui.cancelButton.setOnClickListener {
            cancelVoiceIfRunning()
            showPanel(ActivePanel.KEYBOARD)
        }
        ui.backKeyboardButton.setOnClickListener {
            cancelVoiceIfRunning()
            showPanel(ActivePanel.KEYBOARD)
        }
        ui.fallbackSystemButton.setOnClickListener {
            cancelVoiceIfRunning()
            InputMethodUtil.showPicker()
        }
        ui.doneButton.setOnClickListener {
            val sid = voiceSessionId
            if (sid > 0L) {
                scope.launch {
                    val res = LocalVoiceEngine.finishSession(sid)
                    voiceSessionId = -1L
                    if (res != null && res.finalText.isNotBlank()) {
                        commitTextDirect(res.finalText)
                    }
                    showPanel(ActivePanel.KEYBOARD)
                }
            } else {
                showPanel(ActivePanel.KEYBOARD)
            }
        }

        scope.launch {
            val inv = withContext(Dispatchers.IO) { LocalVoiceEngine.inspectModels(context) }
            val refine = AppPrefs.getInstance().keyboard.voiceTwoPassRefine.getValue()
            val runMode = LocalVoiceEngine.resolveRunMode(inv, refine)
            if (runMode == org.fcitx.fcitx5.android.input.voice.VoiceRunMode.Unavailable) {
                ui.setMissingModelState(inv.primaryRoot.absolutePath)
                return@launch
            }
            val hotwords = if (AppPrefs.getInstance().keyboard.voiceHotwordsEnabled.getValue()) {
                NonaEngineManager.exportVoiceHotwords(200)
            } else {
                emptyList()
            }
            voiceSessionId = LocalVoiceEngine.startSession(
                context = context,
                enableRefinePass = refine,
                preInspectedInventory = inv,
                hotwordPhrases = hotwords,
                onStage = { stage ->
                    post {
                        ui.waveform.setAnimating(stage == VoiceEngineStage.Listening)
                        ui.statusText.text = when (stage) {
                            VoiceEngineStage.LoadingModel -> "加载离线语音模型…"
                            VoiceEngineStage.Listening -> "正在聆听…"
                            VoiceEngineStage.Refining -> "正在精修识别结果…"
                            VoiceEngineStage.Error -> "语音识别出错"
                            VoiceEngineStage.Idle -> ""
                        }
                    }
                },
                onPartial = { text -> post { ui.setLivePreviewText(text) } },
                onLevel = { lvl -> post { ui.waveform.updateLevel(lvl) } },
                onError = { msg -> post { ui.statusText.text = msg } },
                onMaxDuration = {
                    post { ui.doneButton.performClick() }
                }
            )
        }
    }

    private fun cancelVoiceIfRunning() {
        val sid = voiceSessionId
        if (sid > 0L) {
            voiceSessionId = -1L
            LocalVoiceEngine.cancelSession(sid)
        }
        voiceUi = null
    }

    companion object {
        private val PAIRED_BRACKETS = setOf(
            "（）", "“”", "【】", "《》", "「」", "()", "[]", "{}", "\"\"", "''"
        )
    }
}
