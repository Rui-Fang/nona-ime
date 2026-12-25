package online.rayf.nonaime.input

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.SystemClock
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.annotation.Keep
import androidx.core.view.ViewCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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

    private var inputView: InputView? = null
    private var navBarManager = NavigationBarManager()
    private val cursorTracker = CursorTracker()
    private var isSelecting = false
    private var manualSelecting = false
    private var rawHostSelEnd = 0
    private var lastConfig: Configuration? = null

    @Keep
    private val onThemeChangeListener = ThemeManager.OnThemeChangeListener { theme ->
        inputView?.post {
            inputView?.applyTheme(theme)
            updateNavigationBar(theme)
            inputView?.let { ViewCompat.requestApplyInsets(it) }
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
    private val enginePrefListener = PrefGroup.OnChangeListener { _ ->
        inputView?.post {
            inputView?.syncLayoutFromPrefs()
        }
    }

    @Keep
    private val clipboardPrefListener = PrefGroup.OnChangeListener { _ ->
        inputView?.post {
            inputView?.refreshClipboardPrefState()
        }
    }

    @Keep
    private val categoryPrefListener = PrefGroup.OnChangeListener { _ ->
        inputView?.post {
            inputView?.syncLayoutFromPrefs()
            inputView?.applyTheme(ThemeManager.activeTheme)
            updateNavigationBar(ThemeManager.activeTheme)
            inputView?.let { ViewCompat.requestApplyInsets(it) }
        }
    }

    override fun onCreate() {
        super.onCreate()
        lastConfig = Configuration(resources.configuration)
        InputFeedbacks.syncSystemPrefs()
        NonaEngineManager.ensureInitialized(applicationContext)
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
        NonaEngineManager.flushUserStore()
        LocalVoiceEngine.unloadIfIdle("service_destroy")
        super.onDestroy()
    }

    // Match v0.1: never enter Android's fullscreen ExtractEditText mode in landscape
    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onCreateInputView(): View {
        this.inputView?.onFinishInput()
        NonaEngineManager.ensureInitialized(applicationContext)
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
        super.onStartInputView(info, restarting)
        InputFeedbacks.syncSystemPrefs()
        NonaEngineManager.ensureInitialized(applicationContext)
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

        val isEmailOrUri = cls == InputType.TYPE_CLASS_TEXT && (
            variation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS ||
                variation == InputType.TYPE_TEXT_VARIATION_URI
            )

        val noPersonalized = (imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
        val isSensitive = isPassword || isEmailOrUri || noPersonalized

        val preferNumber = cls == InputType.TYPE_CLASS_NUMBER || cls == InputType.TYPE_CLASS_PHONE
        val preferEnglish = isPassword || isEmailOrUri

        val enterLabel = resolveEnterActionLabel(info)
        val surrounding = if (!isSensitive) {
            readSurroundingContextBeforeCursor()
        } else {
            ""
        }

        view.onStartInput(
            isSensitive = isSensitive,
            isPassword = isPassword,
            preferEnglish = preferEnglish,
            preferNumber = preferNumber,
            restarting = restarting,
            enterActionLabel = enterLabel,
            surroundingBefore = surrounding
        )
        updateNavigationBar(ThemeManager.activeTheme)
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
        // Sync text-editing selection state with host editor while preserving manual Shift-toggle across anchor crossings
        val hasSelection = newSelStart != newSelEnd
        if (!hasSelection && isSelecting && oldSelStart != oldSelEnd && !manualSelecting) {
            setTextSelecting(false)
        } else if (hasSelection && !isSelecting) {
            setTextSelecting(true)
        }
        if (!NonaPrefs.getInstance().advanced.ignoreSystemCursor.getValue()) {
            val matchedOwn = cursorTracker.onHostSelectionUpdate(
                oldSelStart = oldSelStart,
                oldSelEnd = oldSelEnd,
                newSelStart = newSelStart,
                newSelEnd = newSelEnd,
                candidatesStart = candidatesStart,
                candidatesEnd = candidatesEnd,
                nowMs = SystemClock.uptimeMillis()
            )
            if (oldSelStart != newSelStart || oldSelEnd != newSelEnd) {
                inputView?.onExternalCursorJump(fromOwnCommit = matchedOwn)
            }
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
        manualSelecting = false
        setTextSelecting(false)
        inputView?.onFinishInput()
        lifecycleScope.launch(Dispatchers.IO) {
            NonaEngineManager.flushUserStore()
        }
        super.onFinishInputView(finishingInput)
    }

    override fun onFinishInput() {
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

    private fun updateNavigationBar(theme: Theme) {
        val w = window?.window ?: return
        runCatching {
            navBarManager.evaluate(w, isVirtualKeyboard = true)
        }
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

    fun readSurroundingContextBeforeCursor(): String = runCatching {
        SurroundingContextExtractor.extractContextBeforeCursor(currentInputConnection)
    }.getOrDefault("")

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
