package online.rayf.nonaime.input

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InlineSuggestionsRequest
import android.view.inputmethod.InlineSuggestionsResponse
import androidx.annotation.Keep
import androidx.annotation.RequiresApi
import androidx.core.view.ViewCompat
import androidx.lifecycle.lifecycleScope
import online.rayf.nonaime.data.LocalDiagLogger
import online.rayf.nonaime.data.elapsedMs
import online.rayf.nonaime.data.InputFeedbacks
import online.rayf.nonaime.data.clipboard.ClipboardManager
import online.rayf.nonaime.data.prefs.NonaPrefs
import online.rayf.nonaime.data.prefs.PrefGroup
import online.rayf.nonaime.data.theme.Theme
import online.rayf.nonaime.data.theme.ThemeManager
import online.rayf.nonaime.engine.NonaEngineManager
import online.rayf.nonaime.input.canvas.TextEditingPanelView
import online.rayf.nonaime.input.cursor.CursorTracker
import online.rayf.nonaime.input.voice.LocalVoiceEngine

class NonaInputMethodService : LifecycleInputMethodService() {

    private var lastFinishMs = 0L
    private var inputView: InputView? = null
    private var navBarManager = NavigationBarManager()
    private val cursorTracker = CursorTracker()
    private var isSelecting = false
    private var manualSelecting = false
    private var isPasswordField = false
    private var rawHostSelEnd = 0
    private var lastConfig: Configuration? = null
    private var pendingInlineResponse: Any? = null

    // Backspace glide-delete session state
    private var glideDeleteActive = false
    private var lastGlideEndMs = 0L
    private var glideBeforeText = ""
    private var glideSteps = IntArray(0)
    private var glideCurrentLen = 0
    private var glideHostAnchor = -1
    private var glideUsingHostSelection = false

    @Keep
    private val onThemeChangeListener = ThemeManager.OnThemeChangeListener { theme ->
        inputView?.post {
            inputView?.applyTheme(theme)
            if (updateNavigationBar(theme)) {
                inputView?.let { ViewCompat.requestApplyInsets(it) }
            }
        }
    }

    @Keep
    private val onClipboardChangeListener = ClipboardManager.OnClipboardUpdateListener { entry ->
        val clipPrefs = NonaPrefs.getInstance().clipboard
        if (clipPrefs.clipboardSuggestion.getValue()) {
            val masked = entry.sensitive && clipPrefs.clipboardMaskSensitive.getValue()
            val timeoutSec = clipPrefs.clipboardItemTimeout.getValue()
            inputView?.post {
                inputView?.showClipboardSuggestion(
                    rawText = entry.text,
                    displayText = if (masked) "••••••••" else entry.text,
                    timeoutSeconds = timeoutSec
                )
            }
        }
    }

    @Keep
    private val enginePrefListener = PrefGroup.OnChangeListener { key ->
        val eng = NonaPrefs.getInstance().engine
        inputView?.post {
            if (key == eng.enableShuangpin.key || key == eng.shuangpinScheme.key) {
                inputView?.syncLayoutFromPrefs()
            } else {
                inputView?.onEngineSettingChanged()
            }
        }
    }

    @Keep
    private val clipboardPrefListener = PrefGroup.OnChangeListener { _ ->
        inputView?.post {
            inputView?.refreshClipboardPrefState()
        }
    }

    @Keep
    private val categoryPrefListener = PrefGroup.OnChangeListener { key ->
        val prefs = NonaPrefs.getInstance()
        val kb = prefs.keyboard
        val sym = prefs.symbols
        val adv = prefs.advanced
        inputView?.post {
            val view = inputView ?: return@post
            when (key) {
                kb.chineseLayoutMode.key -> view.syncLayoutFromPrefs()
                kb.candidateHighlightFirst.key,
                kb.candidateBoldFirst.key -> view.onCandidateAppearanceChanged()
                kb.candidateEmojiMode.key -> view.onEngineSettingChanged()
                kb.toolbarItems.key -> view.topBar.rebuildIdleButtons()
                kb.flickUpSecondary.key,
                kb.keyPopupPreview.key -> view.keyboardView.refreshInteractionSettings()
                kb.keepLettersUppercase.key,
                sym.t9SideSymbols.key,
                sym.numberSideSymbols.key -> view.applyTheme(ThemeManager.activeTheme)
                kb.candidateFontSize.key,
                kb.keyboardHeightPercent.key,
                kb.keyboardHeightPercentLandscape.key,
                kb.keyboardSidePadding.key,
                kb.keyboardSidePaddingLandscape.key,
                kb.keyboardBottomPadding.key,
                kb.keyboardBottomPaddingLandscape.key -> {
                    view.applyTheme(ThemeManager.activeTheme)
                    view.updateKeyboardPaddingAndHeight()
                }
                adv.ignoreSystemWindowInsets.key -> {
                    ViewCompat.requestApplyInsets(view)
                }
                else -> {}
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        lastConfig = Configuration(resources.configuration)
        ThemeManager.addOnChangedListener(onThemeChangeListener)
        ClipboardManager.addOnUpdateListener(onClipboardChangeListener)
        val prefs = NonaPrefs.getInstance()
        prefs.engine.registerOnChangeListener(enginePrefListener)
        prefs.keyboard.registerOnChangeListener(categoryPrefListener)
        prefs.clipboard.registerOnChangeListener(clipboardPrefListener)
        prefs.symbols.registerOnChangeListener(categoryPrefListener)
        prefs.advanced.registerOnChangeListener(categoryPrefListener)
    }

    override fun onDestroy() {
        ThemeManager.removeOnChangedListener(onThemeChangeListener)
        ClipboardManager.removeOnUpdateListener(onClipboardChangeListener)
        val prefs = NonaPrefs.getInstance()
        prefs.engine.unregisterOnChangeListener(enginePrefListener)
        prefs.keyboard.unregisterOnChangeListener(categoryPrefListener)
        prefs.clipboard.unregisterOnChangeListener(clipboardPrefListener)
        prefs.symbols.unregisterOnChangeListener(categoryPrefListener)
        prefs.advanced.unregisterOnChangeListener(categoryPrefListener)
        inputView?.onFinishInput()
        NonaEngineManager.flushUserStore("destroy")
        LocalVoiceEngine.unloadIfIdle("service_destroy")
        super.onDestroy()
    }

    // Match v0.1: never enter Android's fullscreen ExtractEditText mode in landscape
    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onCreateInputView(): View {
        this.inputView?.onFinishInput()
        val view = InputView(this, this, lifecycleScope)
        inputView = view
        updateNavigationBar(ThemeManager.activeTheme)
        return view
    }

    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        val view = inputView ?: return
        if (view.height <= 0) return
        val keyboardTop = view.keyboardTopInWindow()
        // Match v0.1: anchor content & touchable insets to the keyboard container top so
        // the translucent left-docked preedit tab floats cleanly over the host app without layout jumps
        // and taps to the right of the tab pass straight through to the host app.
        outInsets.contentTopInsets = keyboardTop
        outInsets.visibleTopInsets = keyboardTop
        outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_VISIBLE
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        val start = System.nanoTime()
        val now = SystemClock.elapsedRealtime()
        val gap = if (lastFinishMs == 0L) 0.0 else (now - lastFinishMs) / 1000.0
        lastFinishMs = 0L
        super.onStartInputView(info, restarting)
        InputFeedbacks.syncSystemPrefsAsync()
        NonaEngineManager.warmupAsync("start_input")
        manualSelecting = false
        setTextSelecting(false)
        val initStart = info?.initialSelStart?.coerceAtLeast(0) ?: 0
        val initEnd = info?.initialSelEnd?.coerceAtLeast(0) ?: initStart
        rawHostSelEnd = initEnd
        cursorTracker.resetTo(initStart, initEnd)
        val view = inputView ?: return

        val inputType = info?.inputType ?: 0
        val cls = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        val imeOptions = info?.imeOptions ?: 0

        val isPassword = cls == InputType.TYPE_CLASS_TEXT && (
            variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            ) || (cls == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        isPasswordField = isPassword

        val isEmailOrUri = cls == InputType.TYPE_CLASS_TEXT && (
            variation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
                variation == InputType.TYPE_TEXT_VARIATION_EMAIL_SUBJECT ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS ||
                variation == InputType.TYPE_TEXT_VARIATION_URI
            )

        val noPersonalized = (imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
        val isSensitive = info == null || isPassword || isEmailOrUri || noPersonalized

        val preferNumber = cls == InputType.TYPE_CLASS_NUMBER || cls == InputType.TYPE_CLASS_PHONE
        val preferEnglish = isPassword || isEmailOrUri

        val enterLabel = resolveEnterActionLabel(info)
        val ipc = System.nanoTime()
        val surrounding = if (!isSensitive) {
            readSurroundingContextBeforeCursor()
        } else {
            ""
        }

        val ipcMs = elapsedMs(ipc)
        view.onStartInput(
            startMs = now,
            idleGapSec = gap,
            isSensitive = isSensitive,
            isPassword = isPassword,
            preferEnglish = preferEnglish,
            preferNumber = preferNumber,
            restarting = restarting,
            enterActionLabel = enterLabel,
            surroundingBefore = surrounding,
            editorPackage = info?.packageName,
            editorFieldId = info?.fieldId ?: 0
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val pending = pendingInlineResponse as? InlineSuggestionsResponse
            if (pending != null) {
                pendingInlineResponse = null
                view.onInlineSuggestionsResponse(pending)
            }
        }
        updateNavigationBar(ThemeManager.activeTheme)
        LocalDiagLogger.logPerf("start_input", elapsedMs(start), "surrounding_ipc_ms" to ipcMs,
            "idle_gap_sec" to gap, "restarting" to restarting, "mode" to NonaEngineManager.currentInputMode,
            "fuzzy_bits" to NonaEngineManager.currentFuzzyBits)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    override fun onCreateInlineSuggestionsRequest(uiExtras: Bundle): InlineSuggestionsRequest? {
        if (!NonaPrefs.getInstance().keyboard.inlineSuggestions.getValue()) {
            return null
        }
        pendingInlineResponse = null
        InlineAutofillHelper.cancelPendingInflations()
        inputView?.clearInlineSuggestions()
        return InlineAutofillHelper.createRequest(this, ThemeManager.activeTheme)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    override fun onInlineSuggestionsResponse(response: InlineSuggestionsResponse): Boolean {
        if (!NonaPrefs.getInstance().keyboard.inlineSuggestions.getValue()) {
            return false
        }
        val view = inputView
        return if (view != null) {
            pendingInlineResponse = null
            view.onInlineSuggestionsResponse(response)
        } else {
            pendingInlineResponse = response
            true
        }
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        rawHostSelEnd = newSelEnd.coerceAtLeast(0)
        if (glideDeleteActive) {
            cursorTracker.consume(newSelStart, newSelEnd)
            return
        }
        val nowMs = SystemClock.uptimeMillis()
        var matchedOwn = false
        if (!NonaPrefs.getInstance().advanced.ignoreSystemCursor.getValue()) {
            matchedOwn = cursorTracker.onHostSelectionUpdate(
                oldSelStart = oldSelStart,
                oldSelEnd = oldSelEnd,
                newSelStart = newSelStart,
                newSelEnd = newSelEnd,
                candidatesStart = candidatesStart,
                candidatesEnd = candidatesEnd,
                nowMs = nowMs
            )
            if (oldSelStart != newSelStart || oldSelEnd != newSelEnd) {
                inputView?.onExternalCursorJump(fromOwnCommit = matchedOwn)
            }
        }
        // Sync text-editing selection state with host editor while ignoring transient own glide-delete selections
        val recentGlide = lastGlideEndMs > 0L && (nowMs - lastGlideEndMs) in 0L..250L
        val hasSelection = newSelStart != newSelEnd
        if (!hasSelection && isSelecting && oldSelStart != oldSelEnd && !manualSelecting) {
            setTextSelecting(false)
        } else if (hasSelection && !isSelecting && !matchedOwn && !recentGlide) {
            setTextSelecting(true)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && event != null && event.repeatCount == 0 &&
            inputView?.canHandleBackKey() == true
        ) {
            event.startTracking()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && event != null && event.isTracking && !event.isCanceled) {
            if (inputView?.handleBackKey() == true) {
                return true
            }
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        cancelGlideDelete()
        isPasswordField = false
        pendingInlineResponse = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            InlineAutofillHelper.cancelPendingInflations()
        }
        manualSelecting = false
        setTextSelecting(false)
        inputView?.onFinishInput()
        lastFinishMs = SystemClock.elapsedRealtime()
        NonaEngineManager.flushUserStoreAsync("finish_input")
        super.onFinishInputView(finishingInput)
    }

    override fun onFinishInput() {
        cancelGlideDelete()
        isPasswordField = false
        pendingInlineResponse = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            InlineAutofillHelper.cancelPendingInflations()
        }
        manualSelecting = false
        setTextSelecting(false)
        inputView?.onFinishInput()
        super.onFinishInput()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        val diff = lastConfig?.diff(newConfig) ?: 0
        lastConfig = Configuration(newConfig)
        // Match v0.1: avoid calling super.onConfigurationChanged on UI_MODE/KEYBOARD changes so
        // Android does not recreate InputView mid-session when dark mode or hardware keyboard changes.
        val skipSuperMask = ActivityInfo.CONFIG_UI_MODE or
            ActivityInfo.CONFIG_KEYBOARD or
            ActivityInfo.CONFIG_KEYBOARD_HIDDEN
        if (diff == 0 || (diff and skipSuperMask.inv()) != 0) {
            super.onConfigurationChanged(newConfig)
        }
        // Orientation / screen size change refreshes theme & geometry cleanly
        inputView?.post {
            inputView?.applyTheme(ThemeManager.activeTheme)
            updateNavigationBar(ThemeManager.activeTheme)
            inputView?.let { ViewCompat.requestApplyInsets(it) }
        }
    }

    private fun updateNavigationBar(theme: Theme): Boolean {
        val w = window?.window ?: return false
        return runCatching {
            navBarManager.evaluate(w, isVirtualKeyboard = true)
        }.getOrDefault(false)
    }

    private fun resolveEnterActionLabel(info: EditorInfo?): String {
        val opts = info?.imeOptions ?: 0
        if ((opts and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0) return "换行"
        val customLabel = info?.actionLabel?.toString()?.trim()
        if (!customLabel.isNullOrEmpty() && customLabel.length <= 4) {
            return customLabel
        }
        return when (opts and EditorInfo.IME_MASK_ACTION) {
            EditorInfo.IME_ACTION_GO -> "前往"
            EditorInfo.IME_ACTION_SEARCH -> "搜索"
            EditorInfo.IME_ACTION_SEND -> "发送"
            EditorInfo.IME_ACTION_NEXT -> "下一项"
            EditorInfo.IME_ACTION_DONE -> "完成"
            else -> "换行"
        }
    }

    fun isTextSelecting(): Boolean = isSelecting

    // InputView normalizes the host window and local commits with the same limit.
    fun readSurroundingContextBeforeCursor(): String =
        peekTextBeforeCursor(SurroundingContextExtractor.COMMITTED_TAIL_CHARS)

    fun peekCharBeforeCursor(): Char? = runCatching {
        currentInputConnection?.getTextBeforeCursor(1, 0)?.firstOrNull()
    }.getOrNull()

    fun peekTextBeforeCursor(maxChars: Int): String = runCatching {
        currentInputConnection?.getTextBeforeCursor(maxChars, 0)?.toString()
    }.getOrNull().orEmpty()

    fun shouldAutoCapitalizeEnglish(): Boolean {
        val info = currentInputEditorInfo ?: return false
        val ic = currentInputConnection ?: return false
        val inputType = info.inputType
        val cls = inputType and InputType.TYPE_MASK_CLASS
        if (cls != InputType.TYPE_CLASS_TEXT) return false
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        if (variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
            variation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS ||
            variation == InputType.TYPE_TEXT_VARIATION_URI ||
            variation == InputType.TYPE_TEXT_VARIATION_FILTER
        ) {
            return false
        }
        val explicitCaps = inputType and (
            InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or
                InputType.TYPE_TEXT_FLAG_CAP_WORDS or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            )
        val reqModes = if (explicitCaps != 0) explicitCaps else InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        return runCatching { ic.getCursorCapsMode(reqModes) != 0 }.getOrDefault(false)
    }

    fun replaceBeforeCursor(deleteChars: Int, replacement: String) {
        val ic = currentInputConnection ?: return
        val del = deleteChars.coerceAtLeast(0)
        val now = SystemClock.uptimeMillis()
        val base = (cursorTracker.latest.start - del).coerceAtLeast(0)
        cursorTracker.onDelete(now)
        cursorTracker.predict(base, base)
        if (replacement.isNotEmpty()) {
            cursorTracker.onCommitText(replacement.length, now)
        }
        ic.beginBatchEdit()
        try {
            if (del > 0) {
                ic.deleteSurroundingText(del, 0)
            }
            if (replacement.isNotEmpty()) {
                ic.commitText(replacement, 1)
            }
        } finally {
            ic.endBatchEdit()
        }
    }

    private fun resetGlideDeleteState() {
        glideDeleteActive = false
        glideBeforeText = ""
        glideSteps = IntArray(0)
        glideCurrentLen = 0
        glideHostAnchor = -1
        glideUsingHostSelection = false
    }

    fun beginGlideDeleteSession(): Boolean {
        if (isPasswordField) return false
        val ic = currentInputConnection ?: return false
        val existingSel = runCatching { ic.getSelectedText(0) }.getOrNull()
        if (!existingSel.isNullOrEmpty()) return false
        val before = runCatching { ic.getTextBeforeCursor(160, 0)?.toString() }.getOrNull().orEmpty()
        if (before.isEmpty()) return false
        val steps = SmartPunctuation.computeBackwardDeletionSteps(before, maxSteps = 32)
        if (steps.isEmpty()) return false

        val anchor = when {
            rawHostSelEnd > 0 -> rawHostSelEnd
            cursorTracker.latest.end > 0 -> cursorTracker.latest.end
            else -> {
                val req = ExtractedTextRequest().apply {
                    hintMaxChars = 1
                    hintMaxLines = 1
                }
                val extracted = runCatching { ic.getExtractedText(req, 0) }.getOrNull()
                if (extracted != null && extracted.selectionEnd >= 0 && extracted.selectionStart == extracted.selectionEnd) {
                    extracted.startOffset.coerceAtLeast(0) + extracted.selectionEnd
                } else {
                    -1
                }
            }
        }
        glideDeleteActive = true
        glideBeforeText = before
        glideSteps = steps
        glideCurrentLen = 0
        glideHostAnchor = anchor
        glideUsingHostSelection = anchor >= 0
        return true
    }

    fun updateGlideDeleteSteps(steps: Int): String? {
        if (!glideDeleteActive && !beginGlideDeleteSession()) {
            return null
        }
        var delLen = if (steps <= 0 || glideSteps.isEmpty()) {
            0
        } else {
            glideSteps[(steps - 1).coerceIn(0, glideSteps.lastIndex)]
        }
        if (glideUsingHostSelection && glideHostAnchor >= 0) {
            delLen = delLen.coerceAtMost(glideHostAnchor)
        }
        delLen = delLen.coerceAtMost(glideBeforeText.length)
        if (delLen != glideCurrentLen) {
            glideCurrentLen = delLen
            if (glideUsingHostSelection && glideHostAnchor >= delLen) {
                val start = glideHostAnchor - delLen
                cursorTracker.predict(start, glideHostAnchor)
                runCatching { currentInputConnection?.setSelection(start, glideHostAnchor) }
            }
        }
        return if (glideCurrentLen > 0) glideBeforeText.takeLast(glideCurrentLen) else ""
    }

    fun commitGlideDelete(): String? {
        if (!glideDeleteActive) return null
        val ic = currentInputConnection
        val delLen = glideCurrentLen
        val deleted = if (delLen > 0 && delLen <= glideBeforeText.length) {
            glideBeforeText.takeLast(delLen)
        } else {
            ""
        }
        val usedSel = glideUsingHostSelection && glideHostAnchor >= delLen
        val anchor = glideHostAnchor
        lastGlideEndMs = SystemClock.uptimeMillis()
        resetGlideDeleteState()
        if (ic == null || deleted.isEmpty()) {
            if (ic != null && usedSel && anchor >= 0) {
                cursorTracker.predict(anchor, anchor)
                runCatching { ic.setSelection(anchor, anchor) }
            }
            return null
        }
        val now = SystemClock.uptimeMillis()
        val nextPos = if (anchor >= delLen) anchor - delLen else (cursorTracker.latest.start - delLen).coerceAtLeast(0)
        cursorTracker.onDelete(now)
        cursorTracker.predict(nextPos, nextPos)
        val selectedText = if (usedSel) runCatching { ic.getSelectedText(0) }.getOrNull() else null
        if (!selectedText.isNullOrEmpty() && selectedText.length == delLen) {
            ic.commitText("", 1)
        } else {
            if (usedSel && anchor >= 0) {
                runCatching { ic.setSelection(anchor, anchor) }
            }
            ic.deleteSurroundingText(delLen, 0)
        }
        return deleted
    }

    fun cancelGlideDelete() {
        if (!glideDeleteActive) return
        val usedSel = glideUsingHostSelection && glideHostAnchor >= 0
        val anchor = glideHostAnchor
        lastGlideEndMs = SystemClock.uptimeMillis()
        resetGlideDeleteState()
        if (usedSel) {
            cursorTracker.predict(anchor, anchor)
            runCatching { currentInputConnection?.setSelection(anchor, anchor) }
        }
    }

    private fun setTextSelecting(active: Boolean) {
        if (isSelecting != active) {
            isSelecting = active
            inputView?.onSelectionStateChanged(active)
        }
    }

    fun commitText(text: String) {
        cursorTracker.onCommitText(text.length, SystemClock.uptimeMillis())
        currentInputConnection?.commitText(text, 1)
    }

    fun setComposingText(text: String) {
        cursorTracker.onSetComposingText(text.length, SystemClock.uptimeMillis())
        currentInputConnection?.setComposingText(text, 1)
    }

    fun finishComposingText() {
        cursorTracker.onFinishComposingText(SystemClock.uptimeMillis())
        currentInputConnection?.finishComposingText()
    }

    fun sendBackspaceKey() {
        val ic = currentInputConnection ?: return
        val mayHaveSelection = isSelecting || cursorTracker.latest.start != cursorTracker.latest.end
        manualSelecting = false
        setTextSelecting(false)
        val selected = if (mayHaveSelection) ic.getSelectedText(0) else null
        if (!selected.isNullOrEmpty()) {
            val pos = minOf(cursorTracker.latest.start, cursorTracker.latest.end)
            cursorTracker.predict(pos, pos)
            ic.commitText("", 1)
        } else {
            val before = runCatching { ic.getTextBeforeCursor(2, 0) }.getOrNull()
            val delLen = if (before != null && before.length >= 2 &&
                Character.isLowSurrogate(before[before.length - 1]) &&
                Character.isHighSurrogate(before[before.length - 2])
            ) 2 else 1
            val next = (cursorTracker.latest.start - delLen).coerceAtLeast(0)
            cursorTracker.onDelete(SystemClock.uptimeMillis())
            cursorTracker.predict(next, next)
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
        }
    }

    fun sendEnterKey() {
        val ic = currentInputConnection ?: return
        val info = currentInputEditorInfo
        val inputType = info?.inputType ?: InputType.TYPE_NULL
        val opts = info?.imeOptions ?: 0
        if (inputType != InputType.TYPE_NULL && (opts and EditorInfo.IME_FLAG_NO_ENTER_ACTION) == 0) {
            val actionId = info?.actionId ?: 0
            if (actionId != 0) {
                if (ic.performEditorAction(actionId)) return
            }
            val action = opts and EditorInfo.IME_MASK_ACTION
            if (action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
                if (ic.performEditorAction(action)) return
            }
        }
        cursorTracker.predictOffset(1)
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
    }

    fun sendCtrlKey(keyCode: Int) {
        val ic = currentInputConnection ?: return
        val now = android.os.SystemClock.uptimeMillis()
        ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, KeyEvent.META_CTRL_ON))
        ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, KeyEvent.META_CTRL_ON))
    }

    fun sendRedoKey() {
        val ic = currentInputConnection ?: return
        val now = android.os.SystemClock.uptimeMillis()
        val meta = KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON
        ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_Z, 0, meta))
        ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_Z, 0, meta))
    }

    fun moveCursorBy(delta: Int) {
        val ic = currentInputConnection ?: return
        val step = if (delta > 0) 1 else -1
        val keyCode = if (delta > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
        val count = kotlin.math.abs(delta).coerceAtMost(20)
        repeat(count) {
            val next = (cursorTracker.latest.end + step).coerceAtLeast(0)
            cursorTracker.predict(next, next)
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        }
    }

    fun handleTextEditAction(action: TextEditingPanelView.EditAction) {
        val ic = currentInputConnection ?: return
        val meta = if (isSelecting) KeyEvent.META_SHIFT_ON else 0
        fun sendNav(kc: Int) {
            val now = android.os.SystemClock.uptimeMillis()
            ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, kc, 0, meta))
            ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, kc, 0, meta))
        }
        when (action) {
            TextEditingPanelView.EditAction.UP -> sendNav(KeyEvent.KEYCODE_DPAD_UP)
            TextEditingPanelView.EditAction.DOWN -> sendNav(KeyEvent.KEYCODE_DPAD_DOWN)
            TextEditingPanelView.EditAction.LEFT -> sendNav(KeyEvent.KEYCODE_DPAD_LEFT)
            TextEditingPanelView.EditAction.RIGHT -> sendNav(KeyEvent.KEYCODE_DPAD_RIGHT)
            TextEditingPanelView.EditAction.HOME -> sendNav(KeyEvent.KEYCODE_MOVE_HOME)
            TextEditingPanelView.EditAction.END -> sendNav(KeyEvent.KEYCODE_MOVE_END)
            TextEditingPanelView.EditAction.SELECT_TOGGLE -> {
                if (isSelecting) {
                    // Collapse active selection back to raw host cursor end (works even when ignoreSystemCursor=true)
                    val end = rawHostSelEnd.coerceAtLeast(0)
                    ic.setSelection(end, end)
                    manualSelecting = false
                    setTextSelecting(false)
                } else {
                    manualSelecting = true
                    setTextSelecting(true)
                }
            }
            TextEditingPanelView.EditAction.SELECT_ALL -> {
                ic.performContextMenuAction(android.R.id.selectAll)
                manualSelecting = false
                setTextSelecting(true)
            }
            TextEditingPanelView.EditAction.COPY -> {
                ic.performContextMenuAction(android.R.id.copy)
                manualSelecting = false
                setTextSelecting(false)
            }
            TextEditingPanelView.EditAction.CUT -> {
                ic.performContextMenuAction(android.R.id.cut)
                manualSelecting = false
                setTextSelecting(false)
            }
            TextEditingPanelView.EditAction.PASTE -> {
                ic.performContextMenuAction(android.R.id.paste)
                manualSelecting = false
                setTextSelecting(false)
            }
            TextEditingPanelView.EditAction.BACKSPACE -> sendBackspaceKey()
        }
    }
}
