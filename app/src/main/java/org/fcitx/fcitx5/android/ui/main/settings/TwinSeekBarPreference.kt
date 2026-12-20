/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.widget.TextView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.content.edit
import androidx.preference.DialogPreference
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.LabelFormatter
import com.google.android.material.slider.Slider
import org.fcitx.fcitx5.android.R
import splitties.dimensions.dp
import splitties.resources.resolveThemeAttribute
import splitties.views.dsl.constraintlayout.below
import splitties.views.dsl.constraintlayout.centerHorizontally
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.endOfParent
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.matchConstraints
import splitties.views.dsl.constraintlayout.startOfParent
import splitties.views.dsl.constraintlayout.topOfParent
import splitties.views.dsl.core.add
import splitties.views.dsl.core.horizontalMargin
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.verticalMargin
import splitties.views.dsl.core.wrapContent
import splitties.views.textAppearance
import kotlin.math.roundToInt

class TwinSeekBarPreference @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : DialogPreference(context, attrs) {

    var min: Int = 0
    var max: Int = 100
    var step: Int = 1
    var unit: String = ""

    var label: String = ""
    var secondaryKey: String = ""
    var secondaryLabel: String = ""

    var default: Int = 0
    var secondaryDefault: Int = 0
    var defaultLabel: String? = null

    var value = 0
        private set
    var secondaryValue = 0
        private set

    override fun onSetInitialValue(defaultValue: Any?) {
        preferenceDataStore?.apply {
            value = getInt(key, default)
            secondaryValue = getInt(secondaryKey, secondaryDefault)
        } ?: sharedPreferences?.apply {
            value = getInt(key, default)
            secondaryValue = getInt(secondaryKey, secondaryDefault)
        }
    }

    /**
     * @param defaultValue should be `Pair<Int, Int>`
     */
    override fun setDefaultValue(defaultValue: Any?) {
        super.setDefaultValue(defaultValue)
        val (first, second) = defaultValue as? Pair<*, *> ?: return
        default = first as? Int ?: 0
        secondaryDefault = second as? Int ?: 0
    }

    private fun persistValues(primary: Int, secondary: Int) {
        if (!shouldPersist()) return
        value = primary
        secondaryValue = secondary
        preferenceDataStore?.apply {
            putInt(key, primary)
            putInt(secondaryKey, secondary)
        } ?: sharedPreferences?.edit {
            putInt(key, primary)
            putInt(secondaryKey, secondary)
        }
    }

    override fun onClick() {
        showDialog()
    }

    private fun ConstraintLayout.addSliderRow(
        label: String,
        initialValue: Int,
        defaultValue: Int? = null,
        belowView: View? = null
    ): Slider {
        val safeStep = step.coerceAtLeast(1)
        val effectiveMax = (min + ((max - min).coerceAtLeast(safeStep) / safeStep) * safeStep)
            .coerceAtLeast(min + safeStep)
        val clamped = initialValue.coerceIn(min, effectiveMax)
        val snapped = min + ((clamped - min) / safeStep) * safeStep

        val textLabel = textView {
            text = label
            textAppearance = context.resolveThemeAttribute(android.R.attr.textAppearanceListItem)
        }
        val valueLabel = textView {
            text = textForValue(snapped, defaultValue)
            textAppearance = context.resolveThemeAttribute(android.R.attr.textAppearanceListItem)
        }
        val slider = Slider(context).apply {
            id = View.generateViewId()
            valueFrom = min.toFloat()
            valueTo = effectiveMax.toFloat()
            stepSize = safeStep.toFloat()
            this.value = snapped.toFloat()
            labelBehavior = LabelFormatter.LABEL_GONE
            addOnChangeListener { _, v, _ ->
                valueLabel.text = textForValue(v.roundToInt(), defaultValue)
            }
        }
        val textMargin = dp(20)
        val sliderMargin = dp(16)
        add(textLabel, lParams(wrapContent, wrapContent) {
            if (belowView == null) topOfParent(textMargin)
            else below(belowView, dp(12))
            startOfParent(dp(24))
        })
        add(valueLabel, lParams(wrapContent, wrapContent) {
            if (belowView == null) topOfParent(textMargin)
            else below(belowView, dp(12))
            endOfParent(dp(24))
        })
        add(slider, lParams(matchConstraints, wrapContent) {
            below(valueLabel, dp(4))
            centerHorizontally(sliderMargin)
        })
        return slider
    }

    private fun showDialog() {
        var messageText: TextView? = null
        val primarySlider: Slider
        val secondarySlider: Slider
        val dialogContent = context.constraintLayout {
            if (dialogMessage != null) {
                messageText = textView { text = dialogMessage }
                add(messageText, lParams {
                    verticalMargin = dp(8)
                    horizontalMargin = dp(24)
                })
            }
            primarySlider = addSliderRow(label, value, default, messageText)
            secondarySlider = addSliderRow(secondaryLabel, secondaryValue, secondaryDefault, primarySlider)
        }
        MaterialAlertDialogBuilder(context)
            .setTitle(this@TwinSeekBarPreference.dialogTitle)
            .setView(dialogContent)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                setValue(primarySlider.value.roundToInt(), secondarySlider.value.roundToInt())
            }
            .setNeutralButton(R.string.default_) { _, _ ->
                setValue(default, secondaryDefault)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun setValue(primary: Int, secondary: Int) {
        if (callChangeListener(primary to secondary)) {
            persistValues(primary, secondary)
            notifyChanged()
        }
    }

    private fun textForValue(value: Int, default: Int? = null): String =
        when {
            value == default && defaultLabel != null -> defaultLabel!!
            unit.isEmpty() -> "$value"
            else -> "$value $unit"
        }

    object SimpleSummaryProvider : SummaryProvider<TwinSeekBarPreference> {
        override fun provideSummary(preference: TwinSeekBarPreference): CharSequence {
            return preference.run {
                val primary = textForValue(value, default)
                val secondary = textForValue(secondaryValue, secondaryDefault)
                "$primary / $secondary"
            }
        }
    }
}
