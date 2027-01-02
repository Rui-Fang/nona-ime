package online.rayf.nonaime.input

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.InlineSuggestionsResponse
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.core.os.UserManagerCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.rayf.nonaime.R
import online.rayf.nonaime.data.LocalDiagLogger
import online.rayf.nonaime.data.elapsedMs
import online.rayf.nonaime.data.InputFeedbacks
import online.rayf.nonaime.data.RecentlyUsed
import online.rayf.nonaime.data.clipboard.ClipboardManager
import online.rayf.nonaime.data.prefs.NonaPrefs
import online.rayf.nonaime.data.theme.FontManager
import online.rayf.nonaime.data.theme.Theme
import online.rayf.nonaime.data.theme.ThemeManager
import online.rayf.nonaime.data.prefs.NavbarBackground
import online.rayf.nonaime.engine.AdaptiveRescoreCadence
import online.rayf.nonaime.engine.EngineCandidate
import online.rayf.nonaime.engine.EngineSnapshot
import online.rayf.nonaime.engine.NonaEngineManager
import online.rayf.nonaime.engine.NonaInputMode
import online.rayf.nonaime.engine.ShuangpinSchemeOption
import online.rayf.nonaime.engine.T9SyllableOption
import online.rayf.nonaime.input.bar.ToolbarItem
import online.rayf.nonaime.input.candidates.OfflineEmojiCatalog
import online.rayf.nonaime.input.canvas.CandidateStripView
import online.rayf.nonaime.input.canvas.ClipboardPanelView
import online.rayf.nonaime.input.canvas.ExpandedCandidatePanelView
import online.rayf.nonaime.input.canvas.InputTopBarView
import online.rayf.nonaime.input.canvas.KeyboardCanvasView
import online.rayf.nonaime.input.canvas.PreeditBarView
import online.rayf.nonaime.input.canvas.QuickSettingsPanelView
import online.rayf.nonaime.input.canvas.SymbolPickerPanelView
import online.rayf.nonaime.input.canvas.TextEditingPanelView
import online.rayf.nonaime.input.keyboard.ChineseLayoutMode
import online.rayf.nonaime.input.keyboard.PairedSymbols
import online.rayf.nonaime.input.keyboard.SpaceLongPressBehavior
import online.rayf.nonaime.input.keyboard.T9LongPressComposingBehavior
import online.rayf.nonaime.input.keyboard.TouchDriftStore
import online.rayf.nonaime.input.popup.EmojiModifier
import online.rayf.nonaime.input.voice.LocalVoiceEngine
import online.rayf.nonaime.input.voice.VoiceEngineStage
import online.rayf.nonaime.input.voice.VoiceInputEngine
import online.rayf.nonaime.input.voice.VoicePermissionActivity
import online.rayf.nonaime.ui.main.MainActivity
import online.rayf.nonaime.utils.DeviceUtil
import online.rayf.nonaime.utils.InputMethodUtil
import online.rayf.nonaime.utils.navbarFrameHeight
import online.rayf.nonaime.utils.dp
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max

/**
 * Root IME View with explicit typed wiring (zero DI framework) and minimal view count (<= 14 in typing mode).
 */
class InputView(
    context: Context,
    private val service: NonaInputMethodService,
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
    private var inputStartMs = 0L
    private var initialGapSec = 0.0
    private var lastKeyMs = 0L
    private var keyIndex = 0
    private var inputLength = 0
    private var replayRaw = ""
    private var undoEligible = false
    private var lastCommit: Pair<String, String>? = null
    private var replayBlocked = true
    private val sensitive get() = replayBlocked || sensitiveField || passwordField
    private var panelWarmupScheduled = false
    private var earlyKeys: MutableList<() -> Unit>? = null

    private var lastShiftTapTimeMs: Long = 0L
    private var lastQuickSettingsToggleMs: Long = 0L
    private var lastEditorPackage: String? = null
    private var lastEditorFieldId: Int = 0

    // English mode smart UX state (double-space period + autocorrect revert)
    private var lastEnglishSpaceTimeMs: Long = 0L
    private var lastEnglishSpaceEligible: Boolean = false
    private var lastDoubleSpaceRevertPending: Boolean = false
    private var lastAutoCorrectRaw: String? = null
    private var lastAutoCorrectCommitted: String? = null

    // Offline Emoji search mode (active in top bar while main keyboard remains usable)
    private var emojiSearchActive: Boolean = false
    private var emojiSearchRawEnglish: String = ""
    private var emojiSearchLastResults: List<String> = emptyList()
    private val recentEmojiStore by lazy { runCatching { RecentlyUsed("Emoji", 42) }.getOrNull() }

    // Inline Gboard-style voice dictation state (keyboard stays visible; live text streams via setComposingText)
    private var activeTouchPointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var lastTouchY: Float = 0f
    private var isPointerDown: Boolean = false
    private var voiceActive: Boolean = false
    private var voiceSessionId: Long = -1L
    private var voiceHoldActive: Boolean = false
    private var voiceHoldPointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var voiceHoldStartY: Float = 0f
    private var voiceInCancelZone: Boolean = false
    private var voiceHasSpeech: Boolean = false
    private var voiceComposingWritten: Boolean = false
    private var voicePendingFinishAfterLoad: Boolean = false
    private var voiceFinishing: Boolean = false
    private var voiceCurrentStage: VoiceEngineStage = VoiceEngineStage.Idle
    private var voiceListenStartMs: Long = 0L
    private var voiceUiGeneration: Long = 0L
    private var fullCandidatesLoadedRevision: Long = -1L
    private var rescoreRequestedRevision: Long = -1L
    private var candidateMenuOpen = false
    private var pendingRescoreRunnable: Runnable? = null
    private val rescoreCadence = AdaptiveRescoreCadence()
    private var hasPendingCommitLearning: Boolean = false
    private var localTail = ""
    private var surroundingContextDirty = true
    private var voiceLoadJob: Job? = null
    private var voiceTimerJob: Job? = null
    private var voiceFinishJob: Job? = null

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

    override fun onDetachedFromWindow() {
        cancelPendingNeuralRescore()
        cancelVoiceIfRunning()
        exitEmojiSearchMode(resetEngine = false)
        topBar.clearGlideDeletePreview()
        topBar.clearUndoDeleteChip()
        topBar.clearInlineSuggestions()
        topBar.clearClipboardSuggestion()
        super.onDetachedFromWindow()
    }

    private fun applyWindowInsets(insets: WindowInsetsCompat) {
        val ignore = NonaPrefs.getInstance().advanced.ignoreSystemWindowInsets.getValue()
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
                ThemeManager.prefs.navbarBackground.getValue() == NavbarBackground.Full
            val rawBottom = if (needsBottomInset) maxOf(nav.bottom, mand.bottom) else 0
            val isSideNav = nav.left > 0 || nav.right > 0
            navBottom = if (rawBottom > 0) {
                rawBottom
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM &&
                DeviceUtil.isVivoOriginOS && !isSideNav
            ) {
                // OriginOS edge-to-edge fallback when fitSides omits BOTTOM in portrait/bottom-nav mode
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
        val fontSp = NonaPrefs.getInstance().keyboard.candidateFontSize.getValue().toFloat()
        val fontPx = fontSp * resources.displayMetrics.scaledDensity
        return max(dp(44), ceil(fontPx + dp(22)).toInt())
    }

    private fun computeKeyboardHeightPx(): Int {
        val dm = resources.displayMetrics
        val isLandscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val pct = if (isLandscape) {
            NonaPrefs.getInstance().keyboard.keyboardHeightPercentLandscape.getValue()
        } else {
            NonaPrefs.getInstance().keyboard.keyboardHeightPercent.getValue()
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
        topBar.updateOpenCcMode(NonaPrefs.getInstance().engine.resolveOpenCcMode())
        keyboardView.applyTheme(t, tf)
        expandedPanel?.applyTheme(t, tf)
        if (activePanel == ActivePanel.QUICK_SETTINGS) {
            quickSettingsPanel?.applyThemeAndRefresh(t)
        }
        clipboardPanel?.applyTheme(t)
        symbolPanel?.applyTheme(t)
        textEditPanel?.applyTheme(t)
        updateKeyboardPaddingAndHeight()
    }

    fun updateKeyboardPaddingAndHeight() {
        val isLandscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val kb = NonaPrefs.getInstance().keyboard
        val sideDp = if (isLandscape) kb.keyboardSidePaddingLandscape.getValue() else kb.keyboardSidePadding.getValue()
        val bottomDp = if (isLandscape) kb.keyboardBottomPaddingLandscape.getValue() else kb.keyboardBottomPadding.getValue()
        val leftPad = dp(sideDp) + systemNavLeftPx
        val rightPad = dp(sideDp) + systemNavRightPx
        val bottomPad = dp(bottomDp) + systemNavBarBottomPx
        var layoutChanged = false
        if (preeditBar.paddingLeft != leftPad || preeditBar.paddingRight != rightPad) {
            preeditBar.setPadding(leftPad, 0, rightPad, 0)
            layoutChanged = true
        }
        if (keyboardContainer.paddingLeft != leftPad ||
            keyboardContainer.paddingRight != rightPad ||
            keyboardContainer.paddingBottom != bottomPad
        ) {
            keyboardContainer.setPadding(leftPad, 0, rightPad, bottomPad)
            layoutChanged = true
        }
        val topBarH = computeTopBarHeightPx()
        val topLp = topBar.layoutParams as LayoutParams
        if (topLp.height != topBarH) {
            topLp.height = topBarH
            topBar.layoutParams = topLp
            layoutChanged = true
        }
        val targetH = computeKeyboardHeightPx()
        val lp = bodySlot.layoutParams as LayoutParams
        if (lp.height != targetH) {
            lp.height = targetH
            bodySlot.layoutParams = lp
            layoutChanged = true
        }
        if (layoutChanged) {
            requestLayout()
        }
    }

    fun onEngineSettingChanged() {
        val prefs = NonaPrefs.getInstance()
        syncEngineConfig()
        topBar.updateOpenCcMode(prefs.engine.resolveOpenCcMode())
        if (activePanel == ActivePanel.QUICK_SETTINGS) {
            quickSettingsPanel?.rebuildGrid()
        }
        if (lastSnapshot.composing || lastSnapshot.candidates.isNotEmpty()) {
            val maxC = if (activePanel == ActivePanel.EXPANDED_CANDIDATES) {
                NonaEngineManager.UNLIMITED_CANDS
            } else {
                NonaEngineManager.DEFAULT_STRIP_CANDS
            }
            renderSnapshot(NonaEngineManager.refreshSnapshot(maxCands = maxC))
        }
    }

    fun onCandidateAppearanceChanged() {
        topBar.candidateStrip.refreshFirstCandidateStyle()
        expandedPanel?.refreshFirstCandidateStyle()
    }

    fun syncLayoutFromPrefs() {
        val prefs = NonaPrefs.getInstance()
        val shuangpinEnabled = prefs.engine.enableShuangpin.getValue()
        var zhMode = prefs.keyboard.chineseLayoutMode.getValue()
        if (!shuangpinEnabled && zhMode == ChineseLayoutMode.Shuangpin) {
            zhMode = ChineseLayoutMode.T9
            prefs.keyboard.chineseLayoutMode.setValue(zhMode)
        }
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
        quickSettingsPanel?.rebuildGrid()
        updateKeyboardPaddingAndHeight()
        if (prevLayout != keyboardView.layoutKind || lastSnapshot.composing || lastSnapshot.candidates.isNotEmpty()) {
            val maxC = if (activePanel == ActivePanel.EXPANDED_CANDIDATES) 120 else 48
            renderSnapshot(NonaEngineManager.refreshSnapshot(maxCands = maxC))
        }
    }

    fun syncEngineConfig() {
        val prefs = NonaPrefs.getInstance()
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
            enableLearning = !sensitiveField && prefs.engine.enableLearning.getValue(),
            enableNeuralRescore = !sensitiveField && prefs.engine.enableNeuralRescore.getValue()
        )
        keyboardView.refreshInteractionSettings()
    }

    fun refreshClipboardPrefState() {
        val clipPrefs = NonaPrefs.getInstance().clipboard
        if (passwordField || !clipPrefs.clipboardSuggestion.getValue()) {
            topBar.clearClipboardSuggestion()
        } else {
            val lastClip = ClipboardManager.lastEntry
            if (lastClip != null && lastClip.text.isNotBlank() && !lastSnapshot.composing) {
                val timeout = clipPrefs.clipboardItemTimeout.getValue()
                val ageMs = System.currentTimeMillis() - lastClip.timestamp
                if (timeout <= 0 || ageMs < timeout * 1000L) {
                    val mask = clipPrefs.clipboardMaskSensitive.getValue()
                    val disp = if (lastClip.sensitive && mask) "••••••••" else lastClip.text
                    val remSec = if (timeout > 0) ((timeout * 1000L - ageMs) / 1000L).toInt().coerceAtLeast(1) else 0
                    topBar.showClipboardSuggestion(lastClip.text, disp, remSec)
                } else {
                    ClipboardManager.clearLastEntry()
                    topBar.clearClipboardSuggestion()
                }
            }
        }
        if (activePanel == ActivePanel.CLIPBOARD) {
            clipboardPanel?.refresh()
        }
    }

    fun onStartInput(
        startMs: Long,
        idleGapSec: Double,
        isSensitive: Boolean,
        isPassword: Boolean,
        preferEnglish: Boolean,
        preferNumber: Boolean,
        restarting: Boolean = false,
        enterActionLabel: String,
        surroundingBefore: String,
        editorPackage: String? = null,
        editorFieldId: Int = 0
    ) {
        val nowMs = SystemClock.uptimeMillis()
        val sameEditor = editorPackage == lastEditorPackage && editorFieldId == lastEditorFieldId
        val preserveQuickSettings = activePanel == ActivePanel.QUICK_SETTINGS &&
            !preferNumber && !preferEnglish &&
            (restarting || (sameEditor && (nowMs - lastQuickSettingsToggleMs) in 0L..1500L))
        lastEditorPackage = editorPackage
        lastEditorFieldId = editorFieldId

        inputStartMs = startMs
        initialGapSec = idleGapSec
        lastKeyMs = 0L
        replayBlocked = false
        replayRaw = ""
        clearUndoTrace()
        sensitiveField = isSensitive
        passwordField = isPassword
        clearEnglishTransientStates()
        topBar.clearUndoDeleteChip()
        topBar.clearGlideDeletePreview()
        if (!restarting) {
            exitEmojiSearchMode(resetEngine = false)
        }
        confirmPendingCommitLearning()
        surroundingContextDirty = true
        localTail = ""
        TouchDriftStore.ensureLoadedAsync(context)
        keyboardView.touchLearningEnabled = !isSensitive && !isPassword
        keyboardView.suppressKeyPopupPreview = isPassword
        keyboardView.discardTouchSupervisionSession()
        rescoreCadence.resetBurst()
        if (isPassword && voiceActive) {
            cancelVoiceIfRunning()
        }
        textEditPanel?.resetSelectionState()
        keyboardView.setEnterLabel(enterActionLabel)
        expandedPanel?.setEnterLabel(enterActionLabel)
        // Suppress clipboard suggestion only in password fields; never wipe ClipboardManager.lastEntry on URI/search bars
        if (isPassword) {
            topBar.clearClipboardSuggestion()
        } else if (NonaPrefs.getInstance().clipboard.clipboardSuggestion.getValue()) {
            val lastClip = ClipboardManager.lastEntry
            if (lastClip != null && lastClip.text.isNotBlank()) {
                val timeout = NonaPrefs.getInstance().clipboard.clipboardItemTimeout.getValue()
                val ageMs = System.currentTimeMillis() - lastClip.timestamp
                if (timeout <= 0 || ageMs < timeout * 1000L) {
                    val mask = NonaPrefs.getInstance().clipboard.clipboardMaskSensitive.getValue()
                    val disp = if (lastClip.sensitive && mask) "••••••••" else lastClip.text
                    val remSec = if (timeout > 0) ((timeout * 1000L - ageMs) / 1000L).toInt().coerceAtLeast(1) else 0
                    topBar.showClipboardSuggestion(lastClip.text, disp, remSec)
                } else {
                    ClipboardManager.clearLastEntry()
                    topBar.clearClipboardSuggestion()
                }
            }
        } else {
            topBar.clearClipboardSuggestion()
        }
        val resetOnFocus = NonaPrefs.getInstance().keyboard.focusChangeResetKeyboard.getValue()
        if (preserveQuickSettings) {
            syncEngineConfig()
        } else if (!restarting && resetOnFocus) {
            showPanel(ActivePanel.KEYBOARD)
            val targetLayout = when {
                preferNumber -> KeyboardCanvasView.LayoutKind.NUMBER
                preferEnglish -> KeyboardCanvasView.LayoutKind.ENGLISH
                else -> lastChineseLayout
            }
            setActiveLayout(targetLayout)
        } else {
            if (!restarting && activePanel == ActivePanel.EXPANDED_CANDIDATES) {
                showPanel(ActivePanel.KEYBOARD)
            }
            if (preferNumber) {
                setActiveLayout(KeyboardCanvasView.LayoutKind.NUMBER)
            } else if (preferEnglish) {
                setActiveLayout(KeyboardCanvasView.LayoutKind.ENGLISH)
            } else {
                syncEngineConfig()
            }
        }
        val snap = NonaEngineManager.reset()
        // The service has just read the new editor's context for onStartInputView.
        setLocalTail(surroundingBefore)
        renderSnapshot(snap)
        maybeApplyEnglishAutoCaps()
        if (!preserveQuickSettings) {
            ViewCompat.requestApplyInsets(this)
        }
        // On a process cold start, preserve key order without waiting on native creation.
        earlyKeys = null
        if (!NonaEngineManager.isReady) {
            val pending = mutableListOf<() -> Unit>()
            earlyKeys = pending
            scope.launch {
                val ready = withContext(Dispatchers.IO) {
                    NonaEngineManager.ensureInitialized(context.applicationContext)
                }
                if (earlyKeys !== pending) return@launch
                earlyKeys = null
                if (ready) pending.forEach { it() }
            }
        }
        if (expandedPanel == null && !panelWarmupScheduled) {
            panelWarmupScheduled = true
            postOnAnimation {
                Looper.myQueue().addIdleHandler {
                    panelWarmupScheduled = false
                    if (isAttachedToWindow && expandedPanel == null) ensureExpandedPanel()
                    false
                }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    fun onInlineSuggestionsResponse(response: InlineSuggestionsResponse): Boolean {
        return InlineAutofillHelper.inflateResponse(context, response) { views ->
            topBar.showInlineSuggestions(views)
        }
    }

    fun clearInlineSuggestions() {
        topBar.clearInlineSuggestions()
    }

    fun onFinishInput() {
        earlyKeys = null
        replayBlocked = true
        replayRaw = ""
        clearUndoTrace()
        clearEnglishTransientStates()
        exitEmojiSearchMode(resetEngine = false)
        topBar.clearGlideDeletePreview()
        topBar.clearUndoDeleteChip()
        topBar.clearInlineSuggestions()
        confirmPendingCommitLearning()
        localTail = ""
        surroundingContextDirty = true
        cancelPendingNeuralRescore()
        rescoreCadence.resetBurst()
        keyboardView.discardTouchSupervisionSession()
        TouchDriftStore.flushAsync(context)
        cancelVoiceIfRunning()
        topBar.clearClipboardSuggestion()
        textEditPanel?.resetSelectionState()
        NonaEngineManager.setSurroundingContext("")
        showPanel(ActivePanel.KEYBOARD)
        val snap = NonaEngineManager.reset()
        renderSnapshot(snap)
    }

    private fun confirmPendingCommitLearning() {
        clearUndoTrace()
        if (hasPendingCommitLearning) {
            hasPendingCommitLearning = false
            NonaEngineManager.resolvePendingLearning(confirm = true)
            keyboardView.confirmPendingTouchSupervision()
        }
    }

    private fun cancelPendingCommitLearning() {
        clearUndoTrace()
        if (hasPendingCommitLearning) {
            hasPendingCommitLearning = false
            NonaEngineManager.resolvePendingLearning(confirm = false)
            keyboardView.cancelPendingTouchSupervision()
        }
    }

    private fun setLocalTail(text: String) {
        localTail = if (sensitiveField || passwordField) "" else SurroundingContextExtractor.committedTail(text)
        surroundingContextDirty = false
        NonaEngineManager.setSurroundingContext(localTail)
    }

    private fun refreshSurroundingContextIfNeeded() {
        if (!surroundingContextDirty) return
        setLocalTail(if (sensitiveField || passwordField) "" else service.readSurroundingContextBeforeCursor())
    }

    private fun appendToLocalTail(text: String, updateEngine: Boolean = false) {
        if (surroundingContextDirty || sensitiveField || passwordField) return
        localTail = SurroundingContextExtractor.committedTail(localTail, text)
        // Candidate commits have already updated the engine's context.
        if (updateEngine) NonaEngineManager.setSurroundingContext(localTail)
    }

    fun onExternalCursorJump(fromOwnCommit: Boolean = false) {
        if (voiceActive) {
            if (!fromOwnCommit && !voiceHoldActive && !voiceFinishing) {
                finalizeVoiceImmediatelyForTyping()
            }
            return
        }
        if (fromOwnCommit) return
        clearUndoTrace()
        clearEnglishTransientStates()
        surroundingContextDirty = true
        if (lastSnapshot.composing || lastSnapshot.candidates.isNotEmpty()) {
            NonaEngineManager.setSurroundingContext("")
            renderSnapshot(NonaEngineManager.reset())
            if (activePanel == ActivePanel.EXPANDED_CANDIDATES) {
                showPanel(ActivePanel.KEYBOARD)
            }
        }
    }

    private fun clearStalePredictions() {
        if (!lastSnapshot.composing && lastSnapshot.candidates.isNotEmpty()) {
            renderSnapshot(NonaEngineManager.reset())
        }
    }

    fun canHandleBackKey(): Boolean =
        voiceActive || emojiSearchActive || activePanel != ActivePanel.KEYBOARD || lastSnapshot.composing

    fun handleBackKey(): Boolean {
        if (voiceActive) {
            cancelVoiceIfRunning()
            return true
        }
        if (emojiSearchActive) {
            exitEmojiSearchMode(resetEngine = true)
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

    private fun currentRawQuery(snap: EngineSnapshot): String =
        snap.preeditSpans.joinToString("") { it.text }

    private fun clearEnglishTransientStates() {
        lastEnglishSpaceEligible = false
        lastDoubleSpaceRevertPending = false
        lastAutoCorrectRaw = null
        lastAutoCorrectCommitted = null
    }

    private fun maybeApplyEnglishAutoCaps() {
        if (keyboardView.layoutKind != KeyboardCanvasView.LayoutKind.ENGLISH) return
        if (passwordField || emojiSearchActive) return
        if (!NonaPrefs.getInstance().engine.enableEnglishAutoCaps.getValue()) return
        if (keyboardView.shiftState != KeyboardCanvasView.ShiftState.LOWER) return
        if (service.shouldAutoCapitalizeEnglish()) {
            keyboardView.setLayout(
                KeyboardCanvasView.LayoutKind.ENGLISH,
                KeyboardCanvasView.ShiftState.UPPER
            )
        }
    }

    private fun shouldHighlightTopCandidate(snap: EngineSnapshot): Boolean {
        if (!snap.composing) return false
        if (keyboardView.layoutKind == KeyboardCanvasView.LayoutKind.ENGLISH &&
            !NonaPrefs.getInstance().engine.enableEnglishAutoCorrect.getValue()
        ) {
            val raw = currentRawQuery(snap)
            val top = snap.candidates.firstOrNull()?.display
            if (top != null && top != raw) return false
        }
        return true
    }

    private fun maybeSmartPunctuation(text: String): String {
        if (text != "。" && text != "：") return text
        val isChinese = keyboardView.layoutKind == KeyboardCanvasView.LayoutKind.T9_ZH ||
            keyboardView.layoutKind == KeyboardCanvasView.LayoutKind.QWERTY_ZH ||
            keyboardView.layoutKind == KeyboardCanvasView.LayoutKind.SHUANGPIN_ZH
        if (!isChinese) return text
        val enabled = NonaPrefs.getInstance().engine.enableSmartPunctuation.getValue()
        if (!enabled) return text
        val previous = if (surroundingContextDirty) service.peekCharBeforeCursor() else localTail.lastOrNull()
        return SmartPunctuation.transform(text, previous, true)
    }

    private fun enterEmojiSearchMode() {
        if (voiceActive) cancelVoiceIfRunning()
        emojiSearchRawEnglish = ""
        emojiSearchActive = true
        if (activePanel != ActivePanel.KEYBOARD) {
            showPanel(ActivePanel.KEYBOARD)
        }
        val snap = NonaEngineManager.reset()
        lastSnapshot = snap
        preeditBar.updateSpans(emptyList())
        keyboardView.setEngineState(composing = false, locks = false, options = emptyList())
        updateEmojiSearchResults()
    }

    private fun exitEmojiSearchMode(resetEngine: Boolean) {
        if (!emojiSearchActive) return
        emojiSearchActive = false
        emojiSearchRawEnglish = ""
        emojiSearchLastResults = emptyList()
        if (resetEngine) {
            val snap = NonaEngineManager.reset()
            lastSnapshot = snap
            preeditBar.updateSpans(emptyList())
            keyboardView.setEngineState(composing = false, locks = false, options = emptyList())
            topBar.hideEmojiSearch(hasCandidates = false)
        } else {
            topBar.hideEmojiSearch(hasCandidates = lastSnapshot.candidates.isNotEmpty())
        }
    }

    private fun updateEmojiSearchResults() {
        if (!emojiSearchActive) return
        val raw = if (emojiSearchRawEnglish.isNotEmpty()) emojiSearchRawEnglish else currentRawQuery(lastSnapshot)
        val decoded = lastSnapshot.candidates.take(6).map { it.display }
        val results = if (raw.isEmpty() && decoded.isEmpty()) {
            OfflineEmojiCatalog.entries
                .asSequence()
                .map { it.emoji }
                .filter { EmojiModifier.isValidEmoji(it) }
                .take(24)
                .toList()
        } else {
            OfflineEmojiCatalog.search(
                query = raw,
                decodedCandidates = decoded,
                limit = 36,
                isValidEmoji = EmojiModifier::isValidEmoji
            )
        }
        emojiSearchLastResults = results
        val displayQuery = when {
            decoded.isNotEmpty() && keyboardView.layoutKind == KeyboardCanvasView.LayoutKind.T9_ZH -> decoded[0]
            raw.isNotEmpty() -> raw
            else -> ""
        }
        topBar.showEmojiSearch(displayQuery, results)
    }

    fun showClipboardSuggestion(rawText: String?, displayText: String? = rawText, timeoutSeconds: Int = 30) {
        if (!passwordField && !lastSnapshot.composing) {
            topBar.showClipboardSuggestion(rawText, displayText, timeoutSeconds)
        }
    }

    private fun primaryDisplayedCandidateIndex(): Int = topBar.candidateStrip.firstEngineIndexOrZero()

    private fun setActiveLayout(kind: KeyboardCanvasView.LayoutKind, shift: KeyboardCanvasView.ShiftState = KeyboardCanvasView.ShiftState.LOWER) {
        keyboardView.discardTouchSupervisionSession()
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
        if (kind == KeyboardCanvasView.LayoutKind.ENGLISH) {
            if (shift == KeyboardCanvasView.ShiftState.LOWER) {
                maybeApplyEnglishAutoCaps()
            }
        } else {
            clearEnglishTransientStates()
        }
    }

    fun onSelectionStateChanged(selecting: Boolean) {
        textEditPanel?.setSelecting(selecting)
    }

    private fun ensureExpandedPanel() = expandedPanel ?: ExpandedCandidatePanelView(context).also { ep ->
        ep.applyTheme(theme, resolveTypeface())
        ep.setEnterLabel(keyboardView.enterLabel)
        ep.listener = object : ExpandedCandidatePanelView.Listener {
            override fun onCandidateClick(engineIndex: Int, candidate: EngineCandidate) {
                handleSelectCandidate(engineIndex, candidate = candidate)
            }
            override fun onCandidateLongPress(engineIndex: Int, candidate: EngineCandidate) {
                handleForgetCandidate(engineIndex, candidate)
            }
            override fun onT9SyllableClick(option: T9SyllableOption) {
                renderSnapshot(
                    NonaEngineManager.lockT9Syllable(
                        lastSnapshot.revision,
                        option,
                        maxCands = NonaEngineManager.UNLIMITED_CANDS
                    ),
                    fullLoaded = true
                )
            }
            override fun onUnlockLastSyllable() {
                renderSnapshot(
                    NonaEngineManager.unlockLastT9Syllable(maxCands = NonaEngineManager.UNLIMITED_CANDS),
                    fullLoaded = true
                )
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

    private fun showPanel(panel: ActivePanel, title: String? = null) {
        val start = System.nanoTime()
        val cold = when (panel) {
            ActivePanel.EXPANDED_CANDIDATES -> expandedPanel == null
            ActivePanel.QUICK_SETTINGS -> quickSettingsPanel == null
            ActivePanel.CLIPBOARD -> clipboardPanel == null
            ActivePanel.SYMBOLS -> symbolPanel == null
            ActivePanel.TEXT_EDIT -> textEditPanel == null
            else -> false
        }
        if (voiceActive && panel != ActivePanel.KEYBOARD) {
            cancelVoiceIfRunning()
        }
        if (emojiSearchActive && panel != ActivePanel.KEYBOARD) {
            exitEmojiSearchMode(resetEngine = true)
        }
        if (lastSnapshot.composing &&
            (panel == ActivePanel.SYMBOLS ||
                panel == ActivePanel.CLIPBOARD ||
                panel == ActivePanel.TEXT_EDIT ||
                panel == ActivePanel.QUICK_SETTINGS)
        ) {
            flushComposingBeforeDirectCommit(clearOnly = false)
        }
        val reuseKeyboard = panel == ActivePanel.KEYBOARD &&
            activePanel == ActivePanel.KEYBOARD &&
            keyboardView.parent === bodySlot
        activePanel = panel
        if (!reuseKeyboard) {
            bodySlot.removeAllViews()
        }
        val lp = FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        when (panel) {
            ActivePanel.KEYBOARD -> {
                expandedPanel?.resetFilters()
                if (!reuseKeyboard) {
                    bodySlot.addView(keyboardView, lp)
                }
                topBar.clearPanelTitle(lastSnapshot.candidates.isNotEmpty())
                topBar.showCandidates(
                    lastSnapshot.candidates,
                    expanded = false,
                    rawQuery = currentRawQuery(lastSnapshot),
                    isComposing = lastSnapshot.composing,
                    highlightFirst = shouldHighlightTopCandidate(lastSnapshot)
                )
            }
            ActivePanel.EXPANDED_CANDIDATES -> {
                val p = ensureExpandedPanel()
                p.resetFilters()
                val offset = topBar.candidateStrip.visibleFullyFitCount()
                val snap = NonaEngineManager.refreshSnapshot(maxCands = NonaEngineManager.UNLIMITED_CANDS)
                lastSnapshot = snap
                fullCandidatesLoadedRevision = snap.revision
                keyboardView.setEngineState(snap.composing, snap.hasLocks, snap.t9Options)
                val q = currentRawQuery(snap)
                p.update(
                    snap.candidates,
                    snap.t9Options,
                    hasLocks = snap.hasLocks,
                    offset = offset,
                    rawQuery = q,
                    isComposing = snap.composing
                )
                bodySlot.addView(p, lp)
                topBar.showCandidates(
                    snap.candidates,
                    expanded = true,
                    rawQuery = q,
                    isComposing = snap.composing,
                    highlightFirst = shouldHighlightTopCandidate(snap)
                )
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
                        if (NonaPrefs.getInstance().clipboard.clipboardReturnAfterPaste.getValue()) {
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
                        if (isSymbolMode && NonaPrefs.getInstance().symbols.symbolReturnAfterCommit.getValue()) {
                            showPanel(ActivePanel.KEYBOARD)
                        }
                    },
                    onBackspace = {
                        cancelPendingCommitLearning()
                        surroundingContextDirty = true
                        clearStalePredictions()
                        service.sendBackspaceKey()
                    },
                    onClose = { showPanel(ActivePanel.KEYBOARD) },
                    onModeChanged = { kind ->
                        if (kind == SymbolPickerPanelView.PickerKind.EMOJI) {
                            topBar.showPanelTitle(kind.title, actionLabel = "搜索表情") {
                                enterEmojiSearchMode()
                            }
                        } else {
                            topBar.showPanelTitle(kind.title)
                        }
                    },
                    isIncognito = { sensitiveField }
                ).also { symbolPanel = it }
                val initialKind = when (title) {
                    "表情" -> SymbolPickerPanelView.PickerKind.EMOJI
                    "颜文字" -> SymbolPickerPanelView.PickerKind.EMOTICON
                    else -> SymbolPickerPanelView.PickerKind.SYMBOL
                }
                p.openMode(initialKind, theme)
                bodySlot.addView(p, lp)
                if (initialKind == SymbolPickerPanelView.PickerKind.EMOJI) {
                    topBar.showPanelTitle(initialKind.title, actionLabel = "搜索表情") {
                        enterEmojiSearchMode()
                    }
                } else {
                    topBar.showPanelTitle(initialKind.title)
                }
            }
            ActivePanel.TEXT_EDIT -> {
                val p = textEditPanel ?: TextEditingPanelView(context) { act ->
                    when (act) {
                        TextEditingPanelView.EditAction.BACKSPACE,
                        TextEditingPanelView.EditAction.CUT -> {
                            cancelPendingCommitLearning()
                            surroundingContextDirty = true
                            clearStalePredictions()
                        }
                        TextEditingPanelView.EditAction.PASTE -> {
                            confirmPendingCommitLearning()
                            surroundingContextDirty = true
                            clearStalePredictions()
                        }
                        TextEditingPanelView.EditAction.UP,
                        TextEditingPanelView.EditAction.DOWN,
                        TextEditingPanelView.EditAction.LEFT,
                        TextEditingPanelView.EditAction.RIGHT,
                        TextEditingPanelView.EditAction.HOME,
                        TextEditingPanelView.EditAction.END -> {
                            surroundingContextDirty = true
                            clearStalePredictions()
                        }
                        else -> {}
                    }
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
        LocalDiagLogger.logPerf("panel_open", elapsedMs(start), "panel" to panel, "cold_create" to cold)
    }

    private fun cancelPendingNeuralRescore() {
        pendingRescoreRunnable?.let { removeCallbacks(it) }
        pendingRescoreRunnable = null
    }

    private fun maybeScheduleNeuralRescore(snap: EngineSnapshot) {
        if (!snap.neuralEligible || voiceActive || emojiSearchActive) return
        if (activePanel != ActivePanel.KEYBOARD && activePanel != ActivePanel.EXPANDED_CANDIDATES) return
        val targetRev = snap.revision
        if (targetRev == rescoreRequestedRevision) return
        val runnable = Runnable {
            pendingRescoreRunnable = null
            if (lastSnapshot.revision != targetRev || !lastSnapshot.composing || voiceActive) return@Runnable
            rescoreRequestedRevision = targetRev
            NonaEngineManager.submitNeuralRescore(targetRev, inputLength) {
                post {
                    if (lastSnapshot.revision != targetRev || !lastSnapshot.composing ||
                        voiceActive || emojiSearchActive || candidateMenuOpen
                    ) return@post
                    val expanded = activePanel == ActivePanel.EXPANDED_CANDIDATES
                    if (topBar.candidateStrip.isInteracting() || (expanded && expandedPanel?.isInteracting() == true)) {
                        LocalDiagLogger.logPerf("neural_apply", 0.0, "deferred_by_touch" to true,
                            "jni_ms" to 0.0, "render_ms" to 0.0, "total_ms" to 0.0)
                        return@post
                    }
                    val full = expanded || fullCandidatesLoadedRevision == targetRev
                    val limit = if (full) NonaEngineManager.UNLIMITED_CANDS else NonaEngineManager.DEFAULT_STRIP_CANDS
                    val start = System.nanoTime()
                    val updated = NonaEngineManager.applyNeuralRescore(targetRev, limit) ?: return@post
                    val render = System.nanoTime()
                    renderSnapshot(updated, fullLoaded = full, fromNeuralRescore = true)
                    val total = elapsedMs(start)
                    LocalDiagLogger.logPerf("neural_apply", total, "deferred_by_touch" to false,
                        "jni_ms" to (render - start) / 1e6, "render_ms" to elapsedMs(render), "total_ms" to total)
                }
            }
        }
        pendingRescoreRunnable = runnable
        postDelayed(runnable, rescoreCadence.computeDelayMs())
    }

    private fun renderSnapshot(
        snap: EngineSnapshot,
        fullLoaded: Boolean = false,
        fromNeuralRescore: Boolean = false
    ) {
        cancelPendingNeuralRescore()
        if (snap.commitText.isNotEmpty() && !emojiSearchActive) recordCommit(snap.commitText)
        if (!snap.composing) {
            keyIndex = 0
            inputLength = 0
            replayRaw = ""
        }
        lastSnapshot = snap
        fullCandidatesLoadedRevision = if (fullLoaded) snap.revision else -1L
        if (emojiSearchActive) {
            preeditBar.updateSpans(snap.preeditSpans)
            keyboardView.setEngineState(snap.composing, snap.hasLocks, snap.t9Options)
            updateEmojiSearchResults()
            return
        }
        if (!fromNeuralRescore && !snap.composing) {
            rescoreRequestedRevision = -1L
            keyboardView.discardTouchSupervisionSession()
        }
        if (snap.commitText.isNotEmpty()) {
            topBar.clearClipboardSuggestion()
            topBar.clearUndoDeleteChip()
            service.commitText(snap.commitText)
            appendToLocalTail(snap.commitText)
        } else if (snap.composing) {
            topBar.clearClipboardSuggestion()
            topBar.clearUndoDeleteChip()
        }
        preeditBar.updateSpans(snap.preeditSpans)
        keyboardView.setEngineState(snap.composing, snap.hasLocks, snap.t9Options)

        val q = currentRawQuery(snap)
        val highlightFirst = shouldHighlightTopCandidate(snap)
        if (activePanel == ActivePanel.EXPANDED_CANDIDATES) {
            if (snap.candidates.isEmpty()) {
                showPanel(ActivePanel.KEYBOARD)
            } else {
                topBar.showCandidates(
                    snap.candidates,
                    expanded = true,
                    rawQuery = q,
                    isComposing = snap.composing,
                    highlightFirst = highlightFirst
                )
                val offset = topBar.candidateStrip.visibleFullyFitCount()
                expandedPanel?.update(
                    snap.candidates,
                    snap.t9Options,
                    hasLocks = snap.hasLocks,
                    offset = offset,
                    rawQuery = q,
                    isComposing = snap.composing
                )
            }
        } else if (activePanel == ActivePanel.KEYBOARD) {
            topBar.showCandidates(
                snap.candidates,
                expanded = false,
                rawQuery = q,
                isComposing = snap.composing,
                highlightFirst = highlightFirst
            )
        }
        if (!fromNeuralRescore) {
            maybeScheduleNeuralRescore(snap)
        }
    }

    private fun handleForgetCandidate(engineIndex: Int, candidate: EngineCandidate) {
        if (engineIndex < 0 ||
            candidate.source == EngineCandidate.SOURCE_SYNTHETIC_DIRECT ||
            candidate.display.isEmpty()
        ) return
        val anchor: View = if (activePanel == ActivePanel.EXPANDED_CANDIDATES) {
            expandedPanel ?: topBar
        } else {
            topBar.candidateStrip
        }
        val popup = PopupMenu(context, anchor)
        candidateMenuOpen = true
        popup.setOnDismissListener { candidateMenuOpen = false }
        popup.menu.add(0, 1, 0, "遗忘「${candidate.display}」")
        popup.setOnMenuItemClickListener {
            confirmPendingCommitLearning()
            val isExpanded = activePanel == ActivePanel.EXPANDED_CANDIDATES
            val maxC = if (isExpanded) NonaEngineManager.UNLIMITED_CANDS else NonaEngineManager.DEFAULT_STRIP_CANDS
            val snap = NonaEngineManager.forgetCandidate(engineIndex, maxCands = maxC)
            Toast.makeText(context, "已遗忘「${candidate.display}」", Toast.LENGTH_SHORT).show()
            renderSnapshot(snap, fullLoaded = isExpanded)
            true
        }
        popup.show()
    }

    private fun clearUndoTrace() {
        undoEligible = false
        lastCommit = null
    }

    private fun recordCommit(text: String) {
        undoEligible = !sensitive
        lastCommit = null
        if (LocalDiagLogger.canReplay(sensitive)) {
            lastCommit = text to replayRaw
            LocalDiagLogger.logReplay(sensitive, "commit", "committed_text" to text, "raw_input" to replayRaw)
        }
    }

    private fun recordUndo() {
        if (sensitive || !undoEligible) return
        LocalDiagLogger.logPerf("undo_commit")
        lastCommit?.let { (text, raw) ->
            LocalDiagLogger.logReplay(sensitive, "undo_commit", "committed_text" to text, "raw_input" to raw)
        }
        clearUndoTrace()
    }

    private fun pushKey(start: Long, ch: Char, alts: Long = 0L, direct: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        val gap = if (lastKeyMs == 0L) initialGapSec + (now - inputStartMs) / 1000.0
            else (now - lastKeyMs) / 1000.0
        lastKeyMs = now
        val idx = if (lastSnapshot.composing) keyIndex + 1 else 1
        keyIndex = idx
        inputLength++
        val age = NonaEngineManager.lastWarmupAgeMs()
        val warming = NonaEngineManager.isWarmupInFlight()
        if (LocalDiagLogger.canReplay(sensitive)) {
            replayRaw += ch
            LocalDiagLogger.logReplay(sensitive, "key_push", "key" to ch, "key_idx" to idx,
                "mode" to NonaEngineManager.currentInputMode)
        } else replayRaw = ""
        val jni = System.nanoTime()
        val snap = if (direct) null else NonaEngineManager.pushChar(ch, alts)
        val render = System.nanoTime()
        if (snap != null) {
            renderSnapshot(snap)
        } else {
            val text = ch.toString()
            service.commitText(text)
            recordCommit(text)
            surroundingContextDirty = true
            inputLength = 0
            replayRaw = ""
        }
        val total = elapsedMs(start)
        LocalDiagLogger.logPerf("key_push", total, "key_idx" to idx, "mode" to NonaEngineManager.currentInputMode,
            "fuzzy_bits" to NonaEngineManager.currentFuzzyBits, "idle_gap_sec" to gap,
            "since_start_input_ms" to now - inputStartMs, "since_warmup_ms" to age,
            "warmup_in_flight" to warming, "jni_ms" to (render - jni) / 1e6,
            "render_ms" to elapsedMs(render), "total_ms" to total,
            "cand_count" to (snap?.candidates?.size ?: 0), "neural_eligible" to (snap?.neuralEligible == true))
    }

    private fun handleSelectCandidate(
        index: Int,
        candidate: EngineCandidate? = null,
        appendEnglishSpace: Boolean = true
    ) {
        val start = System.nanoTime()
        val prevSnapshot = lastSnapshot
        val length = inputLength
        val isExpanded = activePanel == ActivePanel.EXPANDED_CANDIDATES
        if (LocalDiagLogger.canReplay(sensitive)) {
            LocalDiagLogger.logReplay(sensitive, "candidate_select", "mode" to NonaEngineManager.currentInputMode,
                "fuzzy_bits" to NonaEngineManager.currentFuzzyBits, "raw_input" to replayRaw,
                "preedit" to currentRawQuery(prevSnapshot), "top8" to prevSnapshot.candidates.take(8).map { it.display },
                "selected_idx" to index, "selected_text" to (candidate ?: prevSnapshot.candidates.getOrNull(index))?.display,
                "from_expanded" to isExpanded, "used_t9_lock" to prevSnapshot.hasLocks, "surrounding_len" to localTail.length)
        }
        fun logSelection(jni: Long, render: Long) {
            val total = elapsedMs(start)
            LocalDiagLogger.logPerf("candidate_select", total, "idx" to index, "from_expanded" to isExpanded,
                "input_len" to length, "jni_ms" to (render - jni) / 1e6, "render_ms" to elapsedMs(render),
                "total_ms" to total)
        }
        if (index < 0 || candidate?.source == EngineCandidate.SOURCE_SYNTHETIC_DIRECT) {
            val text = candidate?.display?.takeIf { it.isNotEmpty() } ?: return
            // Preserve any partially-selected Chinese committed_prefix before resetting engine
            val committedPrefix = lastSnapshot.preeditSpans
                .takeWhile { sp -> sp.locked && sp.text.any { ch -> ch.code > 0x7F } }
                .joinToString("") { it.text }
            val fullCommit = committedPrefix + text
            clearEnglishTransientStates()
            confirmPendingCommitLearning()
            topBar.clearClipboardSuggestion()
            topBar.clearUndoDeleteChip()
            service.commitText(fullCommit)
            recordCommit(fullCommit)
            if (CandidateStripView.isEmojiCandidate(text) && !sensitiveField) {
                recentEmojiStore?.insert(text)
            }
            surroundingContextDirty = true
            val jni = System.nanoTime()
            val reset = NonaEngineManager.reset()
            val render = System.nanoTime()
            renderSnapshot(reset)
            if (isExpanded) showPanel(ActivePanel.KEYBOARD)
            logSelection(jni, render)
            return
        }
        val wasEnglish = keyboardView.layoutKind == KeyboardCanvasView.LayoutKind.ENGLISH
        val maxC = if (isExpanded) NonaEngineManager.UNLIMITED_CANDS else NonaEngineManager.DEFAULT_STRIP_CANDS
        val jni = System.nanoTime()
        val snap = NonaEngineManager.selectCandidate(index, maxCands = maxC)
        val render = System.nanoTime()
        if (index == 0 && prevSnapshot.composing && !snap.composing && snap.commitText.isNotEmpty() &&
            !sensitiveField && !passwordField && !wasEnglish
        ) {
            keyboardView.stageSupervisedTop1Commit(prevSnapshot.preeditSpans.map { it.text })
        } else {
            if (snap.commitText.isNotEmpty()) {
                keyboardView.confirmPendingTouchSupervision()
            }
            keyboardView.discardTouchSupervisionSession()
        }
        if (snap.commitText.isNotEmpty() && !wasEnglish && !sensitiveField && !passwordField) {
            hasPendingCommitLearning = true
        }
        renderSnapshot(snap, fullLoaded = isExpanded)
        if (wasEnglish && appendEnglishSpace && snap.commitText.isNotEmpty()) {
            service.commitText(" ")
            appendToLocalTail(" ", updateEngine = true)
            lastEnglishSpaceTimeMs = SystemClock.uptimeMillis()
            lastEnglishSpaceEligible = snap.commitText.lastOrNull()?.isLetterOrDigit() == true
            lastDoubleSpaceRevertPending = false
        }
        if (!snap.composing && activePanel == ActivePanel.EXPANDED_CANDIDATES) {
            showPanel(ActivePanel.KEYBOARD)
        }
        logSelection(jni, render)
    }

    private fun flushComposingBeforeDirectCommit(clearOnly: Boolean) {
        if (!lastSnapshot.composing) return
        if (clearOnly) {
            renderSnapshot(NonaEngineManager.reset())
            return
        }
        val wasEnglish = keyboardView.layoutKind == KeyboardCanvasView.LayoutKind.ENGLISH
        val enAutoCorrectOn = NonaPrefs.getInstance().engine.enableEnglishAutoCorrect.getValue()
        var guard = 0
        while (lastSnapshot.composing && guard < 16) {
            guard++
            val primaryIdx = primaryDisplayedCandidateIndex()
            val topCand = lastSnapshot.candidates.getOrNull(primaryIdx)
            val skipAutoCorrect = wasEnglish && !enAutoCorrectOn &&
                topCand != null && topCand.display != currentRawQuery(lastSnapshot)
            val snap = if (lastSnapshot.candidates.isNotEmpty() && !skipAutoCorrect) {
                NonaEngineManager.selectCandidate(primaryIdx)
            } else {
                NonaEngineManager.commitRawInput()
            }
            if (snap.commitText.isNotEmpty() && !wasEnglish && !sensitiveField && !passwordField) {
                hasPendingCommitLearning = true
            }
            renderSnapshot(snap)
        }
        if (lastSnapshot.composing) {
            renderSnapshot(NonaEngineManager.reset())
        }
    }

    private fun commitTextDirect(text: String, checkPairedCursor: Boolean = false) {
        flushComposingBeforeDirectCommit(clearOnly = false)
        clearEnglishTransientStates()
        confirmPendingCommitLearning()
        topBar.clearClipboardSuggestion()
        topBar.clearUndoDeleteChip()
        service.commitText(text)
        surroundingContextDirty = true
        clearStalePredictions()
        if (checkPairedCursor && PairedSymbols.isPaired(text)) {
            service.moveCursorBy(-1)
        }
    }

    private fun wireCallbacks() {
        topBar.candidateStrip.onScrollNearEnd = {
            if (activePanel == ActivePanel.KEYBOARD &&
                lastSnapshot.composing &&
                fullCandidatesLoadedRevision != lastSnapshot.revision &&
                lastSnapshot.candidates.size >= NonaEngineManager.DEFAULT_STRIP_CANDS
            ) {
                val snap = NonaEngineManager.refreshSnapshot(maxCands = NonaEngineManager.UNLIMITED_CANDS)
                lastSnapshot = snap
                fullCandidatesLoadedRevision = snap.revision
                topBar.candidateStrip.updateCandidates(
                    snap.candidates,
                    rawQuery = currentRawQuery(snap),
                    isComposing = snap.composing,
                    highlightFirst = shouldHighlightTopCandidate(snap),
                    preserveScroll = true
                )
            }
        }
        topBar.listener = object : InputTopBarView.Listener {
            override fun onToolbarItemClick(item: ToolbarItem) {
                when (item) {
                    is ToolbarItem.PinnedAction -> when (item.actionName) {
                        ToolbarItem.ACTION_CHTTRANS -> toggleOpenCcTraditional()
                        ToolbarItem.ACTION_PINYIN_PREDICTION -> {
                            val pref = NonaPrefs.getInstance().engine.enablePrediction
                            pref.setValue(!pref.getValue())
                            syncEngineConfig()
                            topBar.rebuildIdleButtons()
                        }
                    }
                    is ToolbarItem.BuiltinItem -> when (item.builtin) {
                        ToolbarItem.Builtin.Undo -> {
                            cancelPendingCommitLearning()
                            surroundingContextDirty = true
                            clearStalePredictions()
                            service.sendCtrlKey(android.view.KeyEvent.KEYCODE_Z)
                        }
                        ToolbarItem.Builtin.Redo -> {
                            surroundingContextDirty = true
                            clearStalePredictions()
                            service.sendRedoKey()
                        }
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
                handleSelectCandidate(engineIndex, candidate = candidate)
            }

            override fun onCandidateLongPress(engineIndex: Int, candidate: EngineCandidate) {
                handleForgetCandidate(engineIndex, candidate)
            }

            override fun onCandidateLayoutChanged(visibleFitCount: Int) {
                if (activePanel == ActivePanel.EXPANDED_CANDIDATES) {
                    expandedPanel?.updateOffset(visibleFitCount)
                }
            }

            override fun onUndoDeleteClick(deletedText: String) {
                clearEnglishTransientStates()
                topBar.clearClipboardSuggestion()
                service.commitText(deletedText)
                surroundingContextDirty = true
            }

            override fun onEmojiSearchResultClick(emoji: String) {
                topBar.clearClipboardSuggestion()
                topBar.clearUndoDeleteChip()
                service.commitText(emoji)
                if (!sensitiveField) {
                    recentEmojiStore?.insert(emoji)
                }
                surroundingContextDirty = true
            }

            override fun onEmojiSearchClose() {
                exitEmojiSearchMode(resetEngine = true)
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
            override fun onT9Digit(digit: Char, altsPacked: Long) {
                earlyKeys?.let { pending ->
                    pending.add { onT9Digit(digit, altsPacked) }
                    return
                }
                val start = System.nanoTime()
                if (voiceActive) finalizeVoiceImmediatelyForTyping()
                topBar.clearUndoDeleteChip()
                clearEnglishTransientStates()
                // In T9, key '1' (分词) is a syllable separator during composing only; ignore when idle
                if (digit == '1' && !lastSnapshot.composing) {
                    clearStalePredictions()
                    return
                }
                if (!lastSnapshot.composing) {
                    confirmPendingCommitLearning()
                    refreshSurroundingContextIfNeeded()
                }
                rescoreCadence.onKeystroke(SystemClock.uptimeMillis())
                pushKey(start, digit, altsPacked)
            }

            override fun onAlphaChar(ch: Char, altsPacked: Long) {
                earlyKeys?.let { pending ->
                    pending.add { onAlphaChar(ch, altsPacked) }
                    return
                }
                val start = System.nanoTime()
                if (voiceActive) finalizeVoiceImmediatelyForTyping()
                topBar.clearUndoDeleteChip()
                clearEnglishTransientStates()
                if (emojiSearchActive && keyboardView.layoutKind == KeyboardCanvasView.LayoutKind.ENGLISH) {
                    if (!NonaPrefs.getInstance().engine.enableEnglishCompletion.getValue() || passwordField) {
                        emojiSearchRawEnglish += ch.lowercaseChar()
                        updateEmojiSearchResults()
                    } else {
                        pushKey(start, ch)
                    }
                    if (keyboardView.shiftState == KeyboardCanvasView.ShiftState.UPPER) {
                        keyboardView.setLayout(KeyboardCanvasView.LayoutKind.ENGLISH, KeyboardCanvasView.ShiftState.LOWER)
                    }
                    return
                }
                if (keyboardView.layoutKind == KeyboardCanvasView.LayoutKind.ENGLISH) {
                    // Static read-only en_words.ntab works everywhere except password fields
                    confirmPendingCommitLearning()
                    if (!NonaPrefs.getInstance().engine.enableEnglishCompletion.getValue() || passwordField) {
                        topBar.clearClipboardSuggestion()
                        clearStalePredictions()
                        pushKey(start, ch, direct = true)
                    } else {
                        pushKey(start, ch)
                    }
                    if (keyboardView.shiftState == KeyboardCanvasView.ShiftState.UPPER) {
                        keyboardView.setLayout(KeyboardCanvasView.LayoutKind.ENGLISH, KeyboardCanvasView.ShiftState.LOWER)
                    }
                } else {
                    if (!lastSnapshot.composing) {
                        confirmPendingCommitLearning()
                        refreshSurroundingContextIfNeeded()
                    }
                    rescoreCadence.onKeystroke(SystemClock.uptimeMillis())
                    pushKey(start, ch.lowercaseChar(), altsPacked)
                }
            }

            override fun onDirectCommit(text: String, fromLongPressPopup: Boolean) {
                earlyKeys?.let { pending ->
                    pending.add { onDirectCommit(text, fromLongPressPopup) }
                    return
                }
                if (voiceActive) finalizeVoiceImmediatelyForTyping()
                if (emojiSearchActive) {
                    exitEmojiSearchMode(resetEngine = true)
                }
                clearEnglishTransientStates()
                topBar.clearUndoDeleteChip()
                val isT9 = keyboardView.layoutKind == KeyboardCanvasView.LayoutKind.T9_ZH
                val clearOnly = fromLongPressPopup && isT9 &&
                    NonaPrefs.getInstance().keyboard.t9LongPressComposingBehavior.getValue() ==
                    T9LongPressComposingBehavior.ClearAndCommit
                flushComposingBeforeDirectCommit(clearOnly = clearOnly)
                confirmPendingCommitLearning()
                topBar.clearClipboardSuggestion()
                val finalText = maybeSmartPunctuation(text)
                service.commitText(finalText)
                recordCommit(finalText)
                if (PairedSymbols.isPaired(finalText)) {
                    surroundingContextDirty = true
                    service.moveCursorBy(-1)
                } else {
                    appendToLocalTail(finalText, updateEngine = true)
                }
                clearStalePredictions()
            }

            override fun onBackspace() {
                earlyKeys?.let { pending ->
                    pending.add { onBackspace() }
                    return
                }
                val start = System.nanoTime()
                val length = inputLength
                var jniMs = 0.0
                var renderMs = 0.0
                fun backspaceEngine(expanded: Boolean = false) {
                    val limit = if (expanded) NonaEngineManager.UNLIMITED_CANDS else NonaEngineManager.DEFAULT_STRIP_CANDS
                    val jni = System.nanoTime()
                    val snap = NonaEngineManager.backspace(limit)
                    jniMs = elapsedMs(jni)
                    val unlocked = lastSnapshot.hasLocks &&
                        snap.preeditSpans.count { it.locked } < lastSnapshot.preeditSpans.count { it.locked }
                    if (!unlocked && lastSnapshot.strokeFilter.isEmpty()) {
                        inputLength = (inputLength - 1).coerceAtLeast(0)
                        replayRaw = replayRaw.dropLast(1)
                    }
                    val render = System.nanoTime()
                    renderSnapshot(snap, fullLoaded = expanded)
                    renderMs = elapsedMs(render)
                }
                LocalDiagLogger.logReplay(sensitive, "key_backspace", "input_len" to length)
                try {
                    keyboardView.discardTouchSupervisionSession()
                    topBar.clearUndoDeleteChip()
                    if (voiceActive) {
                        // Tapping Backspace during hands-free inline voice cancels the unconfirmed speech draft
                        cancelVoiceIfRunning()
                        return
                    }
                    if (emojiSearchActive) {
                        if (emojiSearchRawEnglish.isNotEmpty()) {
                            emojiSearchRawEnglish = emojiSearchRawEnglish.dropLast(1)
                            updateEmojiSearchResults()
                        } else if (lastSnapshot.composing) {
                            backspaceEngine()
                        } else {
                            exitEmojiSearchMode(resetEngine = true)
                        }
                        return
                    }
                    if (lastSnapshot.composing) {
                        val isExpanded = activePanel == ActivePanel.EXPANDED_CANDIDATES
                        backspaceEngine(isExpanded)
                    } else if (keyboardView.layoutKind == KeyboardCanvasView.LayoutKind.ENGLISH) {
                        // English mode: single Backspace reverts double-space `. ` or Space auto-correction
                        if (lastDoubleSpaceRevertPending) {
                            lastDoubleSpaceRevertPending = false
                            if (service.peekTextBeforeCursor(2) == ". ") {
                                service.replaceBeforeCursor(2, "  ")
                                clearStalePredictions()
                                surroundingContextDirty = true
                                return
                            }
                        }
                        val acRaw = lastAutoCorrectRaw
                        val acCommitted = lastAutoCorrectCommitted
                        if (acRaw != null && acCommitted != null) {
                            lastAutoCorrectRaw = null
                            lastAutoCorrectCommitted = null
                            if (service.peekTextBeforeCursor(acCommitted.length) == acCommitted) {
                                recordUndo()
                                service.replaceBeforeCursor(acCommitted.length, acRaw)
                                clearStalePredictions()
                                surroundingContextDirty = true
                                return
                            }
                        }
                        clearEnglishTransientStates()
                        clearStalePredictions()
                        recordUndo()
                        cancelPendingCommitLearning()
                        surroundingContextDirty = true
                        service.sendBackspaceKey()
                        maybeApplyEnglishAutoCaps()
                    } else if (lastSnapshot.candidates.isNotEmpty()) {
                        // Match fcitx5 two-stage Backspace: 1st tap dismisses next-word predictions without deleting text;
                        // preserve pending commit learning until a subsequent tap actually deletes the committed text.
                        clearStalePredictions()
                    } else {
                        // Deleting host text immediately after a commit cancels deferred learning so mistakes aren't learned
                        recordUndo()
                        cancelPendingCommitLearning()
                        surroundingContextDirty = true
                        service.sendBackspaceKey()
                    }
                } finally {
                    val total = elapsedMs(start)
                    LocalDiagLogger.logPerf("key_backspace", total, "input_len" to length, "jni_ms" to jniMs,
                        "render_ms" to renderMs, "total_ms" to total)
                }
            }

            override fun onBackspaceSwipeLeft() {
                keyboardView.discardTouchSupervisionSession()
                topBar.clearUndoDeleteChip()
                clearEnglishTransientStates()
                if (voiceActive) {
                    cancelVoiceIfRunning()
                    return
                }
                if (emojiSearchActive) {
                    emojiSearchRawEnglish = ""
                    if (lastSnapshot.composing) {
                        renderSnapshot(NonaEngineManager.reset())
                    } else {
                        updateEmojiSearchResults()
                    }
                    return
                }
                if (lastSnapshot.composing) {
                    surroundingContextDirty = true
                    NonaEngineManager.setSurroundingContext("")
                    renderSnapshot(NonaEngineManager.reset())
                } else if (lastSnapshot.candidates.isNotEmpty()) {
                    clearStalePredictions()
                } else {
                    cancelPendingCommitLearning()
                    surroundingContextDirty = true
                    service.sendBackspaceKey()
                }
            }

            override fun onBackspaceGlideUpdate(steps: Int) {
                keyboardView.discardTouchSupervisionSession()
                if (passwordField) return
                if (voiceActive) {
                    cancelVoiceIfRunning()
                    return
                }
                if (emojiSearchActive) {
                    if (emojiSearchRawEnglish.isNotEmpty() || lastSnapshot.composing) {
                        emojiSearchRawEnglish = ""
                        if (lastSnapshot.composing) {
                            renderSnapshot(NonaEngineManager.reset())
                        } else {
                            updateEmojiSearchResults()
                        }
                    }
                    return
                }
                clearEnglishTransientStates()
                cancelPendingCommitLearning()
                clearStalePredictions()
                topBar.clearUndoDeleteChip()
                val preview = service.updateGlideDeleteSteps(steps)
                if (preview != null) {
                    topBar.showGlideDeletePreview(preview)
                }
            }

            override fun onBackspaceGlideCommit() {
                if (passwordField || emojiSearchActive) {
                    topBar.clearGlideDeletePreview()
                    return
                }
                topBar.clearGlideDeletePreview()
                val deleted = service.commitGlideDelete()
                if (!deleted.isNullOrEmpty()) {
                    surroundingContextDirty = true
                    topBar.showUndoDeleteChip(deleted)
                    maybeApplyEnglishAutoCaps()
                }
            }

            override fun onBackspaceGlideCancel() {
                topBar.clearGlideDeletePreview()
                service.cancelGlideDelete()
            }

            override fun onEnter() {
                earlyKeys?.let { pending ->
                    pending.add { onEnter() }
                    return
                }
                if (voiceActive) {
                    finishVoiceAndCommit()
                    return
                }
                if (emojiSearchActive) {
                    val top = emojiSearchLastResults.firstOrNull()
                    if (top != null) {
                        service.commitText(top)
                        if (!sensitiveField) recentEmojiStore?.insert(top)
                        surroundingContextDirty = true
                    }
                    exitEmojiSearchMode(resetEngine = true)
                    return
                }
                clearEnglishTransientStates()
                topBar.clearUndoDeleteChip()
                if (lastSnapshot.composing) {
                    when (keyboardView.layoutKind) {
                        KeyboardCanvasView.LayoutKind.T9_ZH -> {
                            // Match v0.1 fcitx5 T9: Enter selects top displayed Chinese candidate (never raw digits)
                            if (lastSnapshot.candidates.isNotEmpty()) {
                                handleSelectCandidate(primaryDisplayedCandidateIndex())
                            } else {
                                renderSnapshot(NonaEngineManager.reset())
                            }
                        }
                        KeyboardCanvasView.LayoutKind.ENGLISH -> {
                            // Match v0.1 English: commit word and immediately execute Enter/Search/Send
                            renderSnapshot(NonaEngineManager.commitRawInput())
                            service.sendEnterKey()
                            maybeApplyEnglishAutoCaps()
                        }
                        else -> {
                            renderSnapshot(NonaEngineManager.commitRawInput())
                        }
                    }
                } else {
                    confirmPendingCommitLearning()
                    topBar.clearClipboardSuggestion()
                    service.sendEnterKey()
                    surroundingContextDirty = true
                    clearStalePredictions()
                    maybeApplyEnglishAutoCaps()
                }
            }

            override fun onSpace() {
                earlyKeys?.let { pending ->
                    pending.add { onSpace() }
                    return
                }
                if (voiceActive) {
                    finishVoiceAndCommit()
                    return
                }
                if (emojiSearchActive) {
                    val top = emojiSearchLastResults.firstOrNull()
                    if (top != null) {
                        service.commitText(top)
                        if (!sensitiveField) recentEmojiStore?.insert(top)
                        surroundingContextDirty = true
                    }
                    exitEmojiSearchMode(resetEngine = true)
                    return
                }
                topBar.clearUndoDeleteChip()
                if (lastSnapshot.composing) {
                    if (keyboardView.layoutKind == KeyboardCanvasView.LayoutKind.ENGLISH) {
                        val rawWord = currentRawQuery(lastSnapshot)
                        val primaryIdx = primaryDisplayedCandidateIndex()
                        val topCand = lastSnapshot.candidates.getOrNull(primaryIdx)
                        val autoCorrectOn = NonaPrefs.getInstance().engine.enableEnglishAutoCorrect.getValue()
                        lastDoubleSpaceRevertPending = false
                        if (topCand != null && topCand.display != rawWord && !autoCorrectOn) {
                            lastAutoCorrectRaw = null
                            lastAutoCorrectCommitted = null
                            renderSnapshot(NonaEngineManager.commitRawInput())
                            service.commitText(" ")
                            appendToLocalTail(" ", updateEngine = true)
                            lastEnglishSpaceTimeMs = SystemClock.uptimeMillis()
                            lastEnglishSpaceEligible = rawWord.lastOrNull()?.isLetterOrDigit() == true
                        } else if (topCand != null) {
                            val didCorrect = topCand.display != rawWord
                            handleSelectCandidate(primaryIdx, candidate = topCand, appendEnglishSpace = true)
                            if (didCorrect) {
                                lastAutoCorrectRaw = rawWord
                                lastAutoCorrectCommitted = "${topCand.display} "
                            } else {
                                lastAutoCorrectRaw = null
                                lastAutoCorrectCommitted = null
                            }
                        } else {
                            lastAutoCorrectRaw = null
                            lastAutoCorrectCommitted = null
                            renderSnapshot(NonaEngineManager.commitRawInput())
                            service.commitText(" ")
                            appendToLocalTail(" ", updateEngine = true)
                            lastEnglishSpaceTimeMs = SystemClock.uptimeMillis()
                            lastEnglishSpaceEligible = rawWord.lastOrNull()?.isLetterOrDigit() == true
                        }
                        maybeApplyEnglishAutoCaps()
                    } else if (lastSnapshot.candidates.isNotEmpty()) {
                        handleSelectCandidate(primaryDisplayedCandidateIndex(), appendEnglishSpace = true)
                    } else {
                        renderSnapshot(NonaEngineManager.commitRawInput())
                    }
                } else {
                    confirmPendingCommitLearning()
                    topBar.clearClipboardSuggestion()
                    if (keyboardView.layoutKind == KeyboardCanvasView.LayoutKind.ENGLISH &&
                        !passwordField &&
                        NonaPrefs.getInstance().engine.enableDoubleSpacePeriod.getValue()
                    ) {
                        val now = SystemClock.uptimeMillis()
                        if (lastEnglishSpaceEligible && (now - lastEnglishSpaceTimeMs) in 0L..450L) {
                            val before = service.peekTextBeforeCursor(2)
                            if (before.length == 2 && before[1] == ' ' &&
                                (before[0].isLetterOrDigit() || before[0] == ')' || before[0] == '"' || before[0] == '\'')
                            ) {
                                service.replaceBeforeCursor(1, ". ")
                                lastEnglishSpaceEligible = false
                                lastDoubleSpaceRevertPending = true
                                lastAutoCorrectRaw = null
                                lastAutoCorrectCommitted = null
                                surroundingContextDirty = true
                                clearStalePredictions()
                                maybeApplyEnglishAutoCaps()
                                return
                            }
                        }
                        val prevCh = service.peekCharBeforeCursor()
                        lastEnglishSpaceEligible = prevCh != null &&
                            (prevCh.isLetterOrDigit() || prevCh == ')' || prevCh == '"')
                        lastEnglishSpaceTimeMs = now
                        lastDoubleSpaceRevertPending = false
                        lastAutoCorrectRaw = null
                        lastAutoCorrectCommitted = null
                    }
                    service.commitText(" ")
                    surroundingContextDirty = true
                    clearStalePredictions()
                    maybeApplyEnglishAutoCaps()
                }
            }

            override fun onSpaceLongPress(pointerId: Int, lastY: Float) {
                when (NonaPrefs.getInstance().keyboard.spaceKeyLongPressBehavior.getValue()) {
                    SpaceLongPressBehavior.VoiceInput -> triggerVoiceEntry(
                        fromSpaceHold = true,
                        spacePointerId = pointerId,
                        spaceTouchY = lastY
                    )
                    SpaceLongPressBehavior.None -> {}
                    else -> InputMethodUtil.showPicker()
                }
            }

            override fun onSpaceSwipeCursor(steps: Int) {
                if (!lastSnapshot.composing) {
                    surroundingContextDirty = true
                    clearStalePredictions()
                    service.moveCursorBy(steps)
                }
            }

            override fun onUnlockLastSyllable() {
                keyboardView.discardTouchSupervisionSession()
                renderSnapshot(NonaEngineManager.unlockLastT9Syllable())
            }

            override fun onT9SyllableClick(option: T9SyllableOption) {
                keyboardView.discardTouchSupervisionSession()
                renderSnapshot(NonaEngineManager.lockT9Syllable(lastSnapshot.revision, option))
            }

            override fun onToggleNumberLayout() {
                if (emojiSearchActive) {
                    exitEmojiSearchMode(resetEngine = true)
                }
                if (lastSnapshot.composing) {
                    flushComposingBeforeDirectCommit(clearOnly = false)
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
                if (emojiSearchActive) {
                    emojiSearchRawEnglish = ""
                    val nextLayout = if (keyboardView.layoutKind == KeyboardCanvasView.LayoutKind.ENGLISH) {
                        lastChineseLayout
                    } else {
                        KeyboardCanvasView.LayoutKind.ENGLISH
                    }
                    setActiveLayout(nextLayout)
                    renderSnapshot(NonaEngineManager.reset())
                    return
                }
                if (lastSnapshot.composing) {
                    if (keyboardView.layoutKind == KeyboardCanvasView.LayoutKind.T9_ZH && lastSnapshot.candidates.isNotEmpty()) {
                        flushComposingBeforeDirectCommit(clearOnly = false)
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
                        } else if (!emojiSearchActive) {
                            commitTextDirect("'")
                        }
                    }
                    KeyboardCanvasView.LayoutKind.SHUANGPIN_ZH -> {
                        if (!lastSnapshot.composing) {
                            val all = ShuangpinSchemeOption.entries
                            val cur = NonaPrefs.getInstance().engine.shuangpinScheme.getValue()
                            val next = all[(cur.ordinal + 1) % all.size]
                            NonaPrefs.getInstance().engine.shuangpinScheme.setValue(next)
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
        val eng = NonaPrefs.getInstance().engine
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
        val prefs = NonaPrefs.getInstance()
        when (action) {
            QuickSettingsPanelView.ActionId.CYCLE_LAYOUT -> {
                val available = if (prefs.engine.enableShuangpin.getValue()) {
                    ChineseLayoutMode.entries
                } else {
                    listOf(ChineseLayoutMode.T9, ChineseLayoutMode.Qwerty)
                }
                val curIdx = available.indexOf(prefs.keyboard.chineseLayoutMode.getValue()).coerceAtLeast(0)
                val next = available[(curIdx + 1) % available.size]
                prefs.keyboard.chineseLayoutMode.setValue(next)
                syncLayoutFromPrefs()
                setActiveLayout(lastChineseLayout)
                showPanel(ActivePanel.KEYBOARD)
            }
            QuickSettingsPanelView.ActionId.CYCLE_OPENCC -> {
                lastQuickSettingsToggleMs = SystemClock.uptimeMillis()
                toggleOpenCcTraditional()
            }
            QuickSettingsPanelView.ActionId.VOICE -> triggerVoiceEntry(fromSpaceHold = false)
            QuickSettingsPanelView.ActionId.CLIPBOARD -> showPanel(ActivePanel.CLIPBOARD, "剪贴板与常用语")
            QuickSettingsPanelView.ActionId.TEXT_EDIT -> showPanel(ActivePanel.TEXT_EDIT, "文本编辑")
            QuickSettingsPanelView.ActionId.THEMES -> launchSettings("theme")
            QuickSettingsPanelView.ActionId.EXTERNAL_DICTS -> launchSettings("external_dicts")
            QuickSettingsPanelView.ActionId.USER_DICT -> launchSettings("user_dict")
            QuickSettingsPanelView.ActionId.TOGGLE_PREDICTION -> {
                lastQuickSettingsToggleMs = SystemClock.uptimeMillis()
                val p = prefs.engine.enablePrediction
                p.setValue(!p.getValue())
            }
            QuickSettingsPanelView.ActionId.TOGGLE_BORDER -> {
                lastQuickSettingsToggleMs = SystemClock.uptimeMillis()
                val p = ThemeManager.prefs.keyBorder
                p.setValue(!p.getValue())
            }
            QuickSettingsPanelView.ActionId.TOGGLE_T9_MIXED -> {
                lastQuickSettingsToggleMs = SystemClock.uptimeMillis()
                val p = prefs.engine.enableT9MixedEnglish
                p.setValue(!p.getValue())
            }
            QuickSettingsPanelView.ActionId.TOOLBAR_SETTINGS -> launchSettings("toolbar")
            QuickSettingsPanelView.ActionId.EMOJI -> showPanel(ActivePanel.SYMBOLS, "表情")
            QuickSettingsPanelView.ActionId.SWITCH_IME -> InputMethodUtil.showPicker()
            QuickSettingsPanelView.ActionId.MORE_SETTINGS -> launchSettings(null)
        }
    }

    private fun launchSettings(route: String?) {
        if (!UserManagerCompat.isUserUnlocked(context)) {
            Toast.makeText(context, "请先解锁屏幕后再打开设置", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (route != null) putExtra(MainActivity.EXTRA_SETTINGS_ROUTE, route)
        }
        runCatching {
            context.startActivity(intent)
            service.requestHideSelf(0)
        }.onFailure {
            Toast.makeText(context, "无法打开设置页面", Toast.LENGTH_SHORT).show()
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activeTouchPointerId = ev.getPointerId(0)
                lastTouchY = ev.y
                isPointerDown = true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (voiceHoldActive) {
                    // Swallow extra touches while holding Space for voice so keys underneath cannot fire
                    return true
                }
                val downIdx = ev.actionIndex
                activeTouchPointerId = ev.getPointerId(downIdx)
                lastTouchY = ev.getY(downIdx)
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
                if (voiceHoldActive) {
                    if (upPid == voiceHoldPointerId) {
                        val y = ev.getY(upIdx)
                        onVoiceHoldRelease(y - voiceHoldStartY, isSystemCancel = false)
                    }
                    return true
                }
                if (upPid == activeTouchPointerId) {
                    // Hand off to a remaining pointer if any so multi-touch stays tracked
                    val nextIdx = if (upIdx == 0 && ev.pointerCount > 1) 1 else 0
                    if (ev.pointerCount > 1 && nextIdx != upIdx) {
                        activeTouchPointerId = ev.getPointerId(nextIdx)
                        lastTouchY = ev.getY(nextIdx)
                    } else {
                        isPointerDown = false
                        activeTouchPointerId = MotionEvent.INVALID_POINTER_ID
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasCancel = ev.actionMasked == MotionEvent.ACTION_CANCEL
                isPointerDown = false
                if (voiceHoldActive) {
                    val idx = ev.findPointerIndex(voiceHoldPointerId)
                    val y = if (idx >= 0) ev.getY(idx) else lastTouchY
                    activeTouchPointerId = MotionEvent.INVALID_POINTER_ID
                    onVoiceHoldRelease(y - voiceHoldStartY, isSystemCancel = wasCancel)
                    return true
                }
                activeTouchPointerId = MotionEvent.INVALID_POINTER_ID
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun switchToSystemVoiceIme() {
        val preferred = NonaPrefs.getInstance().keyboard.preferredVoiceInput.getValue()
        val target = InputMethodUtil.findVoiceSubtype(preferred)
        if (target != null) {
            InputMethodUtil.switchInputMethod(service, target.first, target.second)
        } else {
            Toast.makeText(context, R.string.voice_input_not_enabled, Toast.LENGTH_SHORT).show()
            InputMethodUtil.showPicker()
        }
    }

    private fun triggerVoiceEntry(
        fromSpaceHold: Boolean = false,
        spacePointerId: Int = MotionEvent.INVALID_POINTER_ID,
        spaceTouchY: Float = lastTouchY
    ) {
        // Gate voice only on password fields (never silently block browser address/search bars)
        if (passwordField) return
        if (emojiSearchActive) {
            exitEmojiSearchMode(resetEngine = true)
        }
        val engine = NonaPrefs.getInstance().keyboard.voiceInputEngine.getValue()
        if (engine == VoiceInputEngine.SystemVoiceIme) {
            switchToSystemVoiceIme()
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
            flushComposingBeforeDirectCommit(clearOnly = false)
        }
        confirmPendingCommitLearning()
        renderSnapshot(NonaEngineManager.reset())

        // Keep keyboard visible (return from any sub-panel such as Quick Settings)
        if (activePanel != ActivePanel.KEYBOARD) {
            showPanel(ActivePanel.KEYBOARD)
        }
        keyboardView.clearPressedState()

        val hold = fromSpaceHold && isPointerDown
        voiceActive = true
        voiceHoldActive = hold
        voiceHoldPointerId = when {
            !hold -> MotionEvent.INVALID_POINTER_ID
            spacePointerId != MotionEvent.INVALID_POINTER_ID -> spacePointerId
            else -> activeTouchPointerId
        }
        voiceHoldStartY = if (hold && spacePointerId != MotionEvent.INVALID_POINTER_ID) {
            keyboardView.top.toFloat() + spaceTouchY
        } else {
            lastTouchY
        }
        voiceInCancelZone = false
        startInlineVoiceInput(triggeredByHold = hold)
    }

    private fun startInlineVoiceInput(triggeredByHold: Boolean) {
        val gen = ++voiceUiGeneration
        voiceLoadJob?.cancel()
        voiceFinishJob?.cancel()
        voiceFinishJob = null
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
            if (!voiceActive || gen != voiceUiGeneration) return@launch
            val refine = NonaPrefs.getInstance().keyboard.voiceTwoPassRefine.getValue()
            val runMode = LocalVoiceEngine.resolveRunMode(inv, refine)
            if (runMode == online.rayf.nonaime.input.voice.VoiceRunMode.Unavailable) {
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
            // Skip hotword export in incognito/sensitive fields so personal words don't leak into cache
            val hotwords = if (!sensitiveField && NonaPrefs.getInstance().keyboard.voiceHotwordsEnabled.getValue()) {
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
                        if (voiceActive && gen == voiceUiGeneration) applyVoiceStageUi(stage)
                    }
                },
                onPartial = { text ->
                    post {
                        if (voiceActive && !voiceFinishing && gen == voiceUiGeneration) {
                            if (text.isNotEmpty()) {
                                voiceHasSpeech = true
                                voiceComposingWritten = true
                                // Stream directly into host editor with composing underline (Gboard-style),
                                // applying active OpenCC Simplified/Traditional conversion seamlessly.
                                service.setComposingText(NonaEngineManager.convertOpenCc(text))
                            }
                        }
                    }
                },
                onLevel = { lvl ->
                    post {
                        if (voiceActive && gen == voiceUiGeneration) topBar.voiceWaveform.updateLevel(lvl)
                    }
                },
                onError = { msg ->
                    post {
                        if (!voiceActive || gen != voiceUiGeneration) return@post
                        stopVoiceTimer()
                        voiceHoldActive = false
                        voiceCurrentStage = VoiceEngineStage.Error
                        topBar.voiceWaveform.setAnimating(false)
                        topBar.showInlineVoice(status = msg, holding = false, missingModel = true)
                    }
                },
                onMaxDuration = {
                    post {
                        if (voiceActive && !voiceFinishing && gen == voiceUiGeneration) {
                            finishVoiceAndCommit()
                        }
                    }
                }
            )
            if (!voiceActive || gen != voiceUiGeneration) {
                if (id > 0L) LocalVoiceEngine.cancelSession(id)
                return@launch
            }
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

    private fun onVoiceHoldRelease(dyPx: Float, isSystemCancel: Boolean) {
        if (!voiceActive || !voiceHoldActive || voiceFinishing) return
        voiceHoldActive = false
        voiceHoldPointerId = MotionEvent.INVALID_POINTER_ID
        val cancelThreshold = -dp(64f)
        if (isSystemCancel || dyPx < cancelThreshold || voiceInCancelZone) {
            cancelVoiceIfRunning()
            return
        }
        val speechDetected = voiceHasSpeech || (voiceSessionId > 0L && LocalVoiceEngine.hasSpeechEnergy(voiceSessionId))
        if (!speechDetected || voiceSessionId <= 0L) {
            // Released before speaking (or while model is still loading): stay inline in hands-free listening mode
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
        ++voiceUiGeneration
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
        voiceFinishJob?.cancel()
        voiceFinishJob = null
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
        val gen = voiceUiGeneration
        voiceFinishing = true
        voiceHoldActive = false
        stopVoiceTimer()
        topBar.voiceWaveform.setAnimating(false)
        topBar.showInlineVoice(
            status = context.getString(R.string.voice_status_refining),
            holding = false,
            refining = true
        )
        voiceFinishJob?.cancel()
        voiceFinishJob = scope.launch {
            val res = withContext(Dispatchers.Default) {
                LocalVoiceEngine.finishSession(sid)
            }
            if (gen != voiceUiGeneration || !voiceActive) return@launch
            voiceSessionId = -1L
            val text = res.finalText
            if (text.isNotBlank()) {
                // Atomically replaces the live setComposingText draft with Pass 2 refined + punctuated text
                // converted to the active Simplified/Traditional variant.
                val displayCommit = NonaEngineManager.convertOpenCc(text)
                topBar.clearClipboardSuggestion()
                service.commitText(displayCommit)
                if (!sensitiveField && !passwordField) {
                    surroundingContextDirty = true
                } else {
                    NonaEngineManager.setSurroundingContext("")
                    surroundingContextDirty = false
                }
            } else if (voiceComposingWritten) {
                service.setComposingText("")
                service.finishComposingText()
            }
            voiceComposingWritten = false
            voiceFinishing = false
            voiceActive = false
            voiceFinishJob = null
            topBar.hideInlineVoice(lastSnapshot.candidates.isNotEmpty())
        }
    }

    private fun cancelVoiceIfRunning() {
        ++voiceUiGeneration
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
        voiceFinishJob?.cancel()
        voiceFinishJob = null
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
}
