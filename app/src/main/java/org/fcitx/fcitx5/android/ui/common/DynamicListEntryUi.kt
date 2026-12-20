/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.common

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.utils.applyM3SegmentedBackground
import org.fcitx.fcitx5.android.utils.m3BorderlessRipple
import org.fcitx.fcitx5.android.utils.m3Color
import splitties.dimensions.dp
import splitties.resources.drawable
import splitties.resources.resolveThemeAttribute
import splitties.views.dsl.constraintlayout.after
import splitties.views.dsl.constraintlayout.before
import splitties.views.dsl.constraintlayout.centerVertically
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.endOfParent
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.matchConstraints
import splitties.views.dsl.constraintlayout.startOfParent
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.checkBox
import splitties.views.dsl.core.imageButton
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.wrapContent
import splitties.views.imageDrawable
import splitties.views.setPaddingDp
import splitties.views.textAppearance

class DynamicListEntryUi(override val ctx: Context) : Ui {

    private val onSurfaceVariant = ctx.m3Color(com.google.android.material.R.attr.colorOnSurfaceVariant)

    val multiselectCheckBox = checkBox()

    val checkBox = checkBox()

    val leadingIcon = imageView {
        scaleType = ImageView.ScaleType.FIT_CENTER
        visibility = View.GONE
    }

    val nameText = textView {
        setPaddingDp(0, 14, 0, 14)
        textAppearance = ctx.resolveThemeAttribute(android.R.attr.textAppearanceListItem)
    }

    val editButton = imageButton {
        background = ctx.m3BorderlessRipple(24f)
        imageDrawable = drawable(R.drawable.ic_baseline_edit_24)!!.mutate().apply {
            setTint(onSurfaceVariant)
        }
    }

    val settingsButton = imageButton {
        background = ctx.m3BorderlessRipple(24f)
        imageDrawable = drawable(R.drawable.ic_baseline_settings_24)!!.mutate().apply {
            setTint(onSurfaceVariant)
        }
    }

    val handleImage = imageView {
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        imageDrawable = drawable(R.drawable.ic_baseline_drag_handle_24)!!.mutate().apply {
            setTint(onSurfaceVariant)
        }
    }

    override val root: View = constraintLayout {
        layoutParams = ViewGroup.MarginLayoutParams(matchParent, wrapContent).apply {
            marginStart = dp(16)
            marginEnd = dp(16)
        }
        minHeight = dp(58)

        add(multiselectCheckBox, lParams {
            width = dp(32)
            height = matchConstraints
            centerVertically()
            startOfParent(dp(12))
        })

        add(checkBox, lParams {
            width = dp(32)
            height = matchConstraints
            centerVertically()
            after(multiselectCheckBox, dp(6))
            goneStartMargin = dp(12)
        })

        add(leadingIcon, lParams {
            width = dp(22)
            height = dp(22)
            centerVertically()
            after(checkBox, dp(10))
            goneStartMargin = dp(16)
        })

        add(nameText, lParams {
            width = matchConstraints
            height = wrapContent
            centerVertically()
            after(leadingIcon, dp(14))
            goneStartMargin = dp(16)
            before(editButton, dp(4))
        })

        add(editButton, lParams {
            width = dp(48)
            height = matchConstraints
            centerVertically()
            before(settingsButton)
        })

        add(settingsButton, lParams {
            width = dp(48)
            height = matchConstraints
            centerVertically()
            before(handleImage)
        })

        add(handleImage, lParams {
            width = dp(44)
            height = matchConstraints
            centerVertically()
            endOfParent(dp(6))
        })
    }

    fun applyCardPosition(isFirst: Boolean, isLast: Boolean) {
        root.applyM3SegmentedBackground(isFirst, isLast)
        val lp = root.layoutParams as? ViewGroup.MarginLayoutParams
        if (lp != null) {
            lp.bottomMargin = if (isLast) ctx.dp(6) else ctx.dp(2)
            root.layoutParams = lp
        }
    }
}
