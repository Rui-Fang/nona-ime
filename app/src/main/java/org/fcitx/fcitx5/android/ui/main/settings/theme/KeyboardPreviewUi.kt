package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.content.Context
import android.content.res.Configuration
import android.graphics.drawable.Drawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreference
import org.fcitx.fcitx5.android.data.theme.FontManager
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.data.theme.ThemePrefs.NavbarBackground
import org.fcitx.fcitx5.android.input.canvas.KeyboardCanvasView
import org.fcitx.fcitx5.android.input.keyboard.ChineseLayoutMode
import org.fcitx.fcitx5.android.utils.navbarFrameHeight
import splitties.dimensions.dp
import splitties.views.backgroundColor
import splitties.views.dsl.constraintlayout.below
import splitties.views.dsl.constraintlayout.centerHorizontally
import splitties.views.dsl.constraintlayout.centerInParent
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.matchConstraints
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.horizontalMargin
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.view
import splitties.views.dsl.core.wrapContent
import splitties.views.imageDrawable

class KeyboardPreviewUi(
    override val ctx: Context,
    val theme: Theme,
    private val includeNavbarPadding: Boolean = true
) : Ui {

    var intrinsicWidth: Int = -1
        private set

    var intrinsicHeight: Int = -1
        private set

    private val keyboardPrefs = AppPrefs.getInstance().keyboard
    private val keyboardHeightPercent by keyboardPrefs.keyboardHeightPercent
    private val keyboardHeightPercentLandscape by keyboardPrefs.keyboardHeightPercentLandscape
    private val keyboardSidePadding by keyboardPrefs.keyboardSidePadding
    private val keyboardSidePaddingLandscape by keyboardPrefs.keyboardSidePaddingLandscape
    private val keyboardBottomPadding by keyboardPrefs.keyboardBottomPadding
    private val keyboardBottomPaddingLandscape by keyboardPrefs.keyboardBottomPaddingLandscape

    private val keyboardSidePaddingPx: Int
        get() {
            val value = when (ctx.resources.configuration.orientation) {
                Configuration.ORIENTATION_LANDSCAPE -> keyboardSidePaddingLandscape
                else -> keyboardSidePadding
            }
            return ctx.dp(value)
        }

    private val keyboardBottomPaddingPx: Int
        get() {
            val value = when (ctx.resources.configuration.orientation) {
                Configuration.ORIENTATION_LANDSCAPE -> keyboardBottomPaddingLandscape
                else -> keyboardBottomPadding
            }
            return ctx.dp(value)
        }

    private val navbarBackground = ThemeManager.prefs.navbarBackground
    private val keyBorder by ThemeManager.prefs.keyBorder

    private val navbarBkgChangeListener = ManagedPreference.OnChangeListener<Any> { _, _ ->
        recalculateSize()
    }

    private val bkg = imageView {
        scaleType = ImageView.ScaleType.CENTER_CROP
    }

    private val barHeight = ctx.dp(40)
    private val previewCandidates = listOf("你好", "九键", "离线", "顺手")
    private val candidateViews = ArrayList<TextView>(previewCandidates.size)
    private val separatorViews = ArrayList<View>(previewCandidates.size - 1)
    private val barDivider = view(::View)

    private val fakeKawaiiBar = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(14), 0, ctx.dp(14), 0)
            previewCandidates.forEachIndexed { idx, word ->
                val tv = TextView(ctx).apply {
                    text = word
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17f)
                    gravity = Gravity.CENTER
                    setPadding(ctx.dp(10), 0, ctx.dp(10), 0)
                }
                candidateViews.add(tv)
                addView(tv, LinearLayout.LayoutParams(wrapContent, matchParent))
                if (idx < previewCandidates.lastIndex) {
                    val sep = View(ctx)
                    separatorViews.add(sep)
                    addView(sep, LinearLayout.LayoutParams(ctx.dp(1), ctx.dp(14)))
                }
            }
        }
        addView(row, LinearLayout.LayoutParams(matchParent, 0, 1f))
        addView(barDivider, LinearLayout.LayoutParams(matchParent, 1))
    }

    private var keyboardWidth = -1
    private var keyboardHeight = -1
    private val previewCanvas = KeyboardCanvasView(ctx).apply {
        isEnabled = false
        isClickable = false
    }

    private val fakeInputView = constraintLayout {
        add(bkg, lParams {
            centerInParent()
        })
        add(fakeKawaiiBar, lParams(matchConstraints, barHeight) {
            centerHorizontally()
        })
        add(previewCanvas, lParams(matchConstraints, 100) {
            below(fakeKawaiiBar)
            centerHorizontally(keyboardSidePaddingPx)
        })
    }

    override val root = object : FrameLayout(ctx) {
        init {
            add(fakeInputView, lParams())
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            recalculateSize()
            onSizeMeasured?.invoke(intrinsicWidth, intrinsicHeight)
            navbarBackground.registerOnChangeListener(navbarBkgChangeListener)
        }

        override fun onConfigurationChanged(newConfig: Configuration?) {
            recalculateSize()
        }

        override fun onDetachedFromWindow() {
            navbarBackground.unregisterOnChangeListener(navbarBkgChangeListener)
            super.onDetachedFromWindow()
        }
    }

    var onSizeMeasured: ((Int, Int) -> Unit)? = null

    private fun keyboardWindowAspectRatio(): Pair<Int, Int> {
        val resources = ctx.resources
        val displayMetrics = resources.displayMetrics
        val w = displayMetrics.widthPixels
        val h = displayMetrics.heightPixels
        val hPercent = when (resources.configuration.orientation) {
            Configuration.ORIENTATION_LANDSCAPE -> keyboardHeightPercentLandscape
            else -> keyboardHeightPercent
        }.coerceIn(15, 75)
        return w to (h * hPercent / 100)
    }

    init {
        val (w, h) = keyboardWindowAspectRatio()
        keyboardWidth = w
        keyboardHeight = h
        intrinsicWidth = w
        intrinsicHeight = barHeight + h + if (includeNavbarPadding) keyboardBottomPaddingPx else 0
        setTheme(theme)
        recalculateSize()
    }

    fun recalculateSize() {
        val (w, h) = keyboardWindowAspectRatio()
        keyboardWidth = w
        keyboardHeight = h
        previewCanvas.updateLayoutParams<ConstraintLayout.LayoutParams> {
            height = keyboardHeight
            horizontalMargin = keyboardSidePaddingPx
        }
        intrinsicWidth = keyboardWidth
        intrinsicHeight = barHeight + keyboardHeight
        if (includeNavbarPadding) {
            intrinsicHeight += keyboardBottomPaddingPx
            if (navbarBackground.getValue() == NavbarBackground.Full) {
                ViewCompat.getRootWindowInsets(root)?.also {
                    if (it.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom > 0 ||
                        it.getInsets(WindowInsetsCompat.Type.mandatorySystemGestures()).bottom > 0
                    ) {
                        intrinsicHeight += ctx.navbarFrameHeight()
                    }
                }
            }
        }
        fakeInputView.updateLayoutParams<FrameLayout.LayoutParams> {
            width = intrinsicWidth
            height = intrinsicHeight
        }
    }

    fun setBackground(drawable: Drawable) {
        bkg.imageDrawable = drawable
    }

    fun setTheme(theme: Theme, background: Drawable? = null) {
        setBackground(background ?: theme.backgroundDrawable(keyBorder))
        fakeKawaiiBar.backgroundColor = theme.barColor
        barDivider.backgroundColor = theme.dividerColor
        separatorViews.forEach { it.backgroundColor = theme.dividerColor }
        candidateViews.forEachIndexed { idx, tv ->
            tv.setTextColor(if (idx == 0) theme.accentKeyBackgroundColor else theme.candidateTextColor)
        }
        val kind = when (keyboardPrefs.chineseLayoutMode.getValue()) {
            ChineseLayoutMode.T9 -> KeyboardCanvasView.LayoutKind.T9_ZH
            ChineseLayoutMode.Qwerty -> KeyboardCanvasView.LayoutKind.QWERTY_ZH
            ChineseLayoutMode.Shuangpin -> KeyboardCanvasView.LayoutKind.SHUANGPIN_ZH
        }
        previewCanvas.setLayout(kind)
        previewCanvas.applyTheme(theme, FontManager.getCustomTypeface())
    }
}
