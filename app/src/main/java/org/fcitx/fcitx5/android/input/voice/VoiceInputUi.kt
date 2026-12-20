/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.voice

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.TextView
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.utils.roundedPressHighlightDrawable
import splitties.dimensions.dp
import splitties.views.backgroundColor
import splitties.views.dsl.constraintlayout.above
import splitties.views.dsl.constraintlayout.below
import splitties.views.dsl.constraintlayout.bottomOfParent
import splitties.views.dsl.constraintlayout.centerHorizontally
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.topOfParent
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.horizontalLayout
import splitties.views.dsl.core.horizontalMargin
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.view
import splitties.views.dsl.core.wrapContent
import splitties.views.horizontalPadding
import splitties.views.verticalPadding

class VoiceInputUi(
    override val ctx: Context,
    private val theme: Theme
) : Ui {

    companion object {
        private const val CANCEL_RED = 0xFFD93025.toInt()
    }

    private val keyBorder = ThemeManager.prefs.keyBorder.getValue()
    private val keyBorderStroke = ThemeManager.prefs.keyBorderStroke.getValue()
    private val buttonShadowV = if (keyBorder && !keyBorderStroke) ctx.dp(1) else 0
    private val buttonRadius =
        ctx.dp(ThemeManager.prefs.keyRadius.getValue().toFloat().coerceIn(8f, 14f))

    val statusText: TextView = textView {
        textSize = 12.5f
        setTextColor(theme.altKeyTextColor)
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = ctx.dp(12).toFloat()
            setColor(theme.altKeyBackgroundColor)
        }
        horizontalPadding = dp(12)
        verticalPadding = dp(4)
    }

    val previewText: TextView = textView {
        textSize = 16.5f
        setTextColor(theme.keyTextColor)
        gravity = Gravity.CENTER
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.START
        horizontalPadding = dp(16)
        verticalPadding = dp(10)
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = buttonRadius
            setColor(theme.keyBackgroundColor)
        }
    }

    val waveform: VoiceWaveformView = view(::VoiceWaveformView) {
        setBarColor(theme.accentKeyBackgroundColor)
    }

    val holdHintPill: TextView = textView {
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(theme.altKeyTextColor)
        background = secondaryButtonDrawable(buttonRadius)
        horizontalPadding = dp(16)
        verticalPadding = dp(8)
    }

    val cancelButton: TextView = textView {
        text = ctx.getString(android.R.string.cancel)
        textSize = 15f
        gravity = Gravity.CENTER
        setTextColor(theme.keyTextColor)
        background = secondaryButtonDrawable(buttonRadius)
        foreground = roundedPressHighlightDrawable(theme.keyPressHighlightColor, buttonRadius, vInset = buttonShadowV)
        setPadding(0, 0, 0, 0)
        isClickable = true
        isFocusable = true
    }

    val doneButton: TextView = textView {
        text = ctx.getString(R.string.voice_done)
        textSize = 15f
        gravity = Gravity.CENTER
        setTextColor(theme.accentKeyTextColor)
        background = primaryButtonDrawable(theme.accentKeyBackgroundColor, buttonRadius)
        foreground = roundedPressHighlightDrawable(theme.keyPressHighlightColor, buttonRadius, vInset = buttonShadowV)
        setPadding(0, 0, 0, 0)
        isClickable = true
        isFocusable = true
    }

    val fallbackSystemButton: TextView = textView {
        text = ctx.getString(R.string.voice_use_system_fallback)
        textSize = 14f
        gravity = Gravity.CENTER
        setTextColor(theme.accentKeyTextColor)
        background = primaryButtonDrawable(theme.accentKeyBackgroundColor, buttonRadius)
        foreground = roundedPressHighlightDrawable(theme.keyPressHighlightColor, buttonRadius, vInset = buttonShadowV)
        setPadding(0, 0, 0, 0)
        isClickable = true
        isFocusable = true
    }

    val backKeyboardButton: TextView = textView {
        text = ctx.getString(R.string.voice_back_to_keyboard)
        textSize = 14f
        gravity = Gravity.CENTER
        setTextColor(theme.keyTextColor)
        background = secondaryButtonDrawable(buttonRadius)
        foreground = roundedPressHighlightDrawable(theme.keyPressHighlightColor, buttonRadius, vInset = buttonShadowV)
        setPadding(0, 0, 0, 0)
        isClickable = true
        isFocusable = true
    }

    val handsFreeBar = horizontalLayout {
        gravity = Gravity.CENTER
        add(cancelButton, lParams(0, dp(46), weight = 1f) {
            marginEnd = dp(10)
        })
        add(doneButton, lParams(0, dp(46), weight = 1.6f))
    }

    val missingModelBar = horizontalLayout {
        gravity = Gravity.CENTER
        visibility = View.GONE
        add(backKeyboardButton, lParams(0, dp(46), weight = 1f) {
            marginEnd = dp(10)
        })
        add(fallbackSystemButton, lParams(0, dp(46), weight = 1.4f))
    }

    override val root = constraintLayout {
        if (theme !is Theme.Custom) {
            backgroundColor = if (keyBorder) theme.backgroundColor else theme.keyboardColor
        }
        add(statusText, lParams(wrapContent, wrapContent) {
            topOfParent(dp(10))
            centerHorizontally()
        })
        add(previewText, lParams(matchParent, 0) {
            below(statusText, dp(8))
            above(waveform, dp(6))
            centerHorizontally()
            horizontalMargin = dp(16)
        })
        add(waveform, lParams(matchParent, dp(36)) {
            above(handsFreeBar, dp(10))
            centerHorizontally()
            horizontalMargin = dp(20)
        })
        add(holdHintPill, lParams(wrapContent, wrapContent) {
            bottomOfParent(dp(14))
            centerHorizontally()
        })
        add(handsFreeBar, lParams(matchParent, dp(42)) {
            bottomOfParent(dp(10))
            centerHorizontally()
            horizontalMargin = dp(16)
        })
        add(missingModelBar, lParams(matchParent, dp(42)) {
            bottomOfParent(dp(10))
            centerHorizontally()
            horizontalMargin = dp(16)
        })
    }

    private fun solidRoundedDrawable(fillColor: Int, radiusPx: Float): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            color = ColorStateList.valueOf(fillColor)
        }
    }

    private fun primaryButtonDrawable(fillColor: Int, radiusPx: Float): Drawable =
        solidRoundedDrawable(fillColor, radiusPx)

    private fun secondaryButtonDrawable(radiusPx: Float): Drawable =
        solidRoundedDrawable(theme.altKeyBackgroundColor, radiusPx)

    fun setHoldMode(holding: Boolean, inCancelZone: Boolean = false) {
        missingModelBar.visibility = View.GONE
        waveform.visibility = View.VISIBLE
        if (holding) {
            handsFreeBar.visibility = View.INVISIBLE
            holdHintPill.visibility = View.VISIBLE
            if (inCancelZone) {
                waveform.setBarColor(CANCEL_RED)
                holdHintPill.text = ctx.getString(R.string.voice_release_to_cancel)
                holdHintPill.setTextColor(Color.WHITE)
                holdHintPill.background = solidRoundedDrawable(CANCEL_RED, buttonRadius)
            } else {
                waveform.setBarColor(theme.accentKeyBackgroundColor)
                holdHintPill.text = ctx.getString(R.string.voice_hold_hint)
                holdHintPill.setTextColor(theme.altKeyTextColor)
                holdHintPill.background = secondaryButtonDrawable(buttonRadius)
            }
            holdHintPill.horizontalPadding = ctx.dp(16)
            holdHintPill.verticalPadding = ctx.dp(8)
        } else {
            holdHintPill.visibility = View.GONE
            handsFreeBar.visibility = View.VISIBLE
            waveform.setBarColor(theme.accentKeyBackgroundColor)
        }
    }

    fun setMissingModelState(modelPath: String) {
        waveform.setAnimating(false)
        waveform.visibility = View.INVISIBLE
        holdHintPill.visibility = View.GONE
        handsFreeBar.visibility = View.GONE
        missingModelBar.visibility = View.VISIBLE
        statusText.text = ctx.getString(R.string.voice_model_missing_title)
        previewText.text = ctx.getString(R.string.voice_model_missing_hint, modelPath)
        previewText.textSize = 13f
    }

    fun setNormalPreviewStyle() {
        previewText.textSize = 17f
        previewText.setTextColor(theme.keyTextColor)
    }

    fun setLivePreviewText(text: String) {
        if (text.isEmpty()) {
            previewText.text = ctx.getString(R.string.voice_preview_placeholder)
            previewText.textSize = 15f
            previewText.setTextColor(theme.altKeyTextColor)
        } else {
            previewText.text = text
            previewText.textSize = 18f
            previewText.setTextColor(theme.keyTextColor)
        }
    }
}
