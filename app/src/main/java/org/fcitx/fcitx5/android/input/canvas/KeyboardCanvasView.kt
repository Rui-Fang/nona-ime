package org.fcitx.fcitx5.android.input.canvas

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.SparseArray
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import org.fcitx.fcitx5.android.data.InputFeedbacks
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.engine.T9SyllableOption
import org.fcitx.fcitx5.android.input.keyboard.SidePanelSymbolConfig
import org.fcitx.fcitx5.android.input.keyboard.T9PopupMapping
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Single-Canvas custom keyboard View.
 * Renders T9 9-key, 26-key Pinyin, 26-key Shuangpin, English QWERTY, and Number layouts
 * in a single View with zero child views, supporting:
 * - Multi-touch rollover (pressing key B immediately commits key A before B fires)
 * - Drift-tolerant hit expansion for fast thumb typing
 * - Left-column scrollable T9 syllable/symbol rail (subtle hairline divider + fade in borderless mode)
 * - Right-column dynamic `,` <-> unhighlighted `解锁` key
 * - Tall 2-row merged Enter key with identical geometry in bordered and borderless modes
 * - Long-press `abc2ABC` / `1` `[1|@|.|/|:]` floating selection overlay
 * - Backspace repeat + left-swipe clear, Space swipe cursor movement + long-press voice/IME switcher
 */
class KeyboardCanvasView(context: Context) : View(context) {

    enum class LayoutKind {
        T9_ZH,
        QWERTY_ZH,
        SHUANGPIN_ZH,
        ENGLISH,
        NUMBER
    }

    enum class ShiftState {
        LOWER,
        UPPER,
        LOCKED
    }

    enum class KeyRole {
        T9_DIGIT,
        ALPHA,
        NUMBER_CHAR,
        SYMBOL_DIRECT,
        BACKSPACE,
        UNLOCK_OR_COMMA,
        ENTER,
        SPACE,
        SWITCH_NUMBER,
        SWITCH_LANG,
        OPEN_SYMBOL_PICKER,
        SHIFT
    }

    data class KeyCell(
        val id: Int,
        val role: KeyRole,
        val primary: String,
        val secondary: String = "",
        val codeChar: Char = '\u0000',
        val isAltStyle: Boolean = false,
        val isAccentStyle: Boolean = false,
        val rect: RectF = RectF()
    )

    interface Listener {
        fun onT9Digit(digit: Char)
        fun onAlphaChar(ch: Char)
        fun onDirectCommit(text: String, fromLongPressPopup: Boolean = false)
        fun onBackspace()
        fun onBackspaceSwipeLeft()
        fun onEnter()
        fun onSpace()
        fun onSpaceLongPress()
        fun onSpaceSwipeCursor(steps: Int)
        fun onUnlockLastSyllable()
        fun onT9SyllableClick(option: T9SyllableOption)
        fun onToggleNumberLayout()
        fun onToggleLang()
        fun onOpenSymbolPicker()
        fun onShiftToggle()
    }

    var listener: Listener? = null

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val handler = Handler(Looper.getMainLooper())

    private var theme: Theme = ThemeManager.activeTheme
    private var keyBorder: Boolean = ThemeManager.prefs.keyBorder.getValue()
    private var keyRadiusPx: Float = ThemeManager.prefs.keyRadius.getValue() * density
    private var marginHPx: Float = ThemeManager.prefs.keyHorizontalMargin.getValue() * density
    private var marginVPx: Float = ThemeManager.prefs.keyVerticalMargin.getValue() * density

    var layoutKind: LayoutKind = LayoutKind.T9_ZH
        private set
    var shiftState: ShiftState = ShiftState.LOWER
        private set
    var enterLabel: String = "换行"
        private set
    var hasLocks: Boolean = false
        private set
    var isComposing: Boolean = false
        private set
    var shuangpinBadge: String = "双"
        private set

    private var t9Options: List<T9SyllableOption> = emptyList()
    private var t9SideSymbols: List<String> = SidePanelSymbolConfig.DEFAULT_T9_SYMBOLS
    private var numberSideSymbols: List<String> = SidePanelSymbolConfig.DEFAULT_NUMBER_SYMBOLS

    private val keys = ArrayList<KeyCell>(40)
    private val railRect = RectF()
    private var railScrollY = 0f
    private var railRowHeight = 0f

    // Multi-touch state
    private data class PointerState(
        val pointerId: Int,
        var key: KeyCell?,
        val inRail: Boolean,
        val downX: Float,
        val downY: Float,
        var lastX: Float,
        var lastY: Float,
        var consumed: Boolean = false,
        var spaceMovedSteps: Int = 0,
        var railDragging: Boolean = false,
        var pressedRailIndex: Int = -1
    )

    private val activePointers = SparseArray<PointerState>()
    private var activeRepeatKey: KeyCell? = null
    private var activeLongPressPointerId: Int = -1
    private var activePopupSpec: T9PopupMapping.PopupSpec? = null
    private var activePopupAnchor: RectF? = null
    private var activePopupSelectedIdx: Int = -1

    // Paints (reused, zero alloc in onDraw)
    private val bgPaint = Paint()
    private val keyFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pressPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val primaryTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val secondaryTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val railTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 1f * density }
    private val popupBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val popupSelPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val popupTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val drawRect = RectF()
    private val popupRect = RectF()
    private val popupCellRect = RectF()

    private val backspaceRepeatRunnable = object : Runnable {
        override fun run() {
            if (activeRepeatKey?.role == KeyRole.BACKSPACE) {
                if (AppPrefs.getInstance().keyboard.hapticOnRepeat.getValue()) {
                    InputFeedbacks.hapticFeedback(this@KeyboardCanvasView)
                }
                listener?.onBackspace()
                handler.postDelayed(this, 55L)
            }
        }
    }

    private val longPressRunnable = Runnable {
        val pid = activeLongPressPointerId
        val ps = activePointers.get(pid) ?: return@Runnable
        val key = ps.key ?: return@Runnable
        if (ps.consumed) return@Runnable
        when (key.role) {
            KeyRole.T9_DIGIT -> {
                val spec = T9PopupMapping.specForDigit(key.codeChar)
                if (spec != null) {
                    ps.consumed = true
                    activePopupSpec = spec
                    activePopupAnchor = RectF(key.rect)
                    activePopupSelectedIdx = spec.initialFocusColumn
                    InputFeedbacks.hapticFeedback(this, longPress = true)
                    invalidate()
                }
            }
            KeyRole.ALPHA -> {
                if (key.secondary.isNotEmpty()) {
                    ps.consumed = true
                    InputFeedbacks.hapticFeedback(this, longPress = true)
                    listener?.onDirectCommit(key.secondary, fromLongPressPopup = true)
                    invalidate()
                }
            }
            KeyRole.SPACE -> {
                ps.consumed = true
                InputFeedbacks.hapticFeedback(this, longPress = true)
                listener?.onSpaceLongPress()
                invalidate()
            }
            else -> {}
        }
    }

    fun applyTheme(t: Theme, typeface: Typeface? = null) {
        theme = t
        keyBorder = ThemeManager.prefs.keyBorder.getValue()
        keyRadiusPx = ThemeManager.prefs.keyRadius.getValue() * density
        marginHPx = ThemeManager.prefs.keyHorizontalMargin.getValue() * density
        marginVPx = ThemeManager.prefs.keyVerticalMargin.getValue() * density
        t9SideSymbols = AppPrefs.getInstance().symbols.t9SideSymbols.getValue()
            .ifEmpty { SidePanelSymbolConfig.DEFAULT_T9_SYMBOLS }
        numberSideSymbols = AppPrefs.getInstance().symbols.numberSideSymbols.getValue()
            .ifEmpty { SidePanelSymbolConfig.DEFAULT_NUMBER_SYMBOLS }

        bgPaint.color = if (keyBorder) t.backgroundColor else t.keyboardColor
        pressPaint.color = t.keyPressHighlightColor
        shadowPaint.color = t.keyShadowColor
        dividerPaint.color = t.dividerColor
        popupBgPaint.color = t.popupBackgroundColor
        popupSelPaint.color = t.accentKeyBackgroundColor
        if (typeface != null) {
            primaryTextPaint.typeface = typeface
            secondaryTextPaint.typeface = typeface
            railTextPaint.typeface = typeface
            popupTextPaint.typeface = typeface
        }
        rebuildGeometry()
        invalidate()
    }

    fun setLayout(kind: LayoutKind, shift: ShiftState = shiftState) {
        val changed = layoutKind != kind || shiftState != shift
        layoutKind = kind
        shiftState = shift
        if (changed) {
            railScrollY = 0f
            cancelAllPointers()
            rebuildGeometry()
            invalidate()
        }
    }

    fun setEngineState(
        composing: Boolean,
        locks: Boolean,
        options: List<T9SyllableOption>
    ) {
        val changed = isComposing != composing || hasLocks != locks || t9Options != options
        isComposing = composing
        hasLocks = locks
        t9Options = options
        if (changed) {
            railScrollY = 0f
            rebuildGeometry()
            invalidate()
        }
    }

    fun setEnterLabel(label: String) {
        if (enterLabel != label) {
            enterLabel = label
            rebuildGeometry()
            invalidate()
        }
    }

    fun setShuangpinBadge(badge: String) {
        if (shuangpinBadge != badge) {
            shuangpinBadge = badge
            if (layoutKind == LayoutKind.SHUANGPIN_ZH) {
                rebuildGeometry()
                invalidate()
            }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildGeometry()
    }

    private fun rebuildGeometry() {
        keys.clear()
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val padH = 3f * density
        val padV = 3f * density
        val innerW = w - padH * 2f
        val innerH = h - padV * 2f

        when (layoutKind) {
            LayoutKind.T9_ZH -> buildT9Geometry(padH, padV, innerW, innerH)
            LayoutKind.NUMBER -> buildNumberGeometry(padH, padV, innerW, innerH)
            LayoutKind.QWERTY_ZH, LayoutKind.SHUANGPIN_ZH, LayoutKind.ENGLISH ->
                buildQwertyGeometry(padH, padV, innerW, innerH)
        }
    }

    private fun buildT9Geometry(x0: Float, y0: Float, w: Float, h: Float) {
        val leftW = w * 0.165f
        val rightW = w * 0.18f
        val midW = w - leftW - rightW
        val cellW = midW / 3f
        val rowH = h / 4f
        railRowHeight = rowH * 0.72f
        railRect.set(x0, y0, x0 + leftW, y0 + rowH * 3f)

        var id = 1
        val t9Labels = arrayOf(
            Triple('1', "分词", "1"),
            Triple('2', "ABC", "2"),
            Triple('3', "DEF", "3"),
            Triple('4', "GHI", "4"),
            Triple('5', "JKL", "5"),
            Triple('6', "MNO", "6"),
            Triple('7', "PQRS", "7"),
            Triple('8', "TUV", "8"),
            Triple('9', "WXYZ", "9")
        )
        for (i in 0 until 9) {
            val r = i / 3
            val c = i % 3
            val (digit, letters, numStr) = t9Labels[i]
            val cx = x0 + leftW + c * cellW
            val cy = y0 + r * rowH
            keys.add(
                KeyCell(
                    id = id++,
                    role = KeyRole.T9_DIGIT,
                    primary = if (digit == '1') "分词" else letters,
                    secondary = numStr,
                    codeChar = digit,
                    rect = RectF(cx, cy, cx + cellW, cy + rowH)
                )
            )
        }

        // Right column: Row 0 Backspace, Row 1 Dynamic `,` or unhighlighted `解锁`, Row 2-3 Tall Enter
        val rx = x0 + leftW + midW
        keys.add(
            KeyCell(
                id = id++,
                role = KeyRole.BACKSPACE,
                primary = "⌫",
                isAltStyle = true,
                rect = RectF(rx, y0, rx + rightW, y0 + rowH)
            )
        )
        keys.add(
            KeyCell(
                id = id++,
                role = KeyRole.UNLOCK_OR_COMMA,
                primary = if (hasLocks) "解锁" else "，",
                isAltStyle = true,
                isAccentStyle = false, // Never highlighted even when unlocking (per user preference)
                rect = RectF(rx, y0 + rowH, rx + rightW, y0 + rowH * 2f)
            )
        )
        // Tall 2-row Enter key — identical geometry regardless of border on/off
        keys.add(
            KeyCell(
                id = id++,
                role = KeyRole.ENTER,
                primary = enterLabel,
                isAccentStyle = true,
                rect = RectF(rx, y0 + rowH * 2f, rx + rightW, y0 + rowH * 4f)
            )
        )

        // Bottom row (Row 3, spanning x0 .. rx)
        val by = y0 + rowH * 3f
        val symW = leftW
        val numW = cellW * 0.85f
        val langW = cellW * 0.85f
        val spaceW = (leftW + midW) - symW - numW - langW

        keys.add(
            KeyCell(
                id = id++,
                role = KeyRole.OPEN_SYMBOL_PICKER,
                primary = "符号",
                isAltStyle = true,
                rect = RectF(x0, by, x0 + symW, by + rowH)
            )
        )
        keys.add(
            KeyCell(
                id = id++,
                role = KeyRole.SWITCH_NUMBER,
                primary = "123",
                isAltStyle = true,
                rect = RectF(x0 + symW, by, x0 + symW + numW, by + rowH)
            )
        )
        keys.add(
            KeyCell(
                id = id++,
                role = KeyRole.SPACE,
                primary = "空格",
                rect = RectF(x0 + symW + numW, by, x0 + symW + numW + spaceW, by + rowH)
            )
        )
        keys.add(
            KeyCell(
                id = id++,
                role = KeyRole.SWITCH_LANG,
                primary = "中/英",
                isAltStyle = true,
                rect = RectF(x0 + symW + numW + spaceW, by, rx, by + rowH)
            )
        )
    }

    private fun buildNumberGeometry(x0: Float, y0: Float, w: Float, h: Float) {
        val leftW = w * 0.165f
        val rightW = w * 0.18f
        val midW = w - leftW - rightW
        val cellW = midW / 3f
        val rowH = h / 4f
        railRowHeight = rowH * 0.72f
        railRect.set(x0, y0, x0 + leftW, y0 + rowH * 3f)

        var id = 100
        for (i in 0 until 9) {
            val r = i / 3
            val c = i % 3
            val d = ('1'.code + i).toChar()
            val cx = x0 + leftW + c * cellW
            val cy = y0 + r * rowH
            keys.add(
                KeyCell(
                    id = id++,
                    role = KeyRole.NUMBER_CHAR,
                    primary = d.toString(),
                    codeChar = d,
                    rect = RectF(cx, cy, cx + cellW, cy + rowH)
                )
            )
        }

        val rx = x0 + leftW + midW
        keys.add(
            KeyCell(
                id = id++,
                role = KeyRole.BACKSPACE,
                primary = "⌫",
                isAltStyle = true,
                rect = RectF(rx, y0, rx + rightW, y0 + rowH)
            )
        )
        keys.add(
            KeyCell(
                id = id++,
                role = KeyRole.SYMBOL_DIRECT,
                primary = "@",
                isAltStyle = true,
                rect = RectF(rx, y0 + rowH, rx + rightW, y0 + rowH * 2f)
            )
        )
        keys.add(
            KeyCell(
                id = id++,
                role = KeyRole.ENTER,
                primary = enterLabel,
                isAccentStyle = true,
                rect = RectF(rx, y0 + rowH * 2f, rx + rightW, y0 + rowH * 4f)
            )
        )

        // Bottom row: keep `返回` at the EXACT same position as `123` on T9!
        val by = y0 + rowH * 3f
        val symW = leftW
        val retW = cellW * 0.85f
        val dotW = cellW * 0.85f
        val zeroW = (leftW + midW) - symW - retW - dotW

        keys.add(
            KeyCell(
                id = id++,
                role = KeyRole.OPEN_SYMBOL_PICKER,
                primary = "符号",
                isAltStyle = true,
                rect = RectF(x0, by, x0 + symW, by + rowH)
            )
        )
        keys.add(
            KeyCell(
                id = id++,
                role = KeyRole.SWITCH_NUMBER,
                primary = "返回",
                isAltStyle = true,
                rect = RectF(x0 + symW, by, x0 + symW + retW, by + rowH)
            )
        )
        keys.add(
            KeyCell(
                id = id++,
                role = KeyRole.NUMBER_CHAR,
                primary = "0",
                codeChar = '0',
                rect = RectF(x0 + symW + retW, by, x0 + symW + retW + zeroW, by + rowH)
            )
        )
        keys.add(
            KeyCell(
                id = id++,
                role = KeyRole.SYMBOL_DIRECT,
                primary = ".",
                isAltStyle = true,
                rect = RectF(x0 + symW + retW + zeroW, by, rx, by + rowH)
            )
        )
    }

    private fun buildQwertyGeometry(x0: Float, y0: Float, w: Float, h: Float) {
        railRect.setEmpty()
        val rowH = h / 4f
        val isEn = layoutKind == LayoutKind.ENGLISH
        val uppercase = (isEn && shiftState != ShiftState.LOWER) ||
            AppPrefs.getInstance().keyboard.keepLettersUppercase.getValue()
        var id = 200

        val row0 = "qwertyuiop"
        val row0Hints = "1234567890"
        val cw0 = w / 10f
        for (i in row0.indices) {
            val ch = row0[i]
            val disp = if (uppercase) ch.uppercaseChar().toString() else ch.toString()
            keys.add(
                KeyCell(
                    id = id++,
                    role = KeyRole.ALPHA,
                    primary = disp,
                    secondary = row0Hints[i].toString(),
                    codeChar = if (isEn && shiftState != ShiftState.LOWER) ch.uppercaseChar() else ch,
                    rect = RectF(x0 + i * cw0, y0, x0 + (i + 1) * cw0, y0 + rowH)
                )
            )
        }

        val row1 = "asdfghjkl"
        val pad1 = cw0 * 0.5f
        for (i in row1.indices) {
            val ch = row1[i]
            val disp = if (uppercase) ch.uppercaseChar().toString() else ch.toString()
            keys.add(
                KeyCell(
                    id = id++,
                    role = KeyRole.ALPHA,
                    primary = disp,
                    codeChar = if (isEn && shiftState != ShiftState.LOWER) ch.uppercaseChar() else ch,
                    rect = RectF(x0 + pad1 + i * cw0, y0 + rowH, x0 + pad1 + (i + 1) * cw0, y0 + rowH * 2f)
                )
            )
        }

        val row2 = "zxcvbnm"
        val sideW = cw0 * 1.5f
        keys.add(
            KeyCell(
                id = id++,
                role = KeyRole.SHIFT,
                primary = when {
                    isEn && shiftState == ShiftState.LOCKED -> "⇪"
                    isEn && shiftState == ShiftState.UPPER -> "⇧"
                    layoutKind == LayoutKind.SHUANGPIN_ZH -> shuangpinBadge
                    else -> "⇧"
                },
                isAltStyle = true,
                isAccentStyle = isEn && shiftState == ShiftState.LOCKED,
                rect = RectF(x0, y0 + rowH * 2f, x0 + sideW, y0 + rowH * 3f)
            )
        )
        for (i in row2.indices) {
            val ch = row2[i]
            val disp = if (uppercase) ch.uppercaseChar().toString() else ch.toString()
            keys.add(
                KeyCell(
                    id = id++,
                    role = KeyRole.ALPHA,
                    primary = disp,
                    codeChar = if (isEn && shiftState != ShiftState.LOWER) ch.uppercaseChar() else ch,
                    rect = RectF(x0 + sideW + i * cw0, y0 + rowH * 2f, x0 + sideW + (i + 1) * cw0, y0 + rowH * 3f)
                )
            )
        }
        keys.add(
            KeyCell(
                id = id++,
                role = KeyRole.BACKSPACE,
                primary = "⌫",
                isAltStyle = true,
                rect = RectF(x0 + w - sideW, y0 + rowH * 2f, x0 + w, y0 + rowH * 3f)
            )
        )

        // Bottom row: aligned switch positions (符号, 123, ，, 空格, 。, 中/英, 回车)
        val by = y0 + rowH * 3f
        val symW = w * 0.12f
        val numW = w * 0.13f
        val commaW = w * 0.09f
        val dotW = w * 0.09f
        val langW = w * 0.13f
        val enterW = w * 0.17f
        val spaceW = w - symW - numW - commaW - dotW - langW - enterW

        var cx = x0
        keys.add(KeyCell(id++, KeyRole.OPEN_SYMBOL_PICKER, "符号", isAltStyle = true, rect = RectF(cx, by, cx + symW, by + rowH)))
        cx += symW
        keys.add(KeyCell(id++, KeyRole.SWITCH_NUMBER, "123", isAltStyle = true, rect = RectF(cx, by, cx + numW, by + rowH)))
        cx += numW
        keys.add(KeyCell(id++, KeyRole.SYMBOL_DIRECT, if (isEn) "," else "，", isAltStyle = false, rect = RectF(cx, by, cx + commaW, by + rowH)))
        cx += commaW
        keys.add(KeyCell(id++, KeyRole.SPACE, if (isEn) "Space" else "空格", rect = RectF(cx, by, cx + spaceW, by + rowH)))
        cx += spaceW
        keys.add(KeyCell(id++, KeyRole.SYMBOL_DIRECT, if (isEn) "." else "。", isAltStyle = false, rect = RectF(cx, by, cx + dotW, by + rowH)))
        cx += dotW
        keys.add(KeyCell(id++, KeyRole.SWITCH_LANG, if (isEn) "英/中" else "中/英", isAltStyle = true, rect = RectF(cx, by, cx + langW, by + rowH)))
        cx += langW
        keys.add(KeyCell(id++, KeyRole.ENTER, enterLabel, isAccentStyle = true, rect = RectF(cx, by, x0 + w, by + rowH)))
    }

    private fun currentRailItems(): List<String> = when {
        layoutKind == LayoutKind.T9_ZH && t9Options.isNotEmpty() -> t9Options.map { it.label }
        layoutKind == LayoutKind.T9_ZH -> t9SideSymbols.map { mapT9SideSymbol(it) }
        layoutKind == LayoutKind.NUMBER -> numberSideSymbols
        else -> emptyList()
    }

    private fun mapT9SideSymbol(raw: String): String = when (raw) {
        "," -> "，"
        "." -> "。"
        "?" -> "？"
        "!" -> "！"
        "\\" -> "、"
        ":" -> "："
        ";" -> "；"
        "~" -> "～"
        else -> raw
    }

    private fun maxRailScroll(): Float {
        if (railRect.isEmpty) return 0f
        val totalH = currentRailItems().size * railRowHeight
        return (totalH - railRect.height()).coerceAtLeast(0f)
    }

    private fun isKeyPressed(keyId: Int): Boolean {
        for (i in 0 until activePointers.size()) {
            val ps = activePointers.valueAt(i)
            if (ps.key?.id == keyId && !ps.consumed) return true
        }
        return false
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)

        // 1. Draw left scrollable rail (T9 / Number)
        if (!railRect.isEmpty) {
            drawLeftRail(canvas)
        }

        // 2. Draw all keys
        for (key in keys) {
            drawKey(canvas, key, isKeyPressed(key.id))
        }

        // 3. Draw active long-press popup overlay on top
        val spec = activePopupSpec
        val anchor = activePopupAnchor
        if (spec != null && anchor != null) {
            drawLongPressPopup(canvas, spec, anchor, activePopupSelectedIdx)
        }
    }

    private fun drawLeftRail(canvas: Canvas) {
        val items = currentRailItems()
        val insetH = marginHPx
        val insetV = marginVPx
        drawRect.set(
            railRect.left + insetH,
            railRect.top + insetV,
            railRect.right - insetH,
            railRect.bottom - insetV
        )
        if (keyBorder) {
            keyFillPaint.color = theme.altKeyBackgroundColor
            canvas.drawRoundRect(drawRect, keyRadiusPx, keyRadiusPx, keyFillPaint)
        } else {
            // Borderless mode: clean hairline vertical separator instead of jarring solid box
            canvas.drawLine(
                railRect.right - 0.5f * density,
                railRect.top + 8f * density,
                railRect.right - 0.5f * density,
                railRect.bottom - 8f * density,
                dividerPaint
            )
        }

        canvas.save()
        canvas.clipRect(drawRect)
        railTextPaint.textSize = (if (t9Options.isNotEmpty() && layoutKind == LayoutKind.T9_ZH) 15.5f else 17f) * scaledDensity
        railTextPaint.color = theme.altKeyTextColor
        val fm = railTextPaint.fontMetrics
        val textCenterOffset = -(fm.ascent + fm.descent) * 0.5f

        var pressedRailIdx = -1
        for (i in 0 until activePointers.size()) {
            val ps = activePointers.valueAt(i)
            if (ps.inRail && !ps.railDragging) pressedRailIdx = ps.pressedRailIndex
        }

        val cx = drawRect.centerX()
        for (i in items.indices) {
            val top = railRect.top + i * railRowHeight - railScrollY
            val bot = top + railRowHeight
            if (bot < drawRect.top) continue
            if (top > drawRect.bottom) break
            if (i == pressedRailIdx) {
                canvas.drawRoundRect(
                    drawRect.left + 2f * density,
                    top + 2f * density,
                    drawRect.right - 2f * density,
                    bot - 2f * density,
                    keyRadiusPx,
                    keyRadiusPx,
                    pressPaint
                )
            }
            val label = items[i]
            val cy = (top + bot) * 0.5f + textCenterOffset
            canvas.drawText(label, cx, cy, railTextPaint)
            if (i < items.lastIndex) {
                canvas.drawLine(
                    drawRect.left + 8f * density,
                    bot,
                    drawRect.right - 8f * density,
                    bot,
                    dividerPaint
                )
            }
        }
        // Subtle scroll hint fade at bottom when scrollable in borderless mode
        if (!keyBorder && maxRailScroll() > 1f && railScrollY < maxRailScroll() - 1f) {
            val fadeH = 14f * density
            val bg = theme.keyboardColor
            val fadePaint = Paint().apply {
                shader = LinearGradient(
                    0f, drawRect.bottom - fadeH, 0f, drawRect.bottom,
                    bg and 0x00FFFFFF, bg, Shader.TileMode.CLAMP
                )
            }
            canvas.drawRect(drawRect.left, drawRect.bottom - fadeH, drawRect.right, drawRect.bottom, fadePaint)
        }
        canvas.restore()
    }

    private fun drawKey(canvas: Canvas, key: KeyCell, pressed: Boolean) {
        drawRect.set(
            key.rect.left + marginHPx,
            key.rect.top + marginVPx,
            key.rect.right - marginHPx,
            key.rect.bottom - marginVPx
        )

        val shouldDrawCard = keyBorder || key.isAccentStyle || key.role == KeyRole.SPACE
        if (shouldDrawCard) {
            if (keyBorder && theme.keyShadowColor != 0) {
                canvas.drawRoundRect(
                    drawRect.left,
                    drawRect.top + 1f * density,
                    drawRect.right,
                    drawRect.bottom + 1f * density,
                    keyRadiusPx,
                    keyRadiusPx,
                    shadowPaint
                )
            }
            keyFillPaint.color = when {
                key.isAccentStyle -> theme.accentKeyBackgroundColor
                key.role == KeyRole.SPACE -> theme.spaceBarColor
                key.isAltStyle -> theme.altKeyBackgroundColor
                else -> theme.keyBackgroundColor
            }
            canvas.drawRoundRect(drawRect, keyRadiusPx, keyRadiusPx, keyFillPaint)
        }

        if (pressed) {
            canvas.drawRoundRect(drawRect, keyRadiusPx, keyRadiusPx, pressPaint)
        }

        val textColor = when {
            key.isAccentStyle -> theme.accentKeyTextColor
            key.isAltStyle -> theme.altKeyTextColor
            else -> theme.keyTextColor
        }
        primaryTextPaint.color = textColor

        val cx = drawRect.centerX()
        val cy = drawRect.centerY()

        when (key.role) {
            KeyRole.T9_DIGIT -> {
                primaryTextPaint.textSize = (if (key.codeChar == '1') 15f else 18.5f) * scaledDensity
                secondaryTextPaint.textSize = 10.5f * scaledDensity
                secondaryTextPaint.color = theme.altKeyTextColor
                val pfm = primaryTextPaint.fontMetrics
                val sfm = secondaryTextPaint.fontMetrics
                // Main letters centered slightly low, digit subtly above (WeChat/iOS T9 proportion)
                val pBase = cy + 6f * density - (pfm.ascent + pfm.descent) * 0.5f
                val sBase = cy - 11f * density - (sfm.ascent + sfm.descent) * 0.5f
                canvas.drawText(key.secondary, cx, sBase, secondaryTextPaint)
                canvas.drawText(key.primary, cx, pBase, primaryTextPaint)
            }
            KeyRole.ALPHA -> {
                primaryTextPaint.textSize = 20f * scaledDensity
                val fm = primaryTextPaint.fontMetrics
                canvas.drawText(key.primary, cx, cy - (fm.ascent + fm.descent) * 0.5f, primaryTextPaint)
                if (key.secondary.isNotEmpty()) {
                    secondaryTextPaint.textSize = 9.5f * scaledDensity
                    secondaryTextPaint.color = theme.altKeyTextColor
                    canvas.drawText(
                        key.secondary,
                        drawRect.right - 7f * density,
                        drawRect.top + 11f * density,
                        secondaryTextPaint
                    )
                }
            }
            KeyRole.NUMBER_CHAR -> {
                primaryTextPaint.textSize = 22f * scaledDensity
                val fm = primaryTextPaint.fontMetrics
                canvas.drawText(key.primary, cx, cy - (fm.ascent + fm.descent) * 0.5f, primaryTextPaint)
            }
            else -> {
                primaryTextPaint.textSize = when (key.role) {
                    KeyRole.BACKSPACE -> 19f * scaledDensity
                    KeyRole.ENTER -> 15.5f * scaledDensity
                    KeyRole.SPACE -> 14f * scaledDensity
                    else -> 14.5f * scaledDensity
                }
                val fm = primaryTextPaint.fontMetrics
                canvas.drawText(key.primary, cx, cy - (fm.ascent + fm.descent) * 0.5f, primaryTextPaint)
            }
        }
    }

    private fun drawLongPressPopup(
        canvas: Canvas,
        spec: T9PopupMapping.PopupSpec,
        anchor: RectF,
        selectedIdx: Int
    ) {
        val count = spec.row.size
        val cellW = (34f * density).coerceAtMost((width - 16f * density) / count)
        val totalW = cellW * count
        val boxH = 44f * density
        val left = (anchor.centerX() - totalW * 0.5f).coerceIn(6f * density, width - totalW - 6f * density)
        val top = (anchor.top - boxH - 6f * density).coerceAtLeast(4f * density)
        popupRect.set(left, top, left + totalW, top + boxH)

        canvas.drawRoundRect(popupRect, 8f * density, 8f * density, popupBgPaint)
        popupTextPaint.textSize = 16.5f * scaledDensity
        val fm = popupTextPaint.fontMetrics
        val baseline = popupRect.centerY() - (fm.ascent + fm.descent) * 0.5f

        for (i in 0 until count) {
            val cl = left + i * cellW
            if (i == selectedIdx) {
                popupCellRect.set(cl + 2f * density, top + 3f * density, cl + cellW - 2f * density, top + boxH - 3f * density)
                canvas.drawRoundRect(popupCellRect, 6f * density, 6f * density, popupSelPaint)
                popupTextPaint.color = theme.accentKeyTextColor
            } else {
                popupTextPaint.color = theme.popupTextColor
            }
            canvas.drawText(spec.row[i], cl + cellW * 0.5f, baseline, popupTextPaint)
        }
    }

    private fun hitTestKey(x: Float, y: Float, expandPx: Float = 0f): KeyCell? {
        for (k in keys) {
            if (x >= k.rect.left - expandPx && x <= k.rect.right + expandPx &&
                y >= k.rect.top - expandPx && y <= k.rect.bottom + expandPx
            ) {
                return k
            }
        }
        // Nearest key fallback if within view bounds and outside rail
        if (!railRect.contains(x, y)) {
            var best: KeyCell? = null
            var bestDist = Float.MAX_VALUE
            for (k in keys) {
                val dx = max(0f, max(k.rect.left - x, x - k.rect.right))
                val dy = max(0f, max(k.rect.top - y, y - k.rect.bottom))
                val d = dx * dx + dy * dy
                if (d < bestDist) {
                    bestDist = d
                    best = k
                }
            }
            if (bestDist <= (18f * density) * (18f * density)) return best
        }
        return null
    }

    private fun fireKeyAction(key: KeyCell) {
        when (key.role) {
            KeyRole.T9_DIGIT -> {
                InputFeedbacks.soundEffect(InputFeedbacks.SoundEffect.Standard)
                listener?.onT9Digit(key.codeChar)
            }
            KeyRole.ALPHA -> {
                InputFeedbacks.soundEffect(InputFeedbacks.SoundEffect.Standard)
                listener?.onAlphaChar(key.codeChar)
            }
            KeyRole.NUMBER_CHAR -> {
                InputFeedbacks.soundEffect(InputFeedbacks.SoundEffect.Standard)
                listener?.onDirectCommit(key.codeChar.toString())
            }
            KeyRole.SYMBOL_DIRECT -> {
                InputFeedbacks.soundEffect(InputFeedbacks.SoundEffect.Standard)
                listener?.onDirectCommit(key.primary)
            }
            KeyRole.BACKSPACE -> {
                InputFeedbacks.soundEffect(InputFeedbacks.SoundEffect.Delete)
                listener?.onBackspace()
            }
            KeyRole.UNLOCK_OR_COMMA -> {
                InputFeedbacks.soundEffect(InputFeedbacks.SoundEffect.Standard)
                if (hasLocks) {
                    listener?.onUnlockLastSyllable()
                } else {
                    listener?.onDirectCommit("，")
                }
            }
            KeyRole.ENTER -> {
                InputFeedbacks.soundEffect(InputFeedbacks.SoundEffect.Return)
                listener?.onEnter()
            }
            KeyRole.SPACE -> {
                InputFeedbacks.soundEffect(InputFeedbacks.SoundEffect.SpaceBar)
                listener?.onSpace()
            }
            KeyRole.SWITCH_NUMBER -> {
                InputFeedbacks.soundEffect(InputFeedbacks.SoundEffect.Standard)
                listener?.onToggleNumberLayout()
            }
            KeyRole.SWITCH_LANG -> {
                InputFeedbacks.soundEffect(InputFeedbacks.SoundEffect.Standard)
                listener?.onToggleLang()
            }
            KeyRole.OPEN_SYMBOL_PICKER -> {
                InputFeedbacks.soundEffect(InputFeedbacks.SoundEffect.Standard)
                listener?.onOpenSymbolPicker()
            }
            KeyRole.SHIFT -> {
                InputFeedbacks.soundEffect(InputFeedbacks.SoundEffect.Standard)
                listener?.onShiftToggle()
            }
        }
    }

    private fun cancelAllPointers() {
        handler.removeCallbacks(backspaceRepeatRunnable)
        handler.removeCallbacks(longPressRunnable)
        activeRepeatKey = null
        activeLongPressPointerId = -1
        activePopupSpec = null
        activePopupAnchor = null
        activePopupSelectedIdx = -1
        activePointers.clear()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val idx = event.actionIndex
        val pid = event.getPointerId(idx)

        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val x = event.getX(idx)
                val y = event.getY(idx)

                // Multi-touch rollover: commit any previous unconsumed primary key immediately
                for (i in 0 until activePointers.size()) {
                    val prev = activePointers.valueAt(i)
                    val pk = prev.key
                    if (!prev.consumed && pk != null &&
                        (pk.role == KeyRole.T9_DIGIT || pk.role == KeyRole.ALPHA || pk.role == KeyRole.NUMBER_CHAR)
                    ) {
                        prev.consumed = true
                        handler.removeCallbacks(longPressRunnable)
                        fireKeyAction(pk)
                    }
                }

                val inRail = !railRect.isEmpty && railRect.contains(x, y)
                if (inRail) {
                    val rIdx = ((y - railRect.top + railScrollY) / railRowHeight).toInt()
                    val items = currentRailItems()
                    activePointers.put(
                        pid,
                        PointerState(
                            pointerId = pid,
                            key = null,
                            inRail = true,
                            downX = x,
                            downY = y,
                            lastX = x,
                            lastY = y,
                            pressedRailIndex = if (rIdx in items.indices) rIdx else -1
                        )
                    )
                    invalidate()
                    return true
                }

                val hit = hitTestKey(x, y)
                if (hit != null) {
                    InputFeedbacks.hapticFeedback(this)
                    val ps = PointerState(
                        pointerId = pid,
                        key = hit,
                        inRail = false,
                        downX = x,
                        downY = y,
                        lastX = x,
                        lastY = y
                    )
                    activePointers.put(pid, ps)
                    if (hit.role == KeyRole.BACKSPACE) {
                        activeRepeatKey = hit
                        handler.removeCallbacks(backspaceRepeatRunnable)
                        handler.postDelayed(backspaceRepeatRunnable, 360L)
                    } else if (hit.role == KeyRole.T9_DIGIT || hit.role == KeyRole.SPACE ||
                        (hit.role == KeyRole.ALPHA && hit.secondary.isNotEmpty())
                    ) {
                        activeLongPressPointerId = pid
                        handler.removeCallbacks(longPressRunnable)
                        val delayMs = AppPrefs.getInstance().keyboard.longPressDelay.getValue().toLong()
                        handler.postDelayed(longPressRunnable, delayMs)
                    }
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    val pId = event.getPointerId(i)
                    val ps = activePointers.get(pId) ?: continue
                    val x = event.getX(i)
                    val y = event.getY(i)

                    if (ps.inRail) {
                        val dy = ps.lastY - y
                        if (!ps.railDragging && abs(y - ps.downY) > touchSlop * 0.6f) {
                            ps.railDragging = true
                            ps.pressedRailIndex = -1
                        }
                        if (ps.railDragging) {
                            railScrollY = (railScrollY + dy).coerceIn(0f, maxRailScroll())
                            invalidate()
                        }
                        ps.lastX = x
                        ps.lastY = y
                        continue
                    }

                    // Active long-press popup finger slide selection
                    val spec = activePopupSpec
                    if (spec != null && pId == activeLongPressPointerId && !popupRect.isEmpty) {
                        val rel = ((x - popupRect.left) / (popupRect.width() / spec.row.size)).toInt()
                        val clamped = rel.coerceIn(0, spec.row.lastIndex)
                        if (clamped != activePopupSelectedIdx) {
                            activePopupSelectedIdx = clamped
                            invalidate()
                        }
                        ps.lastX = x
                        ps.lastY = y
                        continue
                    }

                    val key = ps.key
                    if (key?.role == KeyRole.SPACE && !ps.consumed &&
                        AppPrefs.getInstance().keyboard.spaceSwipeMoveCursor.getValue()
                    ) {
                        val stepPx = 18f * density
                        val totalSteps = ((x - ps.downX) / stepPx).toInt()
                        if (totalSteps != ps.spaceMovedSteps) {
                            val delta = totalSteps - ps.spaceMovedSteps
                            ps.spaceMovedSteps = totalSteps
                            handler.removeCallbacks(longPressRunnable)
                            listener?.onSpaceSwipeCursor(delta)
                        }
                    } else if (key?.role == KeyRole.BACKSPACE && !ps.consumed) {
                        if (ps.downX - x > 44f * density) {
                            ps.consumed = true
                            activeRepeatKey = null
                            handler.removeCallbacks(backspaceRepeatRunnable)
                            InputFeedbacks.hapticFeedback(this, longPress = true)
                            listener?.onBackspaceSwipeLeft()
                        }
                    } else if (!ps.consumed && key != null) {
                        // Drift tolerance: allow small drift inside expanded rect; cancel long-press if moved far
                        if (abs(x - ps.downX) > touchSlop * 1.5f || abs(y - ps.downY) > touchSlop * 1.5f) {
                            if (pId == activeLongPressPointerId) {
                                handler.removeCallbacks(longPressRunnable)
                            }
                            val drifted = hitTestKey(x, y, expandPx = 6f * density)
                            if (drifted != null && drifted.id != key.id &&
                                (drifted.role == KeyRole.T9_DIGIT || drifted.role == KeyRole.ALPHA)
                            ) {
                                ps.key = drifted
                                invalidate()
                            }
                        }
                    }
                    ps.lastX = x
                    ps.lastY = y
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val ps = activePointers.get(pid)
                activePointers.remove(pid)
                if (pid == activeLongPressPointerId) {
                    handler.removeCallbacks(longPressRunnable)
                    val spec = activePopupSpec
                    val sel = activePopupSelectedIdx
                    activePopupSpec = null
                    activePopupAnchor = null
                    activePopupSelectedIdx = -1
                    activeLongPressPointerId = -1
                    if (spec != null && sel in spec.row.indices) {
                        listener?.onDirectCommit(spec.row[sel], fromLongPressPopup = true)
                        invalidate()
                        return true
                    }
                }
                if (ps != null) {
                    if (ps.key?.role == KeyRole.BACKSPACE) {
                        activeRepeatKey = null
                        handler.removeCallbacks(backspaceRepeatRunnable)
                    }
                    if (ps.inRail) {
                        if (!ps.railDragging && ps.pressedRailIndex >= 0) {
                            InputFeedbacks.hapticFeedback(this)
                            if (layoutKind == LayoutKind.T9_ZH && t9Options.isNotEmpty()) {
                                t9Options.getOrNull(ps.pressedRailIndex)?.let {
                                    listener?.onT9SyllableClick(it)
                                }
                            } else {
                                currentRailItems().getOrNull(ps.pressedRailIndex)?.let { sym ->
                                    listener?.onDirectCommit(sym)
                                }
                            }
                        }
                    } else if (!ps.consumed && ps.spaceMovedSteps == 0) {
                        ps.key?.let {
                            InputFeedbacks.hapticFeedback(this, keyUp = true)
                            fireKeyAction(it)
                        }
                    }
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                cancelAllPointers()
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
