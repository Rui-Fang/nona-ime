package online.rayf.nonaime.input.canvas

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.SparseArray
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.widget.OverScroller
import online.rayf.nonaime.data.InputFeedbacks
import online.rayf.nonaime.data.prefs.NonaPrefs
import online.rayf.nonaime.data.theme.Theme
import online.rayf.nonaime.data.theme.ThemeManager
import online.rayf.nonaime.engine.T9SyllableOption
import online.rayf.nonaime.input.keyboard.FlickUpGesture
import online.rayf.nonaime.input.keyboard.SidePanelSymbolConfig
import online.rayf.nonaime.input.keyboard.T9PopupMapping
import online.rayf.nonaime.input.keyboard.TouchDriftModel
import online.rayf.nonaime.input.keyboard.TouchDriftStore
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
 * - Gboard-style 2-row T9 long-press directional overlay with swipe-down case toggle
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
        val rect: RectF = RectF(),
        var keyGeom: TouchDriftModel.KeyGeom? = null
    )

    interface Listener {
        fun onT9Digit(digit: Char, altsPacked: Long = 0L)
        fun onAlphaChar(ch: Char, altsPacked: Long = 0L)
        fun onDirectCommit(text: String, fromLongPressPopup: Boolean = false)
        fun onBackspace()
        fun onBackspaceSwipeLeft()
        fun onBackspaceGlideUpdate(steps: Int) {}
        fun onBackspaceGlideCommit() {}
        fun onBackspaceGlideCancel() {}
        fun onEnter()
        fun onSpace()
        fun onSpaceLongPress(pointerId: Int = MotionEvent.INVALID_POINTER_ID, lastY: Float = 0f)
        fun onSpaceSwipeCursor(steps: Int)
        fun onUnlockLastSyllable()
        fun onT9SyllableClick(option: T9SyllableOption)
        fun onToggleNumberLayout()
        fun onToggleLang()
        fun onLangLongPress() {}
        fun onOpenSymbolPicker()
        fun onShiftToggle()
        fun onShiftLongPress() {}
    }

    var listener: Listener? = null

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val handler = Handler(Looper.getMainLooper())

    private var theme: Theme = ThemeManager.activeTheme
    private var keyBorder: Boolean = ThemeManager.prefs.keyBorder.getValue()
    private var keyBorderStroke: Boolean = ThemeManager.prefs.keyBorderStroke.getValue()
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
    private var shuangpinNeedsSemicolon: Boolean = false

    private var t9Options: List<T9SyllableOption> = emptyList()
    private var t9SideSymbols: List<String> = SidePanelSymbolConfig.DEFAULT_T9_SYMBOLS
    private var numberSideSymbols: List<String> = SidePanelSymbolConfig.DEFAULT_NUMBER_SYMBOLS
    private var cachedRailItems: List<String> = emptyList()
    private var touchDriftEnabledCached: Boolean = NonaPrefs.getInstance().engine.touchDriftCorrection.getValue()
    private var flickUpEnabledCached: Boolean = NonaPrefs.getInstance().keyboard.flickUpSecondary.getValue()
    private var keyPopupPreviewEnabledCached: Boolean = NonaPrefs.getInstance().keyboard.keyPopupPreview.getValue()
    var suppressKeyPopupPreview: Boolean = false

    private data class PendingTouchSupervision(
        val bucket: TouchDriftModel.BiasBucket,
        val taps: List<TouchDriftModel.RawTap>,
        val expectedKeys: String,
        val geoms: List<TouchDriftModel.KeyGeom>,
        val isT9: Boolean
    )

    private val keys = ArrayList<KeyCell>(40)
    private val charKeyGeoms = ArrayList<TouchDriftModel.KeyGeom>(26)
    private val touchDrift: TouchDriftModel get() = TouchDriftStore.model
    private val supervisedTaps = ArrayList<TouchDriftModel.RawTap>(32)
    private var supervisedBucket: TouchDriftModel.BiasBucket? = null
    private var supervisedIsT9: Boolean = false
    private var supervisedSessionDirty: Boolean = false
    private var pendingTouchSupervision: PendingTouchSupervision? = null
    var touchLearningEnabled: Boolean = true
    private val railRect = RectF()
    private var railScrollY = 0f
    private var railRowHeight = 0f
    private val railScroller = OverScroller(context)
    private var railVelocityTracker: VelocityTracker? = null
    private val minFlingVelocity = ViewConfiguration.get(context).scaledMinimumFlingVelocity.toFloat()
    private val maxFlingVelocity = ViewConfiguration.get(context).scaledMaximumFlingVelocity.toFloat()

    // Multi-touch state
    private data class PointerState(
        val pointerId: Int,
        var key: KeyCell?,
        val inRail: Boolean,
        val downX: Float,
        val downY: Float,
        var pressX: Float = downX,
        var pressY: Float = downY,
        var lastX: Float,
        var lastY: Float,
        var consumed: Boolean = false,
        var spaceMovedSteps: Int = 0,
        var railDragging: Boolean = false,
        var pressedRailIndex: Int = -1,
        var flickUpActive: Boolean = false,
        var driftedKey: Boolean = false,
        var bsGliding: Boolean = false,
        var bsGlideSteps: Int = 0
    )

    private val activePointers = SparseArray<PointerState>()
    private var activeRepeatKey: KeyCell? = null
    private var activeLongPressPointerId: Int = -1
    private var activePopupSpec: T9PopupMapping.PopupSpec? = null
    private var activePopupAnchor: RectF? = null
    private var popupGestureState: T9PopupMapping.GestureState = T9PopupMapping.GestureState()
    private var popupOriginX: Float = 0f
    private var popupOriginY: Float = 0f
    private var hadTopOverflowPreview: Boolean = false

    // Paints & geometry scratch objects (reused, zero alloc in onDraw)
    private val bgPaint = Paint()
    private val keyFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val keyStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val accentShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x2A000000 }
    private val popupShadowFarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x10000000 }
    private val popupShadowNearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x1A000000 }
    private val pressPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val primaryTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val secondaryTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val railTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = max(1f, 0.6f * density) }
    private val popupBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val popupSelPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val popupTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val railFadePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var railFadeBottomCached: Float = -1f
    private var railFadeColorCached: Int = 0
    private val iconFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val iconStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 1.8f * density
    }
    private val iconPath = Path()
    private val textBounds = Rect()
    private val drawRect = RectF()
    private val railDrawRect = RectF()
    private val popupRect = RectF()
    private val popupShadowRect = RectF()
    private val popupCellRect = RectF()

    private val backspaceRepeatRunnable = object : Runnable {
        override fun run() {
            if (activeRepeatKey?.role == KeyRole.BACKSPACE) {
                // Mark active backspace pointer consumed so ACTION_UP never fires an extra delete
                for (i in 0 until activePointers.size()) {
                    val ps = activePointers.valueAt(i)
                    if (ps.key?.role == KeyRole.BACKSPACE) {
                        ps.consumed = true
                    }
                }
                if (NonaPrefs.getInstance().keyboard.hapticOnRepeat.getValue()) {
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
                if (suppressKeyPopupPreview) return@Runnable
                val spec = T9PopupMapping.specForDigit(key.codeChar)
                if (spec != null) {
                    ps.consumed = true
                    activePopupSpec = spec
                    activePopupAnchor = RectF(key.rect)
                    popupGestureState = T9PopupMapping.GestureState()
                    popupOriginX = ps.lastX
                    popupOriginY = ps.lastY
                    InputFeedbacks.hapticFeedback(this, longPress = true)
                    invalidateWithPopup(hadNegativePopup = key.rect.top < 80f * density)
                }
            }
            KeyRole.ALPHA -> {
                if (key.secondary.isNotEmpty()) {
                    ps.consumed = true
                    InputFeedbacks.hapticFeedback(this, longPress = true)
                    // In English mode, long-pressing `z` (`'`) feeds apostrophe into composing word (`don't`, `I'm`)
                    if (layoutKind == LayoutKind.ENGLISH && key.secondary == "'") {
                        listener?.onAlphaChar('\'')
                    } else {
                        listener?.onDirectCommit(key.secondary, fromLongPressPopup = true)
                    }
                    invalidate()
                }
            }
            KeyRole.UNLOCK_OR_COMMA -> {
                if (!hasLocks) {
                    ps.consumed = true
                    InputFeedbacks.hapticFeedback(this, longPress = true)
                    listener?.onDirectCommit("。")
                    invalidate()
                }
            }
            KeyRole.SHIFT -> {
                if (layoutKind == LayoutKind.ENGLISH) {
                    ps.consumed = true
                    InputFeedbacks.hapticFeedback(this, longPress = true)
                    listener?.onShiftLongPress()
                    invalidate()
                }
            }
            KeyRole.SWITCH_LANG -> {
                ps.consumed = true
                InputFeedbacks.hapticFeedback(this, longPress = true)
                listener?.onLangLongPress()
                invalidate()
            }
            KeyRole.SPACE -> {
                ps.consumed = true
                InputFeedbacks.hapticFeedback(this, longPress = true)
                listener?.onSpaceLongPress(pid, ps.lastY)
                invalidate()
            }
            else -> {}
        }
    }

    fun applyTheme(t: Theme, typeface: Typeface? = null) {
        theme = t
        val isLandscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        keyBorder = ThemeManager.prefs.keyBorder.getValue()
        keyBorderStroke = ThemeManager.prefs.keyBorderStroke.getValue()
        keyRadiusPx = ThemeManager.prefs.keyRadius.getValue() * density
        marginHPx = (if (isLandscape) ThemeManager.prefs.keyHorizontalMarginLandscape.getValue()
        else ThemeManager.prefs.keyHorizontalMargin.getValue()) * density
        marginVPx = (if (isLandscape) ThemeManager.prefs.keyVerticalMarginLandscape.getValue()
        else ThemeManager.prefs.keyVerticalMargin.getValue()) * density
        t9SideSymbols = NonaPrefs.getInstance().symbols.t9SideSymbols.getValue()
            .ifEmpty { SidePanelSymbolConfig.DEFAULT_T9_SYMBOLS }
        numberSideSymbols = NonaPrefs.getInstance().symbols.numberSideSymbols.getValue()
            .ifEmpty { SidePanelSymbolConfig.DEFAULT_NUMBER_SYMBOLS }
        refreshInteractionSettings()

        bgPaint.color = if (keyBorder) t.backgroundColor else t.keyboardColor
        keyStrokePaint.color = t.dividerColor
        pressPaint.color = t.keyPressHighlightColor
        shadowPaint.color = t.keyShadowColor
        dividerPaint.color = t.dividerColor
        popupBgPaint.color = t.popupBackgroundColor
        popupSelPaint.color = t.accentKeyBackgroundColor
        railFadeBottomCached = -1f
        val effectiveTypeface = typeface ?: Typeface.DEFAULT
        primaryTextPaint.typeface = effectiveTypeface
        secondaryTextPaint.typeface = effectiveTypeface
        railTextPaint.typeface = effectiveTypeface
        popupTextPaint.typeface = effectiveTypeface
        rebuildGeometry()
        invalidate()
    }

    fun setLayout(kind: LayoutKind, shift: ShiftState = shiftState) {
        val kindChanged = layoutKind != kind
        val shiftChanged = shiftState != shift
        layoutKind = kind
        shiftState = shift
        if (kindChanged) {
            railScrollY = 0f
            cancelAllPointers()
            rebuildGeometry()
            invalidate()
        } else if (shiftChanged) {
            // Preserve concurrent multi-touch pointers across English auto-unshift by rebinding key refs by id
            rebuildGeometry()
            for (i in 0 until activePointers.size()) {
                val ps = activePointers.valueAt(i)
                val oldKey = ps.key ?: continue
                ps.key = keys.firstOrNull { it.id == oldKey.id }
            }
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

    fun setShuangpinConfig(badge: String, needsSemicolon: Boolean) {
        if (shuangpinBadge != badge || shuangpinNeedsSemicolon != needsSemicolon) {
            shuangpinBadge = badge
            shuangpinNeedsSemicolon = needsSemicolon
            if (layoutKind == LayoutKind.SHUANGPIN_ZH) {
                rebuildGeometry()
                invalidate()
            }
        }
    }

    fun refreshTouchDriftSetting() {
        touchDriftEnabledCached = NonaPrefs.getInstance().engine.touchDriftCorrection.getValue()
    }

    fun refreshInteractionSettings() {
        val prefs = NonaPrefs.getInstance()
        touchDriftEnabledCached = prefs.engine.touchDriftCorrection.getValue()
        flickUpEnabledCached = prefs.keyboard.flickUpSecondary.getValue()
        keyPopupPreviewEnabledCached = prefs.keyboard.keyPopupPreview.getValue()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw || h != oldh) {
            discardTouchSupervisionSession()
        }
        rebuildGeometry()
    }

    private fun rebuildRailItems() {
        cachedRailItems = when {
            layoutKind == LayoutKind.T9_ZH && t9Options.isNotEmpty() -> t9Options.map { it.label }
            layoutKind == LayoutKind.T9_ZH -> t9SideSymbols.map { mapT9SideSymbol(it) }
            layoutKind == LayoutKind.NUMBER -> numberSideSymbols
            else -> emptyList()
        }
    }

    private fun rebuildGeometry() {
        keys.clear()
        charKeyGeoms.clear()
        rebuildRailItems()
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
        for (k in keys) {
            if ((k.role == KeyRole.T9_DIGIT && k.codeChar in '2'..'9') ||
                (k.role == KeyRole.ALPHA && k.codeChar.lowercaseChar() in 'a'..'z')
            ) {
                val geom = TouchDriftModel.KeyGeom(
                    k.codeChar,
                    k.rect.left,
                    k.rect.top,
                    k.rect.right,
                    k.rect.bottom
                )
                k.keyGeom = geom
                charKeyGeoms.add(geom)
            }
        }
    }

    private fun buildT9Geometry(x0: Float, y0: Float, w: Float, h: Float) {
        val leftW = w * 0.165f
        val rightW = w * 0.175f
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
                secondary = if (hasLocks) "" else "。",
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

        // Bottom row (Row 3, spanning x0 .. rx): match v0.1 proportions (~16.5% | 14.5% | 37% | 14.5% | 17.5%)
        val by = y0 + rowH * 3f
        val symW = leftW
        val numW = w * 0.145f
        val langW = w * 0.145f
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
        val rightW = w * 0.175f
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
        // Match v0.1 NumberKeyboard: Space key in right-column Row 1 (`@` lives on the left symbol rail)
        keys.add(
            KeyCell(
                id = id++,
                role = KeyRole.SPACE,
                primary = "空格",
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

        // Bottom row: match T9 proportions (`返回` aligns with `123`, wide `0` key)
        val by = y0 + rowH * 3f
        val symW = leftW
        val retW = w * 0.145f
        val dotW = w * 0.145f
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
            NonaPrefs.getInstance().keyboard.keepLettersUppercase.getValue()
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

        val row1 = if (layoutKind == LayoutKind.SHUANGPIN_ZH && shuangpinNeedsSemicolon) {
            "asdfghjkl;"
        } else {
            "asdfghjkl"
        }
        val row1Hints = "@*+-=/#()"
        val pad1 = if (row1.length == 10) 0f else cw0 * 0.5f
        for (i in row1.indices) {
            val ch = row1[i]
            val disp = if (ch.isLetter() && uppercase) ch.uppercaseChar().toString() else ch.toString()
            val sec = row1Hints.getOrNull(i)?.toString() ?: ""
            keys.add(
                KeyCell(
                    id = id++,
                    role = KeyRole.ALPHA,
                    primary = disp,
                    secondary = sec,
                    codeChar = if (isEn && ch.isLetter() && shiftState != ShiftState.LOWER) ch.uppercaseChar() else ch,
                    rect = RectF(x0 + pad1 + i * cw0, y0 + rowH, x0 + pad1 + (i + 1) * cw0, y0 + rowH * 2f)
                )
            )
        }

        val row2 = "zxcvbnm"
        val row2Hints = "':\"?!~\\"
        val sideW = cw0 * 1.5f
        keys.add(
            KeyCell(
                id = id++,
                role = KeyRole.SHIFT,
                primary = when {
                    isEn -> "" // Drawn with crisp Canvas vector Shift/CapsLock icon
                    layoutKind == LayoutKind.SHUANGPIN_ZH -> shuangpinBadge
                    else -> "'"
                },
                isAltStyle = true,
                isAccentStyle = isEn && shiftState == ShiftState.LOCKED,
                rect = RectF(x0, y0 + rowH * 2f, x0 + sideW, y0 + rowH * 3f)
            )
        )
        for (i in row2.indices) {
            val ch = row2[i]
            val disp = if (uppercase) ch.uppercaseChar().toString() else ch.toString()
            val sec = row2Hints.getOrNull(i)?.toString() ?: ""
            keys.add(
                KeyCell(
                    id = id++,
                    role = KeyRole.ALPHA,
                    primary = disp,
                    secondary = sec,
                    codeChar = if (isEn && shiftState != ShiftState.LOWER) ch.uppercaseChar() else ch,
                    rect = RectF(x0 + sideW + i * cw0, y0 + rowH * 2f, x0 + sideW + (i + 1) * cw0, y0 + rowH * 3f)
                )
            )
        }
        keys.add(
            KeyCell(
                id = id++,
                role = KeyRole.BACKSPACE,
                primary = "",
                isAltStyle = true,
                rect = RectF(x0 + w - sideW, y0 + rowH * 2f, x0 + w, y0 + rowH * 3f)
            )
        )

        // Bottom row: cleanly balanced widths matching T9 switch anchors (符号, 123, ，, 空格, 。, 中/英, 回车)
        val by = y0 + rowH * 3f
        val symW = w * 0.115f
        val numW = w * 0.12f
        val commaW = w * 0.085f
        val dotW = w * 0.085f
        val langW = w * 0.125f
        val enterW = w * 0.15f
        val spaceW = w - symW - numW - commaW - dotW - langW - enterW

        var cx = x0
        keys.add(KeyCell(id++, KeyRole.OPEN_SYMBOL_PICKER, "符号", isAltStyle = true, rect = RectF(cx, by, cx + symW, by + rowH)))
        cx += symW
        keys.add(KeyCell(id++, KeyRole.SWITCH_NUMBER, "123", isAltStyle = true, rect = RectF(cx, by, cx + numW, by + rowH)))
        cx += numW
        keys.add(KeyCell(id++, KeyRole.SYMBOL_DIRECT, if (isEn) "," else "，", isAltStyle = true, rect = RectF(cx, by, cx + commaW, by + rowH)))
        cx += commaW
        keys.add(KeyCell(id++, KeyRole.SPACE, if (isEn) "Space" else "空格", rect = RectF(cx, by, cx + spaceW, by + rowH)))
        cx += spaceW
        keys.add(KeyCell(id++, KeyRole.SYMBOL_DIRECT, if (isEn) "." else "。", isAltStyle = true, rect = RectF(cx, by, cx + dotW, by + rowH)))
        cx += dotW
        keys.add(KeyCell(id++, KeyRole.SWITCH_LANG, if (isEn) "英/中" else "中/英", isAltStyle = true, rect = RectF(cx, by, cx + langW, by + rowH)))
        cx += langW
        keys.add(KeyCell(id++, KeyRole.ENTER, enterLabel, isAccentStyle = true, rect = RectF(cx, by, x0 + w, by + rowH)))
    }

    private fun currentRailItems(): List<String> = cachedRailItems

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

    private fun railContentRect(): RectF {
        railDrawRect.set(
            railRect.left + marginHPx,
            railRect.top + marginVPx,
            railRect.right - marginHPx,
            railRect.bottom - marginVPx
        )
        return railDrawRect
    }

    private fun railContentTopOffset(itemCount: Int, contentH: Float): Float {
        // Always stack rail items strictly from top to bottom (matching expanded rail and v0.1 T9SidePanelView)
        return 0f
    }

    private fun maxRailScroll(): Float {
        if (railRect.isEmpty) return 0f
        val contentH = (railRect.height() - marginVPx * 2f).coerceAtLeast(1f)
        val totalH = currentRailItems().size * railRowHeight
        return (totalH - contentH).coerceAtLeast(0f)
    }

    private fun isKeyPressed(keyId: Int): Boolean {
        for (i in 0 until activePointers.size()) {
            val ps = activePointers.valueAt(i)
            if (ps.key?.id == keyId && !ps.consumed) return true
        }
        return false
    }

    override fun onDraw(canvas: Canvas) {
        // Leave canvas transparent for Theme.Custom so InputView's custom background image displays cleanly
        if (theme !is Theme.Custom) {
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        }

        // 1. Draw left scrollable rail (T9 / Number)
        if (!railRect.isEmpty) {
            drawLeftRail(canvas)
        }

        // 2. Draw all keys
        for (key in keys) {
            drawKey(canvas, key, isKeyPressed(key.id))
        }

        // 3. Draw active long-press popup overlay or 26-key / flick-up preview bubble on top
        val spec = activePopupSpec
        val anchor = activePopupAnchor
        if (spec != null && anchor != null) {
            drawLongPressPopup(canvas, spec, anchor, popupGestureState)
        } else {
            drawKeyPreviewBubble(canvas)
        }
    }

    private fun drawKeyPreviewBubble(canvas: Canvas) {
        if (width <= 0 || height <= 0 || suppressKeyPopupPreview) {
            popupRect.setEmpty()
            return
        }
        var previewPointer: PointerState? = null
        for (i in activePointers.size() - 1 downTo 0) {
            val ps = activePointers.valueAt(i)
            if (ps.consumed || ps.inRail) continue
            val k = ps.key ?: continue
            val showFlick = ps.flickUpActive && k.secondary.isNotEmpty()
            val showAlphaPreview = keyPopupPreviewEnabledCached && k.role == KeyRole.ALPHA
            if (showFlick || showAlphaPreview) {
                previewPointer = ps
                break
            }
        }
        val ps = previewPointer ?: run {
            popupRect.setEmpty()
            return
        }
        val key = ps.key ?: run {
            popupRect.setEmpty()
            return
        }
        val isFlick = ps.flickUpActive && key.secondary.isNotEmpty()
        val label = if (isFlick) key.secondary else key.primary
        if (label.isEmpty()) {
            popupRect.setEmpty()
            return
        }

        val bubbleW = max(key.rect.width() * 1.42f, 44f * density)
        val bubbleH = 48f * density
        val minLeft = 4f * density
        val maxLeft = (width - bubbleW - 4f * density).coerceAtLeast(minLeft)
        val left = (key.rect.centerX() - bubbleW * 0.5f).coerceIn(minLeft, maxLeft)
        val top = (key.rect.top - bubbleH - 6f * density).coerceAtLeast(-58f * density)
        popupRect.set(left, top, left + bubbleW, top + bubbleH)
        if (top < 0f) {
            hadTopOverflowPreview = true
        }

        val radius = 12f * density
        drawPopupElevationShadow(canvas, popupRect, radius)
        if (isFlick) {
            canvas.drawRoundRect(popupRect, radius, radius, popupSelPaint)
            popupTextPaint.color = theme.accentKeyTextColor
        } else {
            canvas.drawRoundRect(popupRect, radius, radius, popupBgPaint)
            canvas.drawRoundRect(popupRect, radius, radius, keyStrokePaint)
            popupTextPaint.color = theme.popupTextColor
        }
        popupTextPaint.textSize = (if (label.length > 1) 20f else 26f) * scaledDensity
        val fm = popupTextPaint.fontMetrics
        val baseline = popupRect.centerY() - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(label, popupRect.centerX(), baseline, popupTextPaint)
    }

    private fun drawPopupElevationShadow(canvas: Canvas, rect: RectF, radius: Float) {
        popupShadowRect.set(
            rect.left - 1.5f * density,
            rect.top + 2.5f * density,
            rect.right + 1.5f * density,
            rect.bottom + 4.5f * density
        )
        canvas.drawRoundRect(popupShadowRect, radius + 1.5f * density, radius + 1.5f * density, popupShadowFarPaint)
        popupShadowRect.set(
            rect.left - 0.5f * density,
            rect.top + 1.2f * density,
            rect.right + 0.5f * density,
            rect.bottom + 2.2f * density
        )
        canvas.drawRoundRect(popupShadowRect, radius + 0.5f * density, radius + 0.5f * density, popupShadowNearPaint)
    }

    private fun drawLeftRail(canvas: Canvas) {
        val items = currentRailItems()
        val rRect = railContentRect()
        if (keyBorder) {
            if (!keyBorderStroke && theme.keyShadowColor != 0) {
                canvas.drawRoundRect(
                    rRect.left,
                    rRect.top + 1f * density,
                    rRect.right,
                    rRect.bottom + 1f * density,
                    keyRadiusPx,
                    keyRadiusPx,
                    shadowPaint
                )
            }
            keyFillPaint.color = theme.altKeyBackgroundColor
            canvas.drawRoundRect(rRect, keyRadiusPx, keyRadiusPx, keyFillPaint)
            if (keyBorderStroke) {
                canvas.drawRoundRect(rRect, keyRadiusPx, keyRadiusPx, keyStrokePaint)
            }
        } else {
            // Borderless mode: clean hairline vertical separator instead of jarring solid box
            canvas.drawLine(
                railRect.right - 0.5f * density,
                rRect.top + 8f * density,
                railRect.right - 0.5f * density,
                rRect.bottom - 8f * density,
                dividerPaint
            )
        }

        canvas.save()
        canvas.clipRect(rRect)
        val isSyllableMode = t9Options.isNotEmpty() && layoutKind == LayoutKind.T9_ZH
        railTextPaint.textSize = (if (isSyllableMode) 15.5f else 17.5f) * scaledDensity
        railTextPaint.color = if (isSyllableMode) theme.keyTextColor else theme.altKeyTextColor
        val fm = railTextPaint.fontMetrics
        val fontCenterOffset = -(fm.ascent + fm.descent) * 0.5f

        var pressedRailIdx = -1
        for (i in 0 until activePointers.size()) {
            val ps = activePointers.valueAt(i)
            if (ps.inRail && !ps.railDragging) pressedRailIdx = ps.pressedRailIndex
        }

        val cx = rRect.centerX()
        val topBase = rRect.top + railContentTopOffset(items.size, rRect.height())
        for (i in items.indices) {
            val top = topBase + i * railRowHeight - railScrollY
            val bot = top + railRowHeight
            if (bot < rRect.top) continue
            if (top > rRect.bottom) break
            if (i == pressedRailIdx) {
                canvas.drawRoundRect(
                    rRect.left + 2f * density,
                    top + 2f * density,
                    rRect.right - 2f * density,
                    bot - 2f * density,
                    keyRadiusPx,
                    keyRadiusPx,
                    pressPaint
                )
            }
            val label = items[i]
            val rowMidY = (top + bot) * 0.5f
            // Optically center punctuation glyphs (full-width `，。？！` ink sits in bottom-left of em-box!)
            if (!isSyllableMode && label.length == 1) {
                railTextPaint.getTextBounds(label, 0, label.length, textBounds)
                if (!textBounds.isEmpty) {
                    railTextPaint.textAlign = Paint.Align.LEFT
                    canvas.drawText(
                        label,
                        cx - textBounds.exactCenterX(),
                        rowMidY - textBounds.exactCenterY(),
                        railTextPaint
                    )
                    railTextPaint.textAlign = Paint.Align.CENTER
                } else {
                    canvas.drawText(label, cx, rowMidY + fontCenterOffset, railTextPaint)
                }
            } else {
                canvas.drawText(label, cx, rowMidY + fontCenterOffset, railTextPaint)
            }
            if (i < items.lastIndex) {
                canvas.drawLine(
                    rRect.left + 8f * density,
                    bot,
                    rRect.right - 8f * density,
                    bot,
                    dividerPaint
                )
            }
        }
        // Subtle scroll hint fade at bottom when scrollable (both bordered and borderless modes)
        val maxScroll = maxRailScroll()
        if (theme !is Theme.Custom && maxScroll > 1f && railScrollY < maxScroll - 1f) {
            val fadeH = 14f * density
            val bg = if (keyBorder) theme.altKeyBackgroundColor else theme.keyboardColor
            if ((bg ushr 24) == 0xFF) {
                if (railFadeBottomCached != rRect.bottom || railFadeColorCached != bg) {
                    railFadePaint.shader = LinearGradient(
                        0f, rRect.bottom - fadeH, 0f, rRect.bottom,
                        bg and 0x00FFFFFF, bg, Shader.TileMode.CLAMP
                    )
                    railFadeBottomCached = rRect.bottom
                    railFadeColorCached = bg
                }
                canvas.drawRect(rRect.left, rRect.bottom - fadeH, rRect.right, rRect.bottom, railFadePaint)
            }
        }
        canvas.restore()
    }

    private fun subduedSecondaryColor(): Int =
        (theme.candidateCommentColor and 0x00FFFFFF) or 0xC8000000.toInt()

    private fun drawKey(canvas: Canvas, key: KeyCell, pressed: Boolean) {
        drawRect.set(
            key.rect.left + marginHPx,
            key.rect.top + marginVPx,
            key.rect.right - marginHPx,
            key.rect.bottom - marginVPx
        )

        val shouldDrawCard = keyBorder || key.isAccentStyle || (key.role == KeyRole.SPACE && !key.isAltStyle)
        if (shouldDrawCard) {
            if (!pressed && keyBorder && !keyBorderStroke && theme.keyShadowColor != 0) {
                val sp = if (key.isAccentStyle) accentShadowPaint else shadowPaint
                canvas.drawRoundRect(
                    drawRect.left,
                    drawRect.top + 1f * density,
                    drawRect.right,
                    drawRect.bottom + 1f * density,
                    keyRadiusPx,
                    keyRadiusPx,
                    sp
                )
            }
            keyFillPaint.color = when {
                key.isAccentStyle -> theme.accentKeyBackgroundColor
                key.role == KeyRole.SPACE -> theme.spaceBarColor
                key.isAltStyle -> theme.altKeyBackgroundColor
                else -> theme.keyBackgroundColor
            }
            canvas.drawRoundRect(drawRect, keyRadiusPx, keyRadiusPx, keyFillPaint)
            if (keyBorder && keyBorderStroke && !key.isAccentStyle) {
                canvas.drawRoundRect(drawRect, keyRadiusPx, keyRadiusPx, keyStrokePaint)
            }
        }

        if (pressed) {
            canvas.drawRoundRect(drawRect, keyRadiusPx, keyRadiusPx, pressPaint)
        }

        val textColor = when {
            key.isAccentStyle -> theme.accentKeyTextColor
            key.role == KeyRole.SHIFT && layoutKind == LayoutKind.ENGLISH && shiftState == ShiftState.UPPER ->
                theme.accentKeyBackgroundColor
            key.isAltStyle -> theme.altKeyTextColor
            else -> theme.keyTextColor
        }
        primaryTextPaint.color = textColor

        val cx = drawRect.centerX()
        val cy = drawRect.centerY()

        when (key.role) {
            KeyRole.BACKSPACE -> drawBackspaceIcon(canvas, cx, cy, textColor)
            KeyRole.ENTER -> {
                if (!drawEnterIcon(canvas, cx, cy, textColor, key.primary)) {
                    primaryTextPaint.textSize = 15f * scaledDensity
                    val fm = primaryTextPaint.fontMetrics
                    canvas.drawText(key.primary, cx, cy - (fm.ascent + fm.descent) * 0.5f, primaryTextPaint)
                }
            }
            KeyRole.SHIFT -> {
                if (layoutKind == LayoutKind.ENGLISH) {
                    drawShiftIcon(canvas, cx, cy, textColor, shiftState)
                } else {
                    primaryTextPaint.textSize = (if (key.primary == "'") 18f else 14.5f) * scaledDensity
                    val fm = primaryTextPaint.fontMetrics
                    canvas.drawText(key.primary, cx, cy - (fm.ascent + fm.descent) * 0.5f, primaryTextPaint)
                }
            }
            KeyRole.T9_DIGIT -> {
                primaryTextPaint.textSize = (if (key.codeChar == '1') 15f else 18.5f) * scaledDensity
                secondaryTextPaint.textSize = 10.5f * scaledDensity
                secondaryTextPaint.color = subduedSecondaryColor()
                val pfm = primaryTextPaint.fontMetrics
                val sfm = secondaryTextPaint.fontMetrics
                // Main letters centered slightly low, digit subtly above (WeChat/iOS T9 proportion)
                val pBase = cy + 6f * density - (pfm.ascent + pfm.descent) * 0.5f
                val sBase = cy - 11f * density - (sfm.ascent + sfm.descent) * 0.5f
                canvas.drawText(key.secondary, cx, sBase, secondaryTextPaint)
                if (key.codeChar != '1') {
                    primaryTextPaint.letterSpacing = 0.03f
                }
                canvas.drawText(key.primary, cx, pBase, primaryTextPaint)
                if (key.codeChar != '1') {
                    primaryTextPaint.letterSpacing = 0f
                }
            }
            KeyRole.ALPHA -> {
                primaryTextPaint.textSize = 20f * scaledDensity
                val fm = primaryTextPaint.fontMetrics
                val yOffset = if (key.secondary.isNotEmpty()) 1.2f * density else 0f
                canvas.drawText(key.primary, cx, cy + yOffset - (fm.ascent + fm.descent) * 0.5f, primaryTextPaint)
                if (key.secondary.isNotEmpty()) {
                    secondaryTextPaint.textSize = 9.5f * scaledDensity
                    secondaryTextPaint.color = subduedSecondaryColor()
                    canvas.drawText(
                        key.secondary,
                        drawRect.right - 5.5f * density,
                        drawRect.top + 9.5f * density,
                        secondaryTextPaint
                    )
                }
            }
            KeyRole.NUMBER_CHAR -> {
                primaryTextPaint.textSize = 22f * scaledDensity
                val fm = primaryTextPaint.fontMetrics
                canvas.drawText(key.primary, cx, cy - (fm.ascent + fm.descent) * 0.5f, primaryTextPaint)
            }
            KeyRole.UNLOCK_OR_COMMA -> {
                primaryTextPaint.textSize = (if (hasLocks) 14f else 18f) * scaledDensity
                if (!hasLocks && key.primary.length == 1) {
                    // Optically center full-width Chinese comma whose ink sits in bottom-left of em-box
                    primaryTextPaint.getTextBounds(key.primary, 0, key.primary.length, textBounds)
                    if (!textBounds.isEmpty) {
                        primaryTextPaint.textAlign = Paint.Align.LEFT
                        canvas.drawText(
                            key.primary,
                            cx - textBounds.exactCenterX(),
                            cy - textBounds.exactCenterY(),
                            primaryTextPaint
                        )
                        primaryTextPaint.textAlign = Paint.Align.CENTER
                    } else {
                        val fm = primaryTextPaint.fontMetrics
                        canvas.drawText(key.primary, cx, cy - (fm.ascent + fm.descent) * 0.5f, primaryTextPaint)
                    }
                } else {
                    val fm = primaryTextPaint.fontMetrics
                    canvas.drawText(key.primary, cx, cy - (fm.ascent + fm.descent) * 0.5f, primaryTextPaint)
                }
                if (key.secondary.isNotEmpty()) {
                    secondaryTextPaint.textSize = 9.5f * scaledDensity
                    secondaryTextPaint.color = subduedSecondaryColor()
                    canvas.drawText(
                        key.secondary,
                        drawRect.right - 6.5f * density,
                        drawRect.top + 10.5f * density,
                        secondaryTextPaint
                    )
                }
            }
            else -> {
                primaryTextPaint.textSize = when (key.role) {
                    KeyRole.SPACE -> 14f * scaledDensity
                    KeyRole.SYMBOL_DIRECT -> if (key.primary.length == 1) 17.5f * scaledDensity else 14f * scaledDensity
                    else -> 14f * scaledDensity
                }
                if (key.role == KeyRole.SYMBOL_DIRECT && key.primary.length == 1 && key.primary[0].code > 0x7F) {
                    primaryTextPaint.getTextBounds(key.primary, 0, key.primary.length, textBounds)
                    if (!textBounds.isEmpty) {
                        primaryTextPaint.textAlign = Paint.Align.LEFT
                        canvas.drawText(
                            key.primary,
                            cx - textBounds.exactCenterX(),
                            cy - textBounds.exactCenterY(),
                            primaryTextPaint
                        )
                        primaryTextPaint.textAlign = Paint.Align.CENTER
                    } else {
                        val fm = primaryTextPaint.fontMetrics
                        canvas.drawText(key.primary, cx, cy - (fm.ascent + fm.descent) * 0.5f, primaryTextPaint)
                    }
                } else {
                    val fm = primaryTextPaint.fontMetrics
                    canvas.drawText(key.primary, cx, cy - (fm.ascent + fm.descent) * 0.5f, primaryTextPaint)
                }
                if (key.secondary.isNotEmpty()) {
                    secondaryTextPaint.textSize = 9.5f * scaledDensity
                    secondaryTextPaint.color = subduedSecondaryColor()
                    canvas.drawText(
                        key.secondary,
                        drawRect.right - 6f * density,
                        drawRect.top + 10f * density,
                        secondaryTextPaint
                    )
                }
            }
        }
    }

    private fun drawEnterIcon(canvas: Canvas, cx: Float, cy: Float, color: Int, label: String): Boolean {
        iconStrokePaint.color = color
        iconStrokePaint.strokeWidth = 1.9f * density
        when (label) {
            "换行" -> {
                // Crisp bent return arrow (↵)
                val hw = 8.5f * density
                val hh = 5.5f * density
                iconPath.reset()
                iconPath.moveTo(cx + hw * 0.85f, cy - hh)
                iconPath.lineTo(cx + hw * 0.85f, cy + hh * 0.35f)
                iconPath.lineTo(cx - hw * 0.8f, cy + hh * 0.35f)
                canvas.drawPath(iconPath, iconStrokePaint)
                val tipX = cx - hw * 0.85f
                val tipY = cy + hh * 0.35f
                val arm = 3.8f * density
                iconPath.reset()
                iconPath.moveTo(tipX + arm, tipY - arm)
                iconPath.lineTo(tipX, tipY)
                iconPath.lineTo(tipX + arm, tipY + arm)
                canvas.drawPath(iconPath, iconStrokePaint)
                return true
            }
            "搜索" -> {
                // Crisp search magnifier
                val r = 5.6f * density
                val ox = cx - 1.5f * density
                val oy = cy - 1.5f * density
                canvas.drawCircle(ox, oy, r, iconStrokePaint)
                canvas.drawLine(
                    ox + r * 0.72f,
                    oy + r * 0.72f,
                    ox + r * 1.48f,
                    oy + r * 1.48f,
                    iconStrokePaint
                )
                return true
            }
            "完成" -> {
                // Crisp checkmark
                val s = 7.5f * density
                iconPath.reset()
                iconPath.moveTo(cx - s * 0.85f, cy + s * 0.05f)
                iconPath.lineTo(cx - s * 0.2f, cy + s * 0.7f)
                iconPath.lineTo(cx + s * 0.9f, cy - s * 0.55f)
                canvas.drawPath(iconPath, iconStrokePaint)
                return true
            }
            "发送" -> {
                // Crisp paper plane icon
                val w = 8.5f * density
                val h = 7.2f * density
                iconPath.reset()
                iconPath.moveTo(cx - w, cy - h * 0.85f)
                iconPath.lineTo(cx + w, cy)
                iconPath.lineTo(cx - w, cy + h * 0.85f)
                iconPath.lineTo(cx - w * 0.55f, cy)
                iconPath.close()
                iconFillPaint.color = color
                canvas.drawPath(iconPath, iconFillPaint)
                return true
            }
            "前往", "下一项" -> {
                // Crisp right arrow
                val hw = 7.5f * density
                val arm = 4.5f * density
                canvas.drawLine(cx - hw, cy, cx + hw, cy, iconStrokePaint)
                iconPath.reset()
                iconPath.moveTo(cx + hw - arm, cy - arm)
                iconPath.lineTo(cx + hw, cy)
                iconPath.lineTo(cx + hw - arm, cy + arm)
                canvas.drawPath(iconPath, iconStrokePaint)
                return true
            }
            else -> return false
        }
    }

    private fun drawShiftIcon(canvas: Canvas, cx: Float, cy: Float, color: Int, state: ShiftState) {
        val s = 8.5f * density
        val yShift = if (state == ShiftState.LOCKED) -1.2f * density else 0f
        iconPath.reset()
        iconPath.moveTo(cx, cy - s + yShift)
        iconPath.lineTo(cx + s * 0.92f, cy + s * 0.08f + yShift)
        iconPath.lineTo(cx + s * 0.42f, cy + s * 0.08f + yShift)
        iconPath.lineTo(cx + s * 0.42f, cy + s * 0.82f + yShift)
        iconPath.lineTo(cx - s * 0.42f, cy + s * 0.82f + yShift)
        iconPath.lineTo(cx - s * 0.42f, cy + s * 0.08f + yShift)
        iconPath.lineTo(cx - s * 0.92f, cy + s * 0.08f + yShift)
        iconPath.close()

        if (state == ShiftState.LOWER) {
            iconStrokePaint.color = color
            iconStrokePaint.strokeWidth = 1.75f * density
            canvas.drawPath(iconPath, iconStrokePaint)
        } else {
            iconFillPaint.color = color
            canvas.drawPath(iconPath, iconFillPaint)
            if (state == ShiftState.LOCKED) {
                val barY = cy + s * 1.18f + yShift
                iconStrokePaint.color = color
                iconStrokePaint.strokeWidth = 1.9f * density
                canvas.drawLine(cx - s * 0.55f, barY, cx + s * 0.55f, barY, iconStrokePaint)
            }
        }
    }

    private fun drawBackspaceIcon(canvas: Canvas, cx: Float, cy: Float, color: Int) {
        val hw = 10f * density
        val hh = 6.8f * density
        val tipX = cx - hw
        val bodyLeft = cx - hw * 0.42f
        val bodyRight = cx + hw * 0.92f

        iconPath.reset()
        iconPath.moveTo(tipX, cy)
        iconPath.lineTo(bodyLeft, cy - hh)
        iconPath.lineTo(bodyRight, cy - hh)
        iconPath.lineTo(bodyRight, cy + hh)
        iconPath.lineTo(bodyLeft, cy + hh)
        iconPath.close()

        iconStrokePaint.color = color
        iconStrokePaint.strokeWidth = 1.7f * density
        canvas.drawPath(iconPath, iconStrokePaint)

        // Inner '×' centered inside the rectangular body
        val xCx = (bodyLeft + bodyRight) * 0.5f + 0.4f * density
        val xr = 2.9f * density
        canvas.drawLine(xCx - xr, cy - xr, xCx + xr, cy + xr, iconStrokePaint)
        canvas.drawLine(xCx + xr, cy - xr, xCx - xr, cy + xr, iconStrokePaint)
    }

    private fun drawPopupCell(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        label: String,
        selected: Boolean
    ) {
        if (selected) {
            popupCellRect.set(
                left + 2f * density,
                top + 2f * density,
                left + width - 2f * density,
                top + height - 2f * density
            )
            canvas.drawRoundRect(popupCellRect, 8f * density, 8f * density, popupSelPaint)
            popupTextPaint.color = theme.accentKeyTextColor
        } else {
            popupTextPaint.color = theme.popupTextColor
        }
        val fm = popupTextPaint.fontMetrics
        val baseline = top + height * 0.5f - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(label, left + width * 0.5f, baseline, popupTextPaint)
    }

    private fun drawLongPressPopup(
        canvas: Canvas,
        spec: T9PopupMapping.PopupSpec,
        anchor: RectF,
        gesture: T9PopupMapping.GestureState
    ) {
        if (width <= 0 || height <= 0) return
        val padH = 4f * density
        val padTop = 4f * density
        val padBottom = 4f * density
        val rowGap = 2f * density
        val cellW = (36f * density).coerceAtMost(((width - 20f * density) / 3f).coerceAtLeast(24f * density))
        val rowH = 31f * density
        val caseStripH = if (spec.supportsCaseToggle) 14f * density else 0f

        val totalW = cellW * 3f + padH * 2f
        val totalH = padTop + rowH + rowGap + rowH + caseStripH + padBottom
        val minLeft = 6f * density
        val maxLeft = (width - totalW - 6f * density).coerceAtLeast(minLeft)
        val desiredLeft = anchor.centerX() - totalW * 0.5f
        val left = desiredLeft.coerceIn(minLeft, maxLeft)
        // Clamp above keyboard top while staying inside the topBar + preeditBar IME window budget (~72dp)
        val top = (anchor.top - totalH - 6f * density).coerceAtLeast(-68f * density)
        popupRect.set(left, top, left + totalW, top + totalH)

        val popupRadius = 12f * density
        drawPopupElevationShadow(canvas, popupRect, popupRadius)
        canvas.drawRoundRect(popupRect, popupRadius, popupRadius, popupBgPaint)
        canvas.drawRoundRect(popupRect, popupRadius, popupRadius, keyStrokePaint)

        val innerLeft = left + padH
        val row0Top = top + padTop
        val row1Top = row0Top + rowH + rowGap
        val upper = gesture.uppercase
        val sel = gesture.selectedSlot

        popupTextPaint.textSize = 16.5f * scaledDensity

        // Top row: 1 centered cell (`[b]`) or 2 centered cells (`[q, r]`, `[/, :]`)
        if (spec.top.size == 1) {
            drawPopupCell(
                canvas = canvas,
                left = innerLeft + cellW,
                top = row0Top,
                width = cellW,
                height = rowH,
                label = spec.labelForSlot(T9PopupMapping.SLOT_TOP_SINGLE, upper),
                selected = sel == T9PopupMapping.SLOT_TOP_SINGLE
            )
        } else if (spec.top.size >= 2) {
            drawPopupCell(
                canvas = canvas,
                left = innerLeft + cellW * 0.5f,
                top = row0Top,
                width = cellW,
                height = rowH,
                label = spec.labelForSlot(T9PopupMapping.SLOT_TOP_LEFT, upper),
                selected = sel == T9PopupMapping.SLOT_TOP_LEFT
            )
            drawPopupCell(
                canvas = canvas,
                left = innerLeft + cellW * 1.5f,
                top = row0Top,
                width = cellW,
                height = rowH,
                label = spec.labelForSlot(T9PopupMapping.SLOT_TOP_RIGHT, upper),
                selected = sel == T9PopupMapping.SLOT_TOP_RIGHT
            )
        }

        // Bottom row: [left, center digit, right]
        drawPopupCell(
            canvas = canvas,
            left = innerLeft,
            top = row1Top,
            width = cellW,
            height = rowH,
            label = spec.labelForSlot(T9PopupMapping.SLOT_LEFT, upper),
            selected = sel == T9PopupMapping.SLOT_LEFT
        )
        drawPopupCell(
            canvas = canvas,
            left = innerLeft + cellW,
            top = row1Top,
            width = cellW,
            height = rowH,
            label = spec.labelForSlot(T9PopupMapping.SLOT_CENTER, upper),
            selected = sel == T9PopupMapping.SLOT_CENTER
        )
        drawPopupCell(
            canvas = canvas,
            left = innerLeft + cellW * 2f,
            top = row1Top,
            width = cellW,
            height = rowH,
            label = spec.labelForSlot(T9PopupMapping.SLOT_RIGHT, upper),
            selected = sel == T9PopupMapping.SLOT_RIGHT
        )

        // Subtle swipe-down case toggle indicator on letter keys (`2`..`9`)
        if (spec.supportsCaseToggle) {
            val stripTop = row1Top + rowH + 1f * density
            canvas.drawLine(
                popupRect.left + 8f * density,
                stripTop,
                popupRect.right - 8f * density,
                stripTop,
                dividerPaint
            )
            val stripCenterY = stripTop + (caseStripH - 1f * density) * 0.5f
            val centerX = popupRect.centerX()
            secondaryTextPaint.textSize = 10f * scaledDensity
            val fm = secondaryTextPaint.fontMetrics
            val baseline = stripCenterY - (fm.ascent + fm.descent) * 0.5f
            if (upper) {
                val pillW = 34f * density
                val pillH = 12f * density
                popupCellRect.set(
                    centerX - pillW * 0.5f,
                    stripCenterY - pillH * 0.5f,
                    centerX + pillW * 0.5f,
                    stripCenterY + pillH * 0.5f
                )
                canvas.drawRoundRect(popupCellRect, 6f * density, 6f * density, popupSelPaint)
                secondaryTextPaint.color = theme.accentKeyTextColor
                canvas.drawText("⇧ A", centerX, baseline, secondaryTextPaint)
            } else {
                secondaryTextPaint.color = theme.altKeyTextColor
                canvas.drawText("↓ A", centerX, baseline, secondaryTextPaint)
            }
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

    private fun currentBiasBucket(isT9: Boolean): TouchDriftModel.BiasBucket {
        val isLandscape = resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE
        return when {
            isT9 && isLandscape -> TouchDriftModel.BiasBucket.T9_LANDSCAPE
            isT9 -> TouchDriftModel.BiasBucket.T9_PORTRAIT
            isLandscape -> TouchDriftModel.BiasBucket.QWERTY_LANDSCAPE
            else -> TouchDriftModel.BiasBucket.QWERTY_PORTRAIT
        }
    }

    fun discardTouchSupervisionSession() {
        supervisedTaps.clear()
        supervisedBucket = null
        supervisedSessionDirty = false
    }

    /**
     * Stage supervised touch-drift feedback for a Top-1 commit; finalized on the next forward action
     * or canceled if the user immediately deletes the just-committed text.
     */
    fun stageSupervisedTop1Commit(preeditSpanTexts: List<String>) {
        confirmPendingTouchSupervision()
        if (!touchLearningEnabled || supervisedSessionDirty || supervisedTaps.isEmpty()) {
            discardTouchSupervisionSession()
            return
        }
        val bucket = supervisedBucket
        if (bucket == null || charKeyGeoms.isEmpty()) {
            discardTouchSupervisionSession()
            return
        }
        val expected = TouchDriftModel.pinyinSpansToExpectedKeys(preeditSpanTexts, isT9 = supervisedIsT9)
        if (expected != null && expected.length == supervisedTaps.size) {
            pendingTouchSupervision = PendingTouchSupervision(
                bucket = bucket,
                taps = ArrayList(supervisedTaps),
                expectedKeys = expected,
                geoms = ArrayList(charKeyGeoms),
                isT9 = supervisedIsT9
            )
        }
        discardTouchSupervisionSession()
    }

    fun confirmPendingTouchSupervision() {
        val pending = pendingTouchSupervision ?: return
        pendingTouchSupervision = null
        val accepted = touchDrift.recordSupervisedCommit(
            bucket = pending.bucket,
            taps = pending.taps,
            expectedKeys = pending.expectedKeys,
            allCharKeys = pending.geoms,
            isT9 = pending.isT9
        )
        if (accepted > 0) {
            TouchDriftStore.maybePersistAsync(context)
        }
    }

    fun cancelPendingTouchSupervision() {
        pendingTouchSupervision = null
    }

    private fun recordSupervisedTapCandidate(
        bucket: TouchDriftModel.BiasBucket,
        rawX: Float,
        rawY: Float,
        isT9: Boolean
    ) {
        if (!touchLearningEnabled) {
            supervisedSessionDirty = true
            return
        }
        if (supervisedBucket == null) {
            supervisedBucket = bucket
            supervisedIsT9 = isT9
        }
        if (supervisedBucket == bucket && supervisedIsT9 == isT9 && supervisedTaps.size < 64) {
            supervisedTaps.add(TouchDriftModel.RawTap(rawX, rawY))
        } else {
            supervisedSessionDirty = true
        }
    }

    private fun fireKeyAction(key: KeyCell, touchX: Float = Float.NaN, touchY: Float = Float.NaN) {
        TouchDriftStore.ensureLoaded(context)
        val driftEnabled = !touchX.isNaN() && !touchY.isNaN() &&
            charKeyGeoms.isNotEmpty() &&
            touchDriftEnabledCached
        when (key.role) {
            KeyRole.T9_DIGIT -> {
                InputFeedbacks.soundEffect(InputFeedbacks.SoundEffect.Standard)
                if (driftEnabled && layoutKind == LayoutKind.T9_ZH && key.codeChar in '2'..'9') {
                    val bucket = currentBiasBucket(isT9 = true)
                    val pressedGeom = key.keyGeom ?: TouchDriftModel.KeyGeom(
                        key.codeChar,
                        key.rect.left,
                        key.rect.top,
                        key.rect.right,
                        key.rect.bottom
                    )
                    val res = touchDrift.resolveSpatialKey(
                        bucket = bucket,
                        rawX = touchX,
                        rawY = touchY,
                        pressedKey = pressedGeom,
                        allCharKeys = charKeyGeoms,
                        isT9 = true,
                        allowLearning = touchLearningEnabled
                    )
                    recordSupervisedTapCandidate(bucket, touchX, touchY, isT9 = true)
                    TouchDriftStore.maybePersistAsync(context)
                    listener?.onT9Digit(res.primaryChar, res.altsPacked)
                } else {
                    supervisedSessionDirty = true
                    listener?.onT9Digit(key.codeChar, 0L)
                }
            }
            KeyRole.ALPHA -> {
                InputFeedbacks.soundEffect(InputFeedbacks.SoundEffect.Standard)
                if (driftEnabled && layoutKind == LayoutKind.QWERTY_ZH && key.codeChar.lowercaseChar() in 'a'..'z') {
                    val bucket = currentBiasBucket(isT9 = false)
                    val pressedGeom = key.keyGeom ?: TouchDriftModel.KeyGeom(
                        key.codeChar,
                        key.rect.left,
                        key.rect.top,
                        key.rect.right,
                        key.rect.bottom
                    )
                    val res = touchDrift.resolveSpatialKey(
                        bucket = bucket,
                        rawX = touchX,
                        rawY = touchY,
                        pressedKey = pressedGeom,
                        allCharKeys = charKeyGeoms,
                        isT9 = false,
                        allowLearning = touchLearningEnabled
                    )
                    recordSupervisedTapCandidate(bucket, touchX, touchY, isT9 = false)
                    TouchDriftStore.maybePersistAsync(context)
                    listener?.onAlphaChar(res.primaryChar, res.altsPacked)
                } else {
                    supervisedSessionDirty = true
                    listener?.onAlphaChar(key.codeChar, 0L)
                }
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

    fun clearPressedState() {
        cancelAllPointers()
        invalidate()
    }

    override fun onDetachedFromWindow() {
        cancelAllPointers()
        super.onDetachedFromWindow()
    }

    override fun computeScroll() {
        if (railScroller.computeScrollOffset()) {
            railScrollY = railScroller.currY.toFloat().coerceIn(0f, maxRailScroll())
            postInvalidateOnAnimation()
        }
    }

    private fun invalidateWithPopup(hadNegativePopup: Boolean = false) {
        invalidate()
        val overlapsTop = hadNegativePopup ||
            hadTopOverflowPreview ||
            popupRect.top < 0f ||
            (activePopupAnchor != null && activePopupAnchor!!.top < 80f * density)
        if (overlapsTop) {
            if (activePopupSpec == null && !hasActiveTopOverflowPreview()) {
                hadTopOverflowPreview = false
            }
            (rootView ?: parent as? View)?.invalidate()
        }
    }

    private fun hasActiveTopOverflowPreview(): Boolean {
        for (i in 0 until activePointers.size()) {
            val ps = activePointers.valueAt(i)
            val k = ps.key ?: continue
            if (!ps.consumed && (ps.flickUpActive || (keyPopupPreviewEnabledCached && !suppressKeyPopupPreview && k.role == KeyRole.ALPHA))) {
                if (k.rect.top < 64f * density) return true
            }
        }
        return false
    }

    private fun cancelAllPointers() {
        val hadNegativePopup = hadTopOverflowPreview ||
            popupRect.top < 0f ||
            (activePopupAnchor != null && activePopupAnchor!!.top < 80f * density)
        var hadBsGlide = false
        for (i in 0 until activePointers.size()) {
            if (activePointers.valueAt(i).bsGliding) {
                hadBsGlide = true
                break
            }
        }
        handler.removeCallbacks(backspaceRepeatRunnable)
        handler.removeCallbacks(longPressRunnable)
        railScroller.forceFinished(true)
        railVelocityTracker?.recycle()
        railVelocityTracker = null
        activeRepeatKey = null
        activeLongPressPointerId = -1
        activePopupSpec = null
        activePopupAnchor = null
        popupGestureState = T9PopupMapping.GestureState()
        popupRect.setEmpty()
        hadTopOverflowPreview = false
        activePointers.clear()
        if (hadBsGlide) {
            listener?.onBackspaceGlideCancel()
        }
        if (hadNegativePopup) {
            (rootView ?: parent as? View)?.invalidate()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val idx = event.actionIndex
        val pid = event.getPointerId(idx)

        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (action == MotionEvent.ACTION_POINTER_DOWN) {
                    for (i in 0 until activePointers.size()) {
                        if (activePointers.valueAt(i).bsGliding) {
                            return true
                        }
                    }
                }
                val x = event.getX(idx)
                val y = event.getY(idx)

                // If a long-press popup was active on another finger, commit/dismiss it before rollover
                activePopupSpec?.let { spec ->
                    val hadNeg = popupRect.top < 0f || (activePopupAnchor != null && activePopupAnchor!!.top < 80f * density)
                    val committed = spec.labelForSlot(popupGestureState.selectedSlot, popupGestureState.uppercase)
                    activePopupSpec = null
                    activePopupAnchor = null
                    popupGestureState = T9PopupMapping.GestureState()
                    activeLongPressPointerId = -1
                    popupRect.setEmpty()
                    if (hadNeg) (rootView ?: parent as? View)?.invalidate()
                    if (committed.isNotEmpty()) {
                        listener?.onDirectCommit(committed, fromLongPressPopup = true)
                    }
                }

                // Multi-touch rollover: commit any previous unconsumed primary/punctuation/space key immediately
                for (i in 0 until activePointers.size()) {
                    val prev = activePointers.valueAt(i)
                    if (prev.consumed) continue
                    val pk = prev.key ?: continue
                    val rolloverEligible =
                        pk.role == KeyRole.T9_DIGIT ||
                            pk.role == KeyRole.ALPHA ||
                            pk.role == KeyRole.NUMBER_CHAR ||
                            pk.role == KeyRole.SYMBOL_DIRECT ||
                            pk.role == KeyRole.UNLOCK_OR_COMMA ||
                            (pk.role == KeyRole.SPACE && prev.spaceMovedSteps == 0)
                    if (rolloverEligible) {
                        prev.consumed = true
                        handler.removeCallbacks(longPressRunnable)
                        if (prev.flickUpActive && pk.secondary.isNotEmpty()) {
                            prev.flickUpActive = false
                            InputFeedbacks.soundEffect(InputFeedbacks.SoundEffect.Standard)
                            if (layoutKind == LayoutKind.ENGLISH && pk.secondary == "'") {
                                listener?.onAlphaChar('\'')
                            } else {
                                listener?.onDirectCommit(pk.secondary, fromLongPressPopup = true)
                            }
                        } else {
                            // Use initial landing coordinates (pressX/Y), never lift-off slide (lastX/Y)
                            fireKeyAction(pk, prev.pressX, prev.pressY)
                        }
                    }
                }

                val inRail = !railRect.isEmpty && railRect.contains(x, y)
                if (inRail) {
                    if (activeRepeatKey != null) {
                        activeRepeatKey = null
                        handler.removeCallbacks(backspaceRepeatRunnable)
                    }
                    railScroller.forceFinished(true)
                    railVelocityTracker?.recycle()
                    railVelocityTracker = VelocityTracker.obtain().apply { addMovement(event) }
                    val items = currentRailItems()
                    val rRect = railContentRect()
                    val topBase = rRect.top + railContentTopOffset(items.size, rRect.height())
                    val rIdx = ((y - topBase + railScrollY) / railRowHeight).toInt()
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
                    } else {
                        if (activeRepeatKey != null) {
                            activeRepeatKey = null
                            handler.removeCallbacks(backspaceRepeatRunnable)
                        }
                        if (hit.role == KeyRole.T9_DIGIT ||
                            hit.role == KeyRole.SPACE ||
                            hit.role == KeyRole.SWITCH_LANG ||
                            (hit.role == KeyRole.UNLOCK_OR_COMMA && !hasLocks) ||
                            (hit.role == KeyRole.SHIFT && layoutKind == LayoutKind.ENGLISH) ||
                            (hit.role == KeyRole.ALPHA && hit.secondary.isNotEmpty())
                        ) {
                            activeLongPressPointerId = pid
                            handler.removeCallbacks(longPressRunnable)
                            val delayMs = NonaPrefs.getInstance().keyboard.longPressDelay.getValue().toLong()
                            handler.postDelayed(longPressRunnable, delayMs)
                        }
                    }
                    invalidateWithPopup(
                        hadNegativePopup = keyPopupPreviewEnabledCached &&
                            !suppressKeyPopupPreview &&
                            hit.role == KeyRole.ALPHA &&
                            hit.rect.top < 64f * density
                    )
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
                        railVelocityTracker?.addMovement(event)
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

                    // Active 2D long-press popup directional gesture (anchored to long-press origin)
                    val spec = activePopupSpec
                    if (spec != null && pId == activeLongPressPointerId) {
                        val unlockRadius = max(touchSlop * 0.75f, 12f * density)
                        val downThreshold = max(unlockRadius * 1.25f, 22f * density)
                        val res = T9PopupMapping.resolveGesture(
                            spec = spec,
                            dxPx = x - popupOriginX,
                            dyPx = y - popupOriginY,
                            unlockRadiusPx = unlockRadius,
                            downToggleDistancePx = downThreshold,
                            prev = popupGestureState
                        )
                        if (res.caseToggled) {
                            InputFeedbacks.hapticFeedback(this)
                        }
                        if (res.state != popupGestureState) {
                            popupGestureState = res.state
                            invalidateWithPopup()
                        }
                        ps.lastX = x
                        ps.lastY = y
                        continue
                    }

                    val key = ps.key
                    if (key?.role == KeyRole.SPACE && !ps.consumed) {
                        val swipeEnabled = NonaPrefs.getInstance().keyboard.spaceSwipeMoveCursor.getValue()
                        if (swipeEnabled) {
                            val dx = x - ps.downX
                            val deadzonePx = 28f * density
                            if (ps.spaceMovedSteps != 0 || abs(dx) >= deadzonePx) {
                                val stepPx = 18f * density
                                val adjustedDx = if (dx >= 0f) (dx - deadzonePx).coerceAtLeast(0f) else (dx + deadzonePx).coerceAtMost(0f)
                                val totalSteps = (adjustedDx / stepPx).toInt() + if (dx >= deadzonePx) 1 else if (dx <= -deadzonePx) -1 else 0
                                if (totalSteps != ps.spaceMovedSteps) {
                                    val delta = totalSteps - ps.spaceMovedSteps
                                    ps.spaceMovedSteps = totalSteps
                                    handler.removeCallbacks(longPressRunnable)
                                    if (NonaPrefs.getInstance().keyboard.hapticOnRepeat.getValue()) {
                                        InputFeedbacks.hapticFeedback(this)
                                    }
                                    listener?.onSpaceSwipeCursor(delta)
                                }
                            } else {
                                // Before cursor-swipe activates, dragging vertically off Space cancels press/long-press
                                val padY = 12f * density
                                if (y < key.rect.top - padY || y > key.rect.bottom + padY) {
                                    if (pId == activeLongPressPointerId) handler.removeCallbacks(longPressRunnable)
                                    ps.key = null
                                    ps.consumed = true
                                    invalidate()
                                }
                            }
                        } else if (abs(x - ps.downX) > touchSlop * 1.5f || abs(y - ps.downY) > touchSlop * 1.5f) {
                            if (pId == activeLongPressPointerId) handler.removeCallbacks(longPressRunnable)
                            val pad = 10f * density
                            val stillSticky = x >= key.rect.left - pad && x <= key.rect.right + pad &&
                                y >= key.rect.top - pad && y <= key.rect.bottom + pad
                            if (!stillSticky) {
                                ps.key = null
                                ps.consumed = true
                                invalidate()
                            }
                        }
                    } else if (key?.role == KeyRole.BACKSPACE) {
                        if (!isComposing) {
                            val dxLeft = ps.downX - x
                            if (!ps.consumed && !ps.bsGliding && dxLeft >= 26f * density) {
                                ps.bsGliding = true
                                ps.consumed = true
                                activeRepeatKey = null
                                handler.removeCallbacks(backspaceRepeatRunnable)
                                val steps = ((dxLeft - 26f * density) / (22f * density)).toInt() + 1
                                ps.bsGlideSteps = steps
                                InputFeedbacks.hapticFeedback(this)
                                listener?.onBackspaceGlideUpdate(steps)
                                invalidate()
                            } else if (ps.bsGliding) {
                                val nextSteps = if (dxLeft < 16f * density) {
                                    0
                                } else {
                                    ((dxLeft - 26f * density).coerceAtLeast(0f) / (22f * density)).toInt() + 1
                                }
                                if (nextSteps != ps.bsGlideSteps) {
                                    ps.bsGlideSteps = nextSteps
                                    if (NonaPrefs.getInstance().keyboard.hapticOnRepeat.getValue() || nextSteps == 0) {
                                        InputFeedbacks.hapticFeedback(this)
                                    }
                                    listener?.onBackspaceGlideUpdate(nextSteps)
                                }
                            } else {
                                val pad = 12f * density
                                val outVertical = y < key.rect.top - pad || y > key.rect.bottom + pad
                                val outRight = x > key.rect.right + pad
                                val outLeftAfterRepeat = ps.consumed && x < key.rect.left - pad
                                if (outVertical || outRight || outLeftAfterRepeat) {
                                    activeRepeatKey = null
                                    handler.removeCallbacks(backspaceRepeatRunnable)
                                    ps.key = null
                                    ps.consumed = true
                                    invalidate()
                                }
                            }
                        } else if (!ps.consumed && ps.downX - x > 44f * density) {
                            ps.consumed = true
                            activeRepeatKey = null
                            handler.removeCallbacks(backspaceRepeatRunnable)
                            InputFeedbacks.hapticFeedback(this, longPress = true)
                            listener?.onBackspaceSwipeLeft()
                        } else {
                            // Cancel backspace tap/repeat if dragged off key (preserving leftward swipe corridor)
                            val pad = 12f * density
                            val outVertical = y < key.rect.top - pad || y > key.rect.bottom + pad
                            val outRight = x > key.rect.right + pad
                            val outLeftAfterRepeat = ps.consumed && x < key.rect.left - pad
                            if (outVertical || outRight || outLeftAfterRepeat) {
                                activeRepeatKey = null
                                handler.removeCallbacks(backspaceRepeatRunnable)
                                ps.key = null
                                ps.consumed = true
                                invalidate()
                            }
                        }
                    } else if (!ps.consumed && key != null) {
                        val supportsFlickUp = flickUpEnabledCached &&
                            key.secondary.isNotEmpty() &&
                            (key.role == KeyRole.T9_DIGIT ||
                                key.role == KeyRole.ALPHA ||
                                (key.role == KeyRole.UNLOCK_OR_COMMA && !hasLocks))
                        val flickRes = if (supportsFlickUp) {
                            FlickUpGesture.evaluate(
                                downX = ps.pressX,
                                downY = ps.pressY,
                                curX = x,
                                curY = y,
                                keyWidthPx = key.rect.width(),
                                keyHeightPx = key.rect.height(),
                                density = density,
                                touchSlopPx = touchSlop,
                                wasActive = ps.flickUpActive,
                                hasDriftedKey = ps.driftedKey
                            )
                        } else {
                            FlickUpGesture.Result.OUTSIDE
                        }
                        if (flickRes == FlickUpGesture.Result.ACTIVE) {
                            if (!ps.flickUpActive) {
                                ps.flickUpActive = true
                                if (pId == activeLongPressPointerId) {
                                    handler.removeCallbacks(longPressRunnable)
                                }
                                InputFeedbacks.hapticFeedback(this)
                                invalidateWithPopup(hadNegativePopup = key.rect.top < 64f * density)
                            }
                        } else if (ps.flickUpActive) {
                            ps.flickUpActive = false
                            invalidateWithPopup(hadNegativePopup = key.rect.top < 64f * density)
                        } else if (flickRes == FlickUpGesture.Result.CORRIDOR) {
                            // Inside strict straight-up corridor before activation threshold:
                            // cancel long-press without retargeting to the row above
                            if (pId == activeLongPressPointerId && ps.pressY - y > touchSlop * 1.5f) {
                                handler.removeCallbacks(longPressRunnable)
                            }
                        } else if (abs(x - ps.downX) > touchSlop * 1.5f || abs(y - ps.downY) > touchSlop * 1.5f) {
                            if (pId == activeLongPressPointerId) {
                                handler.removeCallbacks(longPressRunnable)
                            }
                            val isCharKey = key.role == KeyRole.T9_DIGIT ||
                                key.role == KeyRole.ALPHA ||
                                key.role == KeyRole.NUMBER_CHAR
                            val pad = if (isCharKey) 6f * density else 10f * density
                            val stillSticky = x >= key.rect.left - pad && x <= key.rect.right + pad &&
                                y >= key.rect.top - pad && y <= key.rect.bottom + pad
                            if (!stillSticky) {
                                if (isCharKey) {
                                    val drifted = hitTestKey(x, y, expandPx = 0f)
                                    if (drifted != null && drifted.id != key.id &&
                                        (drifted.role == KeyRole.T9_DIGIT ||
                                            drifted.role == KeyRole.ALPHA ||
                                            drifted.role == KeyRole.NUMBER_CHAR)
                                    ) {
                                        ps.key = drifted
                                        ps.pressX = x
                                        ps.pressY = y
                                        ps.driftedKey = true
                                        invalidateWithPopup(hadNegativePopup = key.rect.top < 64f * density || drifted.rect.top < 64f * density)
                                    } else if (drifted == null) {
                                        // Dragged outside keyboard: cancel press cleanly
                                        ps.key = null
                                        ps.consumed = true
                                        invalidateWithPopup(hadNegativePopup = key.rect.top < 64f * density)
                                    }
                                } else {
                                    // Action keys (Enter/Switch/Symbol/Unlock/Shift) never retarget onto letters;
                                    // dragging off cancels the action cleanly.
                                    ps.key = null
                                    ps.consumed = true
                                    invalidate()
                                }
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
                    val gesture = popupGestureState
                    val hadNeg = popupRect.top < 0f || (activePopupAnchor != null && activePopupAnchor!!.top < 80f * density)
                    activePopupSpec = null
                    activePopupAnchor = null
                    popupGestureState = T9PopupMapping.GestureState()
                    activeLongPressPointerId = -1
                    popupRect.setEmpty()
                    if (spec != null) {
                        val committed = spec.labelForSlot(gesture.selectedSlot, gesture.uppercase)
                        if (committed.isNotEmpty()) {
                            listener?.onDirectCommit(committed, fromLongPressPopup = true)
                        }
                        invalidateWithPopup(hadNegativePopup = hadNeg)
                        return true
                    }
                }
                if (ps != null) {
                    if (ps.key?.role == KeyRole.BACKSPACE) {
                        activeRepeatKey = null
                        handler.removeCallbacks(backspaceRepeatRunnable)
                    }
                    if (ps.bsGliding) {
                        listener?.onBackspaceGlideCommit()
                    } else if (ps.inRail) {
                        val vt = railVelocityTracker
                        railVelocityTracker = null
                        if (ps.railDragging && vt != null) {
                            vt.addMovement(event)
                            vt.computeCurrentVelocity(1000, maxFlingVelocity)
                            val vy = vt.getYVelocity(pid)
                            if (abs(vy) >= minFlingVelocity) {
                                railScroller.fling(
                                    0,
                                    railScrollY.toInt(),
                                    0,
                                    (-vy).toInt(),
                                    0,
                                    0,
                                    0,
                                    maxRailScroll().toInt()
                                )
                                postInvalidateOnAnimation()
                            }
                        } else if (!ps.railDragging && ps.pressedRailIndex >= 0) {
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
                        vt?.recycle()
                    } else if (!ps.consumed && ps.flickUpActive && ps.key != null && ps.key!!.secondary.isNotEmpty()) {
                        val sec = ps.key!!.secondary
                        InputFeedbacks.hapticFeedback(this, keyUp = true)
                        InputFeedbacks.soundEffect(InputFeedbacks.SoundEffect.Standard)
                        if (layoutKind == LayoutKind.ENGLISH && sec == "'") {
                            listener?.onAlphaChar('\'')
                        } else {
                            listener?.onDirectCommit(sec, fromLongPressPopup = true)
                        }
                    } else if (!ps.consumed && ps.spaceMovedSteps == 0) {
                        ps.key?.let {
                            InputFeedbacks.hapticFeedback(this, keyUp = true)
                            // Use initial landing coordinates (pressX/Y) so thumb lift-off roll toward
                            // the next key never causes false edge/seam drift triggers
                            fireKeyAction(it, ps.pressX, ps.pressY)
                        }
                    }
                }
                invalidateWithPopup(hadNegativePopup = hadTopOverflowPreview)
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
