/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.utils.m3Color
import org.fcitx.fcitx5.android.utils.m3SettingsCardColor
import org.fcitx.fcitx5.android.utils.rippleDrawable
import splitties.dimensions.dp
import splitties.views.backgroundColor
import splitties.views.dsl.constraintlayout.below
import splitties.views.dsl.constraintlayout.bottomOfParent
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.endOfParent
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.startOfParent
import splitties.views.dsl.constraintlayout.topOfParent
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.frameLayout
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.view
import splitties.views.dsl.core.wrapContent
import splitties.views.imageDrawable
import splitties.views.imageResource

class ThemeThumbnailUi(override val ctx: Context) : Ui {

    enum class State { Normal, Selected, LightMode, DarkMode, BothModes }

    private val cornerRadiusPx = ctx.dp(16f)
    private val surfaceColor = ctx.m3SettingsCardColor()
    private val primaryColor = ctx.m3Color(androidx.appcompat.R.attr.colorPrimary)
    private val primaryTextColor = ctx.m3Color(com.google.android.material.R.attr.colorOnSurface)

    private val bkg = imageView {
        scaleType = ImageView.ScaleType.CENTER_CROP
    }

    private val miniKeypadView = MiniT9SwatchView(ctx)

    val editButton = imageView {
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(ctx.dp(5), ctx.dp(5), ctx.dp(5), ctx.dp(5))
        imageResource = R.drawable.ic_baseline_edit_24
    }

    val dynamicIcon = imageView {
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(ctx.dp(4), ctx.dp(4), ctx.dp(4), ctx.dp(4))
        imageResource = R.drawable.ic_baseline_auto_awesome_24
    }

    private val nameView = TextView(ctx).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setTextColor(primaryTextColor)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        typeface = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Typeface.create(Typeface.DEFAULT, 500, false)
        } else {
            Typeface.DEFAULT
        }
    }

    private val primaryBadgeIcon = imageView {
        scaleType = ImageView.ScaleType.FIT_CENTER
    }

    private val secondaryBadgeIcon = imageView {
        scaleType = ImageView.ScaleType.FIT_CENTER
    }

    private val borderOverlay = view(::View)

    private val swatchContainer = ctx.frameLayout {
        add(bkg, lParams(matchParent, matchParent))
        add(miniKeypadView, lParams(matchParent, matchParent))
        add(dynamicIcon, lParams(ctx.dp(22), ctx.dp(22)) {
            gravity = Gravity.TOP or Gravity.START
            topMargin = ctx.dp(5)
            marginStart = ctx.dp(5)
        })
        add(editButton, lParams(ctx.dp(28), ctx.dp(28)) {
            gravity = Gravity.TOP or Gravity.END
            topMargin = ctx.dp(4)
            marginEnd = ctx.dp(4)
        })
    }

    private val footerRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        backgroundColor = surfaceColor
        setPadding(ctx.dp(10), 0, ctx.dp(8), 0)
        addView(nameView, LinearLayout.LayoutParams(0, wrapContent, 1f))
        addView(secondaryBadgeIcon, LinearLayout.LayoutParams(ctx.dp(16), ctx.dp(16)).apply {
            marginStart = ctx.dp(4)
        })
        addView(primaryBadgeIcon, LinearLayout.LayoutParams(ctx.dp(16), ctx.dp(16)).apply {
            marginStart = ctx.dp(4)
        })
    }

    override val root = constraintLayout {
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
            }
        }
        backgroundColor = surfaceColor
        elevation = dp(1f)
        add(swatchContainer, lParams(matchParent, dp(76)) {
            topOfParent()
            startOfParent()
            endOfParent()
        })
        add(footerRow, lParams(matchParent, dp(36)) {
            below(swatchContainer)
            startOfParent()
            endOfParent()
            bottomOfParent()
        })
        add(borderOverlay, lParams(matchParent, matchParent))
    }

    private val highlightedBorderDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = cornerRadiusPx
        setColor(Color.TRANSPARENT)
        setStroke(ctx.dp(2), primaryColor)
    }

    private val editPillDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
    }

    private val dynamicPillDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
    }

    private var lastRippleColor: Int? = null

    private fun updateBorder(highlighted: Boolean) {
        borderOverlay.background = if (highlighted) highlightedBorderDrawable else null
    }

    fun setTheme(theme: Theme) {
        if (lastRippleColor != theme.keyPressHighlightColor) {
            lastRippleColor = theme.keyPressHighlightColor
            root.foreground = rippleDrawable(theme.keyPressHighlightColor)
        }
        bkg.imageDrawable = (theme as? Theme.Custom)?.backgroundImage?.toThumbnailDrawable(
            ctx.dp(200),
            ctx.dp(96)
        ) ?: theme.backgroundDrawable(true)
        miniKeypadView.setTheme(theme)
        nameView.text = theme.displayName(ctx)

        val pillBg = ColorUtils.setAlphaComponent(
            if (theme.isDark) Color.BLACK else Color.WHITE,
            0xB8
        )
        val badgeTint = ColorStateList.valueOf(theme.keyTextColor)

        editButton.apply {
            isVisible = theme is Theme.Custom
            editPillDrawable.setColor(pillBg)
            if (background !== editPillDrawable) background = editPillDrawable
            imageTintList = badgeTint
        }
        dynamicIcon.apply {
            isVisible = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && theme is Theme.Monet
            dynamicPillDrawable.setColor(pillBg)
            if (background !== dynamicPillDrawable) background = dynamicPillDrawable
            imageTintList = badgeTint
        }
        primaryBadgeIcon.imageTintList = ColorStateList.valueOf(primaryColor)
        secondaryBadgeIcon.imageTintList = ColorStateList.valueOf(primaryColor)
        updateBorder(false)
    }

    fun setChecked(checked: Boolean) {
        setChecked(if (checked) State.Selected else State.Normal)
    }

    fun setChecked(state: State) {
        when (state) {
            State.Normal -> {
                primaryBadgeIcon.isVisible = false
                secondaryBadgeIcon.isVisible = false
                updateBorder(false)
            }
            State.Selected -> {
                secondaryBadgeIcon.isVisible = false
                primaryBadgeIcon.isVisible = true
                primaryBadgeIcon.imageResource = R.drawable.ic_baseline_check_24
                updateBorder(true)
            }
            State.LightMode -> {
                secondaryBadgeIcon.isVisible = false
                primaryBadgeIcon.isVisible = true
                primaryBadgeIcon.imageResource = R.drawable.ic_baseline_light_mode_24
                updateBorder(true)
            }
            State.DarkMode -> {
                secondaryBadgeIcon.isVisible = false
                primaryBadgeIcon.isVisible = true
                primaryBadgeIcon.imageResource = R.drawable.ic_baseline_dark_mode_24
                updateBorder(true)
            }
            State.BothModes -> {
                secondaryBadgeIcon.isVisible = true
                secondaryBadgeIcon.imageResource = R.drawable.ic_baseline_light_mode_24
                primaryBadgeIcon.isVisible = true
                primaryBadgeIcon.imageResource = R.drawable.ic_baseline_dark_mode_24
                updateBorder(true)
            }
        }
    }

    /**
     * Draws a crisp miniature T9 keyboard layout (candidate bar + left alt column +
     * 3x2 main keycaps + spacebar + tall accent Return key) directly using theme tokens.
     */
    private class MiniT9SwatchView(context: Context) : View(context) {
        private var currentTheme: Theme? = null
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val rect = RectF()
        private val keyRadius = context.dp(3.5f)
        private val pillRadius = context.dp(2f)
        private val padX = context.dp(7f)
        private val padTop = context.dp(4f)
        private val padBottom = context.dp(5f)
        private val gap = context.dp(3f)
        private val barHeight = context.dp(13f)

        fun setTheme(theme: Theme) {
            currentTheme = theme
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val t = currentTheme ?: return
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            // Candidate bar strip
            fillPaint.color = t.barColor
            canvas.drawRect(0f, 0f, w, barHeight, fillPaint)

            // Two subtle candidate capsules in the bar (first in accent color, second in text color)
            val pillH = barHeight * 0.34f
            val pillY = (barHeight - pillH) * 0.5f
            fillPaint.color = t.accentKeyBackgroundColor
            rect.set(padX, pillY, padX + w * 0.17f, pillY + pillH)
            canvas.drawRoundRect(rect, pillRadius, pillRadius, fillPaint)

            fillPaint.color = ColorUtils.setAlphaComponent(t.candidateTextColor, 0x58)
            rect.set(rect.right + gap * 2f, pillY, rect.right + gap * 2f + w * 0.14f, pillY + pillH)
            canvas.drawRoundRect(rect, pillRadius, pillRadius, fillPaint)

            // Hairline divider under bar
            fillPaint.color = t.dividerColor
            canvas.drawRect(0f, barHeight - 1f, w, barHeight, fillPaint)

            // T9 keypad geometry inside remaining swatch area
            val gridLeft = padX
            val gridTop = barHeight + padTop
            val gridW = (w - padX * 2f).coerceAtLeast(1f)
            val gridH = (h - gridTop - padBottom).coerceAtLeast(1f)

            val sideW = (gridW - gap * 4f) * 0.175f
            val midW = (gridW - gap * 4f - sideW * 2f) / 3f
            val rowH = (gridH - gap * 2f) / 3f

            val xCol0 = gridLeft
            val xCol1 = xCol0 + sideW + gap
            val xCol2 = xCol1 + midW + gap
            val xCol3 = xCol2 + midW + gap
            val xCol4 = xCol3 + midW + gap

            val yRow0 = gridTop
            val yRow1 = yRow0 + rowH + gap
            val yRow2 = yRow1 + rowH + gap

            // Left dynamic column spanning rows 0..1
            drawKey(canvas, xCol0, yRow0, xCol0 + sideW, yRow1 + rowH, t.altKeyBackgroundColor, t.keyShadowColor)
            // Bottom-left symbol key
            drawKey(canvas, xCol0, yRow2, xCol0 + sideW, yRow2 + rowH, t.altKeyBackgroundColor, t.keyShadowColor)

            // Middle 3x2 main T9 digit keycaps
            val cols = floatArrayOf(xCol1, xCol2, xCol3)
            for (r in 0..1) {
                val top = if (r == 0) yRow0 else yRow1
                for (c in cols) {
                    drawKey(canvas, c, top, c + midW, top + rowH, t.keyBackgroundColor, t.keyShadowColor)
                }
            }

            // Bottom middle: 123 | Space | 中/英
            val smallW = (midW * 3f + gap * 2f - gap * 2f) * 0.24f
            val spaceW = (midW * 3f + gap * 2f - gap * 2f) - smallW * 2f
            drawKey(canvas, xCol1, yRow2, xCol1 + smallW, yRow2 + rowH, t.altKeyBackgroundColor, t.keyShadowColor)
            val spaceLeft = xCol1 + smallW + gap
            drawKey(canvas, spaceLeft, yRow2, spaceLeft + spaceW, yRow2 + rowH, t.spaceBarColor, t.keyShadowColor)
            val langLeft = spaceLeft + spaceW + gap
            drawKey(canvas, langLeft, yRow2, xCol3 + midW, yRow2 + rowH, t.altKeyBackgroundColor, t.keyShadowColor)

            // Right column: Backspace (row 0) + Tall Return accent key (rows 1..2)
            drawKey(canvas, xCol4, yRow0, xCol4 + sideW, yRow0 + rowH, t.altKeyBackgroundColor, t.keyShadowColor)
            drawKey(canvas, xCol4, yRow1, xCol4 + sideW, yRow2 + rowH, t.accentKeyBackgroundColor, Color.TRANSPARENT)

            // Tiny return indicator bar inside accent key
            fillPaint.color = ColorUtils.setAlphaComponent(t.accentKeyTextColor, 0xCC)
            val retCx = xCol4 + sideW * 0.5f
            val retCy = (yRow1 + yRow2 + rowH) * 0.5f
            val retW = sideW * 0.42f
            val retH = context.dp(2f)
            rect.set(retCx - retW * 0.5f, retCy - retH * 0.5f, retCx + retW * 0.5f, retCy + retH * 0.5f)
            canvas.drawRoundRect(rect, retH * 0.5f, retH * 0.5f, fillPaint)
        }

        private fun drawKey(
            canvas: Canvas,
            left: Float,
            top: Float,
            right: Float,
            bottom: Float,
            fill: Int,
            shadow: Int
        ) {
            if (Color.alpha(shadow) > 0) {
                fillPaint.color = shadow
                rect.set(left, top + 1.5f, right, bottom + 1.5f)
                canvas.drawRoundRect(rect, keyRadius, keyRadius, fillPaint)
            }
            fillPaint.color = fill
            rect.set(left, top, right, bottom)
            canvas.drawRoundRect(rect, keyRadius, keyRadius, fillPaint)
        }
    }
}
