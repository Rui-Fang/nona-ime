/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings

import android.content.Context
import android.content.res.TypedArray
import android.util.AttributeSet
import androidx.preference.DialogPreference
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.LabelFormatter
import com.google.android.material.slider.Slider
import org.fcitx.fcitx5.android.R
import splitties.dimensions.dp
import splitties.resources.resolveThemeAttribute
import splitties.views.dsl.core.add
import splitties.views.dsl.core.horizontalMargin
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.verticalLayout
import splitties.views.dsl.core.verticalMargin
import splitties.views.gravityHorizontalCenter
import splitties.views.textAppearance
import kotlin.math.roundToInt

class DialogSeekBarPreference @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.preference.R.attr.preferenceStyle
) : DialogPreference(context, attrs, defStyleAttr) {

    private var value = 0
    var min: Int
    var max: Int
    var step: Int
    var unit: String

    var default: Int = 0
    var defaultLabel: String? = null

    init {
        context.theme.obtainStyledAttributes(attrs, R.styleable.DialogSeekBarPreference, 0, 0).run {
            try {
                min = getInteger(R.styleable.DialogSeekBarPreference_min, 0)
                max = getInteger(R.styleable.DialogSeekBarPreference_max, 100)
                step = getInteger(R.styleable.DialogSeekBarPreference_step, 1)
                unit = getString(R.styleable.DialogSeekBarPreference_unit) ?: ""
                if (getBoolean(R.styleable.DialogSeekBarPreference_useSimpleSummaryProvider, false)) {
                    summaryProvider = SimpleSummaryProvider
                }
            } finally {
                recycle()
            }
        }
    }

    override fun persistInt(value: Int): Boolean {
        return super.persistInt(value).also {
            if (it) this@DialogSeekBarPreference.value = value
        }
    }

    override fun setDefaultValue(defaultValue: Any?) {
        super.setDefaultValue(defaultValue)
        default = defaultValue as? Int ?: 0
    }

    override fun onGetDefaultValue(a: TypedArray, index: Int): Any {
        return a.getInteger(index, default)
    }

    override fun onSetInitialValue(defaultValue: Any?) {
        value = getPersistedInt(defaultValue as? Int ?: default)
    }

    override fun onClick() {
        showSeekBarDialog()
    }

    private fun showSeekBarDialog() {
        val safeStep = step.coerceAtLeast(1)
        val effectiveMax = (min + ((max - min).coerceAtLeast(safeStep) / safeStep) * safeStep)
            .coerceAtLeast(min + safeStep)
        val clamped = value.coerceIn(min, effectiveMax)
        val snapped = min + ((clamped - min) / safeStep) * safeStep

        val textView = context.textView {
            text = textForValue(snapped)
            textSize = 18f
            textAppearance = context.resolveThemeAttribute(android.R.attr.textAppearanceListItem)
        }
        val slider = Slider(context).apply {
            valueFrom = min.toFloat()
            valueTo = effectiveMax.toFloat()
            stepSize = safeStep.toFloat()
            this.value = snapped.toFloat()
            labelBehavior = LabelFormatter.LABEL_GONE
            addOnChangeListener { _, v, _ ->
                textView.text = textForValue(v.roundToInt())
            }
        }
        val dialogContent = context.verticalLayout {
            gravity = gravityHorizontalCenter
            if (dialogMessage != null) {
                val messageText = textView { text = dialogMessage }
                add(messageText, lParams {
                    verticalMargin = dp(8)
                    horizontalMargin = dp(24)
                })
            }
            add(textView, lParams {
                topMargin = dp(20)
                bottomMargin = dp(8)
            })
            add(slider, lParams {
                width = matchParent
                horizontalMargin = dp(18)
                bottomMargin = dp(8)
            })
        }
        MaterialAlertDialogBuilder(context)
            .setTitle(this@DialogSeekBarPreference.dialogTitle)
            .setView(dialogContent)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                setValue(slider.value.roundToInt())
            }
            .setNeutralButton(R.string.default_) { _, _ ->
                setValue(default)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun setValue(value: Int) {
        if (callChangeListener(value)) {
            persistInt(value)
            notifyChanged()
        }
    }

    private fun textForValue(value: Int = this@DialogSeekBarPreference.value): String =
        when {
            value == default && defaultLabel != null -> defaultLabel!!
            unit.isEmpty() -> "$value"
            else -> "$value $unit"
        }

    object SimpleSummaryProvider : SummaryProvider<DialogSeekBarPreference> {
        override fun provideSummary(preference: DialogSeekBarPreference): CharSequence {
            return preference.textForValue()
        }
    }
}
