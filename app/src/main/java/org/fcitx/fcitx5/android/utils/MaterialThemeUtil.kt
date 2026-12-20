/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Nona IME Contributors
 */
package org.fcitx.fcitx5.android.utils

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.View
import androidx.annotation.AttrRes
import androidx.annotation.ColorInt
import com.google.android.material.color.MaterialColors
import org.fcitx.fcitx5.android.R
import splitties.dimensions.dp

val m3MediumTypeface: Typeface by lazy {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        Typeface.create(Typeface.DEFAULT, 500, false)
    } else {
        Typeface.DEFAULT_BOLD
    }
}

/**
 * Applies M3 Expressive segmented container background (20dp outer, 4dp inner) to [this],
 * skipping RippleDrawable/GradientDrawable allocation when the ViewHolder already holds the
 * same (isFirst, isLast, nightMode) state.
 */
fun View.applyM3SegmentedBackground(isFirst: Boolean, isLast: Boolean) {
    val ctx = context
    val key = (if (isFirst) 1 else 0) or (if (isLast) 2 else 0) or (if (ctx.isNightMode()) 4 else 0)
    if (getTag(R.id.m3_segmented_position_tag) == key && background != null) {
        return
    }
    setTag(R.id.m3_segmented_position_tag, key)
    val topR = if (isFirst) 20f else 4f
    val botR = if (isLast) 20f else 4f
    background = ctx.m3RippleSurface(topR, botR)
}

@ColorInt
fun Context.m3Color(@AttrRes attr: Int, @ColorInt fallback: Int = Color.TRANSPARENT): Int =
    MaterialColors.getColor(this, attr, fallback)

fun Context.isNightMode(): Boolean =
    (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

/**
 * Material 3 Expressive Settings container fill:
 * - Light mode: colorSurfaceContainerLowest (clean white cards lifted above tinted surface canvas)
 * - Dark mode: colorSurfaceContainerLow (subtle tonal step above deep surface canvas)
 */
@ColorInt
fun Context.m3SettingsCardColor(): Int = if (isNightMode()) {
    m3Color(com.google.android.material.R.attr.colorSurfaceContainerLow)
} else {
    m3Color(com.google.android.material.R.attr.colorSurfaceContainerLowest)
}

/**
 * Rounded tonal surface with theme-aware Material 3 RippleDrawable (works cleanly in Light & Dark
 * and adapts automatically to DynamicColors).
 */
fun Context.m3RippleSurface(
    topRadiusDp: Float,
    bottomRadiusDp: Float = topRadiusDp,
    @ColorInt fillColor: Int = m3SettingsCardColor(),
    @ColorInt strokeColor: Int = Color.TRANSPARENT,
    strokeWidthDp: Float = 0f
): Drawable {
    val top = dp(topRadiusDp)
    val bot = dp(bottomRadiusDp)
    val radii = floatArrayOf(top, top, top, top, bot, bot, bot, bot)
    val content = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadii = radii
        setColor(fillColor)
        if (strokeWidthDp > 0f && strokeColor != Color.TRANSPARENT) {
            setStroke(dp(strokeWidthDp).toInt().coerceAtLeast(1), strokeColor)
        }
    }
    val mask = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadii = radii
        setColor(Color.WHITE)
    }
    val rippleColor = m3Color(android.R.attr.colorControlHighlight, 0x1F000000)
    return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
}

/**
 * Borderless rounded ripple for icon buttons and transparent interactive containers.
 */
fun Context.m3BorderlessRipple(radiusDp: Float = 24f): Drawable {
    val mask = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp)
        setColor(Color.WHITE)
    }
    val rippleColor = m3Color(android.R.attr.colorControlHighlight, 0x1F000000)
    return RippleDrawable(ColorStateList.valueOf(rippleColor), null, mask)
}
