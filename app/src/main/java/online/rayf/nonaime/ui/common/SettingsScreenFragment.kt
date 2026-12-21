/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Nona IME Contributors
 */
package online.rayf.nonaime.ui.common

import android.content.Context
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.addTextChangedListener
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import online.rayf.nonaime.R
import online.rayf.nonaime.data.prefs.BoolPref
import online.rayf.nonaime.data.prefs.EnumPref
import online.rayf.nonaime.data.prefs.IntPref
import online.rayf.nonaime.data.prefs.LabeledEnum
import online.rayf.nonaime.data.prefs.NonaPrefs
import online.rayf.nonaime.data.prefs.ThemePref
import online.rayf.nonaime.data.theme.Theme
import online.rayf.nonaime.data.theme.ThemeManager
import online.rayf.nonaime.ui.main.settings.theme.ResponsiveThemeListView
import online.rayf.nonaime.ui.main.settings.theme.SimpleThemeListAdapter
import online.rayf.nonaime.utils.applyM3SegmentedBackground
import online.rayf.nonaime.utils.dp
import online.rayf.nonaime.utils.m3Color
import online.rayf.nonaime.utils.m3MediumTypeface
import online.rayf.nonaime.utils.materialTextInput
import online.rayf.nonaime.utils.onPositiveButtonClick
import online.rayf.nonaime.utils.str
import kotlin.math.roundToInt

/**
 * Unified declarative Material 3 Expressive settings screen backed directly by [RecyclerView]
 * and [NonaPrefs] (zero `androidx.preference`, zero `splitties`).
 */
abstract class SettingsScreenFragment : Fragment() {

    sealed class SettingEntry {
        data class Section(val title: String) : SettingEntry()

        data class Action(
            val title: String,
            val summary: String? = null,
            @DrawableRes val iconRes: Int = 0,
            val enabled: Boolean = true,
            val onClick: (() -> Unit)? = null
        ) : SettingEntry()

        data class Switch(
            val title: String,
            val summary: String? = null,
            val pref: BoolPref,
            val enabled: Boolean = true,
            val onChanged: ((Boolean) -> Unit)? = null
        ) : SettingEntry()

        data class Choice(
            val title: String,
            val currentLabel: String,
            val labels: List<String>,
            val selectedIndex: Int,
            val enabled: Boolean = true,
            val onSelect: (Int) -> Unit
        ) : SettingEntry()

        data class SliderPref(
            val title: String,
            val pref: IntPref,
            @StringRes val defaultLabelRes: Int? = null,
            val enabled: Boolean = true
        ) : SettingEntry()

        data class TwinSliderPref(
            val title: String,
            @StringRes val primaryLabelRes: Int,
            val primaryPref: IntPref,
            @StringRes val secondaryLabelRes: Int,
            val secondaryPref: IntPref,
            @StringRes val defaultLabelRes: Int? = null,
            val enabled: Boolean = true
        ) : SettingEntry()

        data class IntInputPref(
            val title: String,
            val pref: IntPref,
            val min: Int,
            val max: Int,
            val unit: String = "",
            val enabled: Boolean = true
        ) : SettingEntry()

        data class ThemeChoice(
            val title: String,
            val pref: ThemePref,
            val enabled: Boolean = true
        ) : SettingEntry()
    }

    inner class SettingsBuilder(val context: Context) {
        internal val items = ArrayList<SettingEntry>()

        fun section(@StringRes titleRes: Int) {
            items.add(SettingEntry.Section(context.getString(titleRes)))
        }

        fun section(title: String) {
            items.add(SettingEntry.Section(title))
        }

        fun action(
            @StringRes titleRes: Int,
            @StringRes summaryRes: Int = 0,
            summaryText: String? = null,
            @DrawableRes iconRes: Int = 0,
            enabled: Boolean = true,
            onClick: (() -> Unit)? = null
        ) {
            val summary = summaryText ?: if (summaryRes != 0) context.getString(summaryRes) else null
            items.add(
                SettingEntry.Action(
                    title = context.getString(titleRes),
                    summary = summary,
                    iconRes = iconRes,
                    enabled = enabled,
                    onClick = onClick
                )
            )
        }

        fun action(
            title: String,
            summary: String? = null,
            @DrawableRes iconRes: Int = 0,
            enabled: Boolean = true,
            onClick: (() -> Unit)? = null
        ) {
            items.add(SettingEntry.Action(title, summary, iconRes, enabled, onClick))
        }

        fun switch(
            @StringRes titleRes: Int,
            pref: BoolPref,
            @StringRes summaryRes: Int = 0,
            enabled: Boolean = true,
            onChanged: ((Boolean) -> Unit)? = null
        ) {
            val summary = if (summaryRes != 0) context.getString(summaryRes) else null
            items.add(
                SettingEntry.Switch(
                    title = context.getString(titleRes),
                    summary = summary,
                    pref = pref,
                    enabled = enabled,
                    onChanged = onChanged
                )
            )
        }

        fun <E> enumChoice(
            @StringRes titleRes: Int,
            pref: EnumPref<E>,
            entries: List<E>,
            enabled: Boolean = true,
            onChanged: ((E) -> Unit)? = null
        ) where E : Enum<E>, E : LabeledEnum {
            val current = pref.getValue()
            val labels = entries.map { context.getString(it.stringRes) }
            val idx = entries.indexOf(current).coerceAtLeast(0)
            items.add(
                SettingEntry.Choice(
                    title = context.getString(titleRes),
                    currentLabel = labels[idx],
                    labels = labels,
                    selectedIndex = idx,
                    enabled = enabled,
                    onSelect = { picked ->
                        val v = entries[picked]
                        pref.setValue(v)
                        onChanged?.invoke(v)
                    }
                )
            )
        }

        fun choice(
            @StringRes titleRes: Int,
            currentLabel: String,
            labels: List<String>,
            selectedIndex: Int,
            enabled: Boolean = true,
            onSelect: (Int) -> Unit
        ) {
            items.add(
                SettingEntry.Choice(
                    title = context.getString(titleRes),
                    currentLabel = currentLabel,
                    labels = labels,
                    selectedIndex = selectedIndex,
                    enabled = enabled,
                    onSelect = onSelect
                )
            )
        }

        fun slider(
            @StringRes titleRes: Int,
            pref: IntPref,
            @StringRes defaultLabelRes: Int? = null,
            enabled: Boolean = true
        ) {
            items.add(SettingEntry.SliderPref(context.getString(titleRes), pref, defaultLabelRes, enabled))
        }

        fun twinSlider(
            @StringRes titleRes: Int,
            @StringRes primaryLabelRes: Int,
            primaryPref: IntPref,
            @StringRes secondaryLabelRes: Int,
            secondaryPref: IntPref,
            @StringRes defaultLabelRes: Int? = null,
            enabled: Boolean = true
        ) {
            items.add(
                SettingEntry.TwinSliderPref(
                    title = context.getString(titleRes),
                    primaryLabelRes = primaryLabelRes,
                    primaryPref = primaryPref,
                    secondaryLabelRes = secondaryLabelRes,
                    secondaryPref = secondaryPref,
                    defaultLabelRes = defaultLabelRes,
                    enabled = enabled
                )
            )
        }

        fun intInput(
            @StringRes titleRes: Int,
            pref: IntPref,
            min: Int = pref.min,
            max: Int = pref.max,
            unit: String = pref.unit,
            enabled: Boolean = true
        ) {
            items.add(SettingEntry.IntInputPref(context.getString(titleRes), pref, min, max, unit, enabled))
        }

        fun themeChoice(
            @StringRes titleRes: Int,
            pref: ThemePref,
            enabled: Boolean = true
        ) {
            items.add(SettingEntry.ThemeChoice(context.getString(titleRes), pref, enabled))
        }
    }

    protected abstract fun SettingsBuilder.buildScreen()

    private lateinit var recyclerView: RecyclerView
    private val adapter = SettingsAdapter()
    private val displayedItems = ArrayList<SettingEntry>()
    private var activeDialog: AlertDialog? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val ctx = requireContext()
        val baseBottomPad = ctx.dp(24)
        recyclerView = RecyclerView(ctx).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            layoutManager = LinearLayoutManager(ctx)
            adapter = this@SettingsScreenFragment.adapter
            clipToPadding = false
            itemAnimator = null
            setPadding(0, ctx.dp(4), 0, baseBottomPad)
        }
        ViewCompat.setOnApplyWindowInsetsListener(recyclerView) { v, insets ->
            val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            v.updatePadding(bottom = navBottom + baseBottomPad)
            insets
        }
        return recyclerView
    }

    override fun onResume() {
        super.onResume()
        refreshScreen()
    }

    override fun onStop() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !NonaPrefs.isRestoringAndExiting) {
            NonaPrefs.getInstance().syncToDeviceProtectedStorage(requireContext().applicationContext)
        }
        super.onStop()
    }

    override fun onDestroyView() {
        activeDialog?.dismiss()
        activeDialog = null
        super.onDestroyView()
    }

    private fun trackDialog(dialog: AlertDialog): AlertDialog {
        activeDialog?.dismiss()
        activeDialog = dialog
        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
        }
        return dialog
    }

    protected fun refreshScreen() {
        val ctx = context ?: return
        val builder = SettingsBuilder(ctx)
        builder.buildScreen()
        displayedItems.clear()
        displayedItems.addAll(builder.items)
        adapter.notifyDataSetChanged()
    }

    private fun formatIntValue(ctx: Context, value: Int, defaultVal: Int, unit: String, @StringRes defaultLabelRes: Int?): String {
        if (defaultLabelRes != null && value == defaultVal) {
            return ctx.getString(defaultLabelRes)
        }
        return if (unit.isEmpty()) value.toString() else "$value $unit"
    }

    private fun showChoiceDialog(item: SettingEntry.Choice) {
        val ctx = requireContext()
        trackDialog(
            MaterialAlertDialogBuilder(ctx)
                .setTitle(item.title)
                .setSingleChoiceItems(item.labels.toTypedArray(), item.selectedIndex) { dialog, which ->
                    dialog.dismiss()
                    if (which != item.selectedIndex) {
                        item.onSelect(which)
                        refreshScreen()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        )
    }

    private fun showSliderDialog(item: SettingEntry.SliderPref) {
        val ctx = requireContext()
        val pref = item.pref
        val step = pref.step.coerceAtLeast(1)
        var current = pref.getValue().coerceIn(pref.min, pref.max)

        val valueLabel = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = m3MediumTypeface
            setTextColor(ctx.m3Color(androidx.appcompat.R.attr.colorPrimary))
            gravity = Gravity.CENTER
            text = formatIntValue(ctx, current, pref.defaultValue, pref.unit, item.defaultLabelRes)
        }
        val slider = Slider(ctx).apply {
            valueFrom = pref.min.toFloat()
            valueTo = pref.max.toFloat()
            stepSize = step.toFloat()
            value = (((current - pref.min) / step) * step + pref.min).coerceIn(pref.min, pref.max).toFloat()
            addOnChangeListener { _, v, _ ->
                current = v.roundToInt()
                valueLabel.text = formatIntValue(ctx, current, pref.defaultValue, pref.unit, item.defaultLabelRes)
            }
        }
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(24), ctx.dp(16), ctx.dp(24), ctx.dp(8))
            addView(valueLabel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(slider, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = ctx.dp(8)
            })
        }
        trackDialog(
            MaterialAlertDialogBuilder(ctx)
                .setTitle(item.title)
                .setView(container)
                .setNeutralButton(R.string.default_) { _, _ ->
                    pref.setValue(pref.defaultValue)
                    refreshScreen()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    pref.setValue(current)
                    refreshScreen()
                }
                .show()
        )
    }

    private fun showTwinSliderDialog(item: SettingEntry.TwinSliderPref) {
        val ctx = requireContext()
        val p1 = item.primaryPref
        val p2 = item.secondaryPref
        var v1 = p1.getValue().coerceIn(p1.min, p1.max)
        var v2 = p2.getValue().coerceIn(p2.min, p2.max)

        fun buildSliderRow(
            @StringRes labelRes: Int,
            pref: IntPref,
            initial: Int,
            onValue: (Int) -> Unit
        ): View {
            val step = pref.step.coerceAtLeast(1)
            val header = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleTv = TextView(ctx).apply {
                setText(labelRes)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(ctx.m3Color(com.google.android.material.R.attr.colorOnSurface))
            }
            val valTv = TextView(ctx).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = m3MediumTypeface
                setTextColor(ctx.m3Color(androidx.appcompat.R.attr.colorPrimary))
                text = formatIntValue(ctx, initial, pref.defaultValue, pref.unit, item.defaultLabelRes)
            }
            header.addView(titleTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            header.addView(valTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            val slider = Slider(ctx).apply {
                valueFrom = pref.min.toFloat()
                valueTo = pref.max.toFloat()
                stepSize = step.toFloat()
                value = (((initial - pref.min) / step) * step + pref.min).coerceIn(pref.min, pref.max).toFloat()
                addOnChangeListener { _, v, _ ->
                    val iv = v.roundToInt()
                    onValue(iv)
                    valTv.text = formatIntValue(ctx, iv, pref.defaultValue, pref.unit, item.defaultLabelRes)
                }
            }
            return LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(header)
                addView(slider)
            }
        }

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(24), ctx.dp(16), ctx.dp(24), ctx.dp(8))
            addView(buildSliderRow(item.primaryLabelRes, p1, v1) { v1 = it })
            addView(
                buildSliderRow(item.secondaryLabelRes, p2, v2) { v2 = it },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = ctx.dp(12)
                }
            )
        }
        trackDialog(
            MaterialAlertDialogBuilder(ctx)
                .setTitle(item.title)
                .setView(container)
                .setNeutralButton(R.string.default_) { _, _ ->
                    p1.setValue(p1.defaultValue)
                    p2.setValue(p2.defaultValue)
                    refreshScreen()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    p1.setValue(v1)
                    p2.setValue(v2)
                    refreshScreen()
                }
                .show()
        )
    }

    private fun showIntInputDialog(item: SettingEntry.IntInputPref) {
        val ctx = requireContext()
        val (inputLayout, editText) = ctx.materialTextInput {
            hint = item.title
            if (item.unit.isNotEmpty()) suffixText = item.unit
        }
        editText.inputType = InputType.TYPE_CLASS_NUMBER or
            if (item.min < 0) InputType.TYPE_NUMBER_FLAG_SIGNED else 0
        val current = item.pref.getValue().toString()
        editText.setText(current)
        editText.setSelection(current.length)
        editText.addTextChangedListener { inputLayout.error = null }

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(24), ctx.dp(12), ctx.dp(24), ctx.dp(4))
            addView(inputLayout, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        trackDialog(
            MaterialAlertDialogBuilder(ctx)
                .setTitle(item.title)
                .setView(container)
                .setNeutralButton(R.string.default_) { _, _ ->
                    item.pref.setValue(item.pref.defaultValue)
                    refreshScreen()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        ).onPositiveButtonClick {
                val parsed = editText.str.trim().toIntOrNull()
                if (parsed == null || parsed < item.min || parsed > item.max) {
                    inputLayout.error = ctx.getString(R.string.invalid_value)
                    false
                } else {
                    item.pref.setValue(parsed)
                    refreshScreen()
                    true
                }
            }
    }

    private fun showThemePickerDialog(item: SettingEntry.ThemeChoice) {
        val ctx = requireContext()
        val allThemes = ThemeManager.getAllThemes()
        val current = item.pref.getValue()
        val listAdapter = object : SimpleThemeListAdapter<Theme>(allThemes) {
            override fun onClick(theme: Theme) {}
        }.apply {
            selected = allThemes.indexOfFirst { it.name == current.name }
        }
        val listView = ResponsiveThemeListView(ctx).apply {
            minCardWidth = ctx.dp(136)
            adapter = listAdapter
        }
        trackDialog(
            MaterialAlertDialogBuilder(ctx)
                .setTitle(item.title)
                .setView(listView)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    listAdapter.selectedTheme?.let {
                        item.pref.setValue(it)
                        refreshScreen()
                    }
                }
                .show()
        )
    }

    private inner class SettingsAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        override fun getItemCount(): Int = displayedItems.size

        override fun getItemViewType(position: Int): Int = when (displayedItems[position]) {
            is SettingEntry.Section -> TYPE_SECTION
            is SettingEntry.Switch -> TYPE_SWITCH
            else -> TYPE_ROW
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val ctx = parent.context
            return when (viewType) {
                TYPE_SECTION -> {
                    val tv = TextView(ctx).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        typeface = m3MediumTypeface
                        setTextColor(ctx.m3Color(androidx.appcompat.R.attr.colorPrimary))
                        setPadding(ctx.dp(28), ctx.dp(18), ctx.dp(24), ctx.dp(8))
                        layoutParams = RecyclerView.LayoutParams(
                            RecyclerView.LayoutParams.MATCH_PARENT,
                            RecyclerView.LayoutParams.WRAP_CONTENT
                        )
                    }
                    SectionVH(tv)
                }
                TYPE_SWITCH -> RowVH(ctx, withSwitch = true)
                else -> RowVH(ctx, withSwitch = false)
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val entry = displayedItems[position]
            if (holder is SectionVH && entry is SettingEntry.Section) {
                holder.title.text = entry.title
                return
            }
            if (holder !is RowVH) return

            val isFirst = position == 0 || displayedItems[position - 1] is SettingEntry.Section
            val isLast = position == displayedItems.lastIndex || displayedItems[position + 1] is SettingEntry.Section
            holder.applyCardShape(isFirst, isLast)

            val ctx = holder.itemView.context
            when (entry) {
                is SettingEntry.Action -> {
                    holder.bindBasic(entry.title, entry.summary, entry.iconRes, entry.enabled)
                    holder.itemView.setOnClickListener(
                        if (entry.enabled && entry.onClick != null) View.OnClickListener { entry.onClick.invoke() } else null
                    )
                    holder.itemView.isClickable = entry.enabled && entry.onClick != null
                }
                is SettingEntry.Switch -> {
                    holder.bindBasic(entry.title, entry.summary, 0, entry.enabled)
                    val checked = entry.pref.getValue()
                    holder.switchWidget?.apply {
                        setOnCheckedChangeListener(null)
                        isChecked = checked
                        isEnabled = entry.enabled
                        setOnCheckedChangeListener { _, isChecked ->
                            entry.pref.setValue(isChecked)
                            entry.onChanged?.invoke(isChecked)
                            post { if (isAdded) refreshScreen() }
                        }
                    }
                    holder.itemView.setOnClickListener {
                        if (!entry.enabled) return@setOnClickListener
                        holder.switchWidget?.toggle()
                    }
                    holder.itemView.isClickable = entry.enabled
                }
                is SettingEntry.Choice -> {
                    holder.bindBasic(entry.title, entry.currentLabel, 0, entry.enabled)
                    holder.itemView.setOnClickListener {
                        if (entry.enabled) showChoiceDialog(entry)
                    }
                    holder.itemView.isClickable = entry.enabled
                }
                is SettingEntry.SliderPref -> {
                    val summary = formatIntValue(
                        ctx,
                        entry.pref.getValue(),
                        entry.pref.defaultValue,
                        entry.pref.unit,
                        entry.defaultLabelRes
                    )
                    holder.bindBasic(entry.title, summary, 0, entry.enabled)
                    holder.itemView.setOnClickListener {
                        if (entry.enabled) showSliderDialog(entry)
                    }
                    holder.itemView.isClickable = entry.enabled
                }
                is SettingEntry.TwinSliderPref -> {
                    val s1 = formatIntValue(ctx, entry.primaryPref.getValue(), entry.primaryPref.defaultValue, entry.primaryPref.unit, entry.defaultLabelRes)
                    val s2 = formatIntValue(ctx, entry.secondaryPref.getValue(), entry.secondaryPref.defaultValue, entry.secondaryPref.unit, entry.defaultLabelRes)
                    val summary = "${ctx.getString(entry.primaryLabelRes)} $s1 · ${ctx.getString(entry.secondaryLabelRes)} $s2"
                    holder.bindBasic(entry.title, summary, 0, entry.enabled)
                    holder.itemView.setOnClickListener {
                        if (entry.enabled) showTwinSliderDialog(entry)
                    }
                    holder.itemView.isClickable = entry.enabled
                }
                is SettingEntry.IntInputPref -> {
                    val v = entry.pref.getValue()
                    val summary = if (entry.unit.isEmpty()) v.toString() else "$v ${entry.unit}"
                    holder.bindBasic(entry.title, summary, 0, entry.enabled)
                    holder.itemView.setOnClickListener {
                        if (entry.enabled) showIntInputDialog(entry)
                    }
                    holder.itemView.isClickable = entry.enabled
                }
                is SettingEntry.ThemeChoice -> {
                    val summary = entry.pref.getValue().displayName(ctx)
                    holder.bindBasic(entry.title, summary, 0, entry.enabled)
                    holder.itemView.setOnClickListener {
                        if (entry.enabled) showThemePickerDialog(entry)
                    }
                    holder.itemView.isClickable = entry.enabled
                }
                is SettingEntry.Section -> {}
            }
        }
    }

    private class SectionVH(val title: TextView) : RecyclerView.ViewHolder(title)

    private class RowVH(ctx: Context, withSwitch: Boolean) : RecyclerView.ViewHolder(
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ctx.dp(60)
            setPadding(ctx.dp(18), ctx.dp(14), ctx.dp(18), ctx.dp(14))
            layoutParams = RecyclerView.LayoutParams(
                RecyclerView.LayoutParams.MATCH_PARENT,
                RecyclerView.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = ctx.dp(16)
                marginEnd = ctx.dp(16)
            }
        }
    ) {
        private val root = itemView as LinearLayout

        val iconView = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            imageTintList = ColorStateList.valueOf(ctx.m3Color(com.google.android.material.R.attr.colorOnSurfaceVariant))
            visibility = View.GONE
        }

        val titleView = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(ctx.m3Color(com.google.android.material.R.attr.colorOnSurface))
            typeface = m3MediumTypeface
        }

        val summaryView = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(ctx.m3Color(com.google.android.material.R.attr.colorOnSurfaceVariant))
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }

        val switchWidget: MaterialSwitch? = if (withSwitch) {
            MaterialSwitch(ctx).apply {
                isFocusable = false
            }
        } else null

        init {
            root.addView(
                iconView,
                LinearLayout.LayoutParams(ctx.dp(24), ctx.dp(24)).apply {
                    marginEnd = ctx.dp(16)
                }
            )
            val textCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(titleView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                addView(summaryView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = ctx.dp(2)
                })
            }
            root.addView(textCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            switchWidget?.let { sw ->
                root.addView(
                    sw,
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = ctx.dp(12)
                    }
                )
            }
        }

        fun applyCardShape(isFirst: Boolean, isLast: Boolean) {
            val lp = root.layoutParams as RecyclerView.LayoutParams
            lp.topMargin = if (isFirst) 0 else root.dp(2)
            lp.bottomMargin = if (isLast) root.dp(6) else 0
            root.layoutParams = lp
            root.applyM3SegmentedBackground(isFirst, isLast)
        }

        fun bindBasic(title: String, summary: String?, @DrawableRes iconRes: Int, enabled: Boolean) {
            titleView.text = title
            if (!summary.isNullOrEmpty()) {
                summaryView.text = summary
                summaryView.isVisible = true
            } else {
                summaryView.isVisible = false
            }
            if (iconRes != 0) {
                iconView.setImageDrawable(ContextCompat.getDrawable(root.context, iconRes))
                iconView.isVisible = true
            } else {
                iconView.isVisible = false
            }
            root.alpha = if (enabled) 1f else 0.45f
            root.isEnabled = enabled
        }
    }

    companion object {
        private const val TYPE_SECTION = 0
        private const val TYPE_ROW = 1
        private const val TYPE_SWITCH = 2
    }
}
