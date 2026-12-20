package org.fcitx.fcitx5.android.input

import android.content.res.Configuration
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.annotation.Keep
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.data.InputFeedbacks
import org.fcitx.fcitx5.android.data.clipboard.ClipboardManager
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceProvider
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.engine.NonaEngineManager
import org.fcitx.fcitx5.android.input.canvas.TextEditingPanelView
import org.fcitx.fcitx5.android.input.voice.LocalVoiceEngine

class FcitxInputMethodService : LifecycleInputMethodService() {

    private var inputView: InputView? = null
    private var navBarManager = NavigationBarManager()
    private var isSelecting = false
    private var lastSelfCommitMs = 0L

    @Keep
    private val onThemeChangeListener = ThemeManager.OnThemeChangeListener { theme ->
        inputView?.post {
            inputView?.applyTheme(theme)
            updateNavigationBar(theme)
        }
    }

    @Keep
    private val onClipboardChangeListener = ClipboardManager.OnClipboardUpdateListener { entry ->
        val clipPrefs = AppPrefs.getInstance().clipboard
        if (clipPrefs.clipboardSuggestion.getValue()) {
            val masked = entry.sensitive && clipPrefs.clipboardMaskSensitive.getValue()
            val timeoutSec = clipPrefs.clipboardItemTimeout.getValue()
            inputView?.post {
                inputView?.showClipboardSuggestion(
                    rawText = entry.text,
                    displayText = if (masked) "••••••" else entry.text,
                    timeoutSeconds = timeoutSec
                )
            }
        }
    }

    @Keep
    private val categoryPrefListener = ManagedPreferenceProvider.OnChangeListener { _ ->
        inputView?.post {
            inputView?.syncLayoutFromPrefs()
            inputView?.applyTheme(ThemeManager.activeTheme)
            updateNavigationBar(ThemeManager.activeTheme)
        }
    }

    override fun onCreate() {
        super.onCreate()
        InputFeedbacks.syncSystemPrefs()
        NonaEngineManager.ensureInitialized(applicationContext)
        ThemeManager.addOnChangedListener(onThemeChangeListener)
        ClipboardManager.addOnUpdateListener(onClipboardChangeListener)
        val prefs = AppPrefs.getInstance()
        prefs.engine.registerOnChangeListener(categoryPrefListener)
        prefs.keyboard.registerOnChangeListener(categoryPrefListener)
        prefs.symbols.registerOnChangeListener(categoryPrefListener)
        prefs.advanced.registerOnChangeListener(categoryPrefListener)
        ThemeManager.prefs.registerOnChangeListener(categoryPrefListener)
    }

    override fun onDestroy() {
        ThemeManager.removeOnChangedListener(onThemeChangeListener)
        ClipboardManager.removeOnUpdateListener(onClipboardChangeListener)
        val prefs = AppPrefs.getInstance()
        prefs.engine.unregisterOnChangeListener(categoryPrefListener)
        prefs.keyboard.unregisterOnChangeListener(categoryPrefListener)
        prefs.symbols.unregisterOnChangeListener(categoryPrefListener)
        prefs.advanced.unregisterOnChangeListener(categoryPrefListener)
        ThemeManager.prefs.unregisterOnChangeListener(categoryPrefListener)
        NonaEngineManager.flushUserStore()
        LocalVoiceEngine.unloadIfIdle("service_destroy")
        super.onDestroy()
    }

    override fun onCreateInputView(): View {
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
        isSelecting = false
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
            runCatching {
                SurroundingContextExtractor.extractBeforeCursor(currentInputConnection)
            }.getOrDefault("")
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
        if (!AppPrefs.getInstance().advanced.ignoreSystemCursor.getValue()) {
            if (oldSelStart != newSelStart || oldSelEnd != newSelEnd) {
                val fromOwnCommit = (android.os.SystemClock.uptimeMillis() - lastSelfCommitMs) < 350L
                inputView?.onExternalCursorJump(fromOwnCommit)
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && inputView?.handleBackKey() == true) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        isSelecting = false
        inputView?.onFinishInput()
        lifecycleScope.launch(Dispatchers.IO) {
            NonaEngineManager.flushUserStore()
        }
        super.onFinishInputView(finishingInput)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        ThemeManager.onSystemPlatteChange(newConfig)
        inputView?.applyTheme(ThemeManager.activeTheme)
        updateNavigationBar(ThemeManager.activeTheme)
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
        return when (opts and EditorInfo.IME_MASK_ACTION) {
            EditorInfo.IME_ACTION_GO -> "前往"
            EditorInfo.IME_ACTION_SEARCH -> "搜索"
            EditorInfo.IME_ACTION_SEND -> "发送"
            EditorInfo.IME_ACTION_NEXT -> "下一项"
            EditorInfo.IME_ACTION_DONE -> "完成"
            else -> "换行"
        }
    }

    fun commitText(text: String) {
        lastSelfCommitMs = android.os.SystemClock.uptimeMillis()
        currentInputConnection?.commitText(text, 1)
    }

    fun setComposingText(text: String) {
        lastSelfCommitMs = android.os.SystemClock.uptimeMillis()
        currentInputConnection?.setComposingText(text, 1)
    }

    fun finishComposingText() {
        lastSelfCommitMs = android.os.SystemClock.uptimeMillis()
        currentInputConnection?.finishComposingText()
    }

    fun sendBackspaceKey() {
        val ic = currentInputConnection ?: return
        val selected = ic.getSelectedText(0)
        if (!selected.isNullOrEmpty()) {
            ic.commitText("", 1)
        } else {
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
        }
    }

    fun sendEnterKey() {
        val ic = currentInputConnection ?: return
        val info = currentInputEditorInfo
        val opts = info?.imeOptions ?: 0
        val action = opts and EditorInfo.IME_MASK_ACTION
        if ((opts and EditorInfo.IME_FLAG_NO_ENTER_ACTION) == 0 &&
            action != EditorInfo.IME_ACTION_NONE &&
            action != EditorInfo.IME_ACTION_UNSPECIFIED
        ) {
            if (ic.performEditorAction(action)) return
        }
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
    }

    fun sendCtrlKey(keyCode: Int) {
        val ic = currentInputConnection ?: return
        val now = android.os.SystemClock.uptimeMillis()
        ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, KeyEvent.META_CTRL_ON))
        ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, KeyEvent.META_CTRL_ON))
    }

    fun moveCursorBy(delta: Int) {
        val ic = currentInputConnection ?: return
        val keyCode = if (delta > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
        val count = kotlin.math.abs(delta).coerceAtMost(20)
        repeat(count) {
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
            TextEditingPanelView.EditAction.SELECT_TOGGLE -> isSelecting = !isSelecting
            TextEditingPanelView.EditAction.SELECT_ALL -> ic.performContextMenuAction(android.R.id.selectAll)
            TextEditingPanelView.EditAction.COPY -> ic.performContextMenuAction(android.R.id.copy)
            TextEditingPanelView.EditAction.CUT -> ic.performContextMenuAction(android.R.id.cut)
            TextEditingPanelView.EditAction.PASTE -> ic.performContextMenuAction(android.R.id.paste)
            TextEditingPanelView.EditAction.BACKSPACE -> sendBackspaceKey()
        }
    }
}
