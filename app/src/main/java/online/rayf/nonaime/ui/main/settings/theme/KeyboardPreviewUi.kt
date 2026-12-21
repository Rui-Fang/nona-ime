/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Nona IME Contributors
 */
package online.rayf.nonaime.ui.main.settings.theme

import android.content.Context
import android.content.res.Configuration
import android.graphics.drawable.Drawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import online.rayf.nonaime.data.prefs.NavbarBackground
import online.rayf.nonaime.data.prefs.NonaPrefs
import online.rayf.nonaime.data.prefs.Pref
import online.rayf.nonaime.data.theme.FontManager
import online.rayf.nonaime.data.theme.Theme
import online.rayf.nonaime.data.theme.ThemeManager
import online.rayf.nonaime.input.canvas.KeyboardCanvasView
import online.rayf.nonaime.input.keyboard.ChineseLayoutMode
import online.rayf.nonaime.utils.dp
import online.rayf.nonaime.utils.navbarFrameHeight

class KeyboardPreviewUi(
    private val ctx: Context,
    val theme: Theme,
    private val includeNavbarPadding: Boolean = true
) {
    var intrinsicWidth: Int = -1
        private set
    var intrinsicHeight: Int = -1
        private set

    private val keyboardPrefs get() = NonaPrefs.getInstance().keyboard
    private val navbarBackgroundPref get() = ThemeManager.prefs.navbarBackground

    private val keyboardSidePaddingPx: Int
        get() = ctx.dp(
            if (ctx.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
                keyboardPrefs.keyboardSidePaddingLandscape.getValue()
            else keyboardPrefs.keyboardSidePadding.getValue()
        )

    private val keyboardBottomPaddingPx: Int
        get() = ctx.dp(
            if (ctx.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
                keyboardPrefs.keyboardBottomPaddingLandscape.getValue()
            else keyboardPrefs.keyboardBottomPadding.getValue()
        )

    private val navbarBkgChangeListener = Pref.OnChangeListener<NavbarBackground> { _, _ ->
        recalculateSize()
    }

    private val bkg = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    private val barHeight = ctx.dp(40)
    private val previewCandidates = listOf("你好", "九键", "离线", "顺手")
    private val candidateViews = ArrayList<TextView>(previewCandidates.size)
    private val separatorViews = ArrayList<View>(previewCandidates.size - 1)
    private val barDivider = View(ctx)

    private val fakeTopBar = LinearLayout(ctx).apply {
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
                addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
                if (idx < previewCandidates.lastIndex) {
                    val sep = View(ctx)
                    separatorViews.add(sep)
                    addView(sep, LinearLayout.LayoutParams(ctx.dp(1), ctx.dp(14)))
                }
            }
        }
        addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        addView(barDivider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
    }

    private var keyboardWidth = -1
    private var keyboardHeight = -1
    private val previewCanvas = KeyboardCanvasView(ctx).apply {
        isEnabled = false
        isClickable = false
    }

    private val foregroundCol = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        addView(fakeTopBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, barHeight))
        addView(previewCanvas, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 100).apply {
            marginStart = keyboardSidePaddingPx
            marginEnd = keyboardSidePaddingPx
        })
    }

    private val fakeInputView = FrameLayout(ctx).apply {
        addView(bkg, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        addView(foregroundCol, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    val root: FrameLayout = object : FrameLayout(ctx) {
        init {
            addView(fakeInputView, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            recalculateSize()
            onSizeMeasured?.invoke(intrinsicWidth, intrinsicHeight)
            navbarBackgroundPref.registerOnChangeListener(navbarBkgChangeListener)
        }

        override fun onConfigurationChanged(newConfig: Configuration?) {
            recalculateSize()
        }

        override fun onDetachedFromWindow() {
            navbarBackgroundPref.unregisterOnChangeListener(navbarBkgChangeListener)
            super.onDetachedFromWindow()
        }
    }

    var onSizeMeasured: ((Int, Int) -> Unit)? = null

    private fun keyboardWindowAspectRatio(): Pair<Int, Int> {
        val dm = ctx.resources.displayMetrics
        val hPercent = (if (ctx.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
            keyboardPrefs.keyboardHeightPercentLandscape.getValue()
        else keyboardPrefs.keyboardHeightPercent.getValue()).coerceIn(15, 75)
        return dm.widthPixels to (dm.heightPixels * hPercent / 100)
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
        val sidePad = keyboardSidePaddingPx
        previewCanvas.updateLayoutParams<LinearLayout.LayoutParams> {
            height = keyboardHeight
            marginStart = sidePad
            marginEnd = sidePad
        }
        intrinsicWidth = keyboardWidth
        intrinsicHeight = barHeight + keyboardHeight
        if (includeNavbarPadding) {
            intrinsicHeight += keyboardBottomPaddingPx
            if (navbarBackgroundPref.getValue() == NavbarBackground.Full) {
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
        bkg.setImageDrawable(drawable)
    }

    fun setTheme(theme: Theme, background: Drawable? = null) {
        setBackground(background ?: theme.backgroundDrawable(ThemeManager.prefs.keyBorder.getValue()))
        fakeTopBar.setBackgroundColor(theme.barColor)
        barDivider.setBackgroundColor(theme.dividerColor)
        separatorViews.forEach { it.setBackgroundColor(theme.dividerColor) }
        candidateViews.forEachIndexed { idx, tv ->
            tv.setTextColor(if (idx == 0) theme.accentKeyBackgroundColor else theme.candidateTextColor)
        }
        val shuangpinOn = NonaPrefs.getInstance().engine.enableShuangpin.getValue()
        val kind = when (keyboardPrefs.chineseLayoutMode.getValue()) {
            ChineseLayoutMode.T9 -> KeyboardCanvasView.LayoutKind.T9_ZH
            ChineseLayoutMode.Qwerty -> KeyboardCanvasView.LayoutKind.QWERTY_ZH
            ChineseLayoutMode.Shuangpin -> if (shuangpinOn) KeyboardCanvasView.LayoutKind.SHUANGPIN_ZH else KeyboardCanvasView.LayoutKind.T9_ZH
        }
        previewCanvas.setLayout(kind)
        previewCanvas.applyTheme(theme, FontManager.getCustomTypeface())
    }
}
