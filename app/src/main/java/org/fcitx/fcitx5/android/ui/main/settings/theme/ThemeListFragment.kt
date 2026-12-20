/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.content.res.ColorStateList
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.Keep
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.FloatingActionButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreference
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeFilesManager
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.ui.common.withLoadingDialog
import org.fcitx.fcitx5.android.utils.importErrorDialog
import org.fcitx.fcitx5.android.utils.isDarkMode
import org.fcitx.fcitx5.android.utils.m3Color
import org.fcitx.fcitx5.android.utils.queryFileName
import org.fcitx.fcitx5.android.utils.toast
import splitties.dimensions.dp
import splitties.views.backgroundColor
import splitties.views.dsl.core.add
import splitties.views.dsl.core.frameLayout
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.wrapContent
import java.util.UUID

class ThemeListFragment : Fragment() {

    private enum class Filter { All, Light, Dark, Custom }
    private enum class EditSlot { Light, Dark }

    private lateinit var imageLauncher: ActivityResultLauncher<Theme.Custom?>
    private lateinit var importLauncher: ActivityResultLauncher<String>
    private lateinit var exportLauncher: ActivityResultLauncher<String>
    private lateinit var themeListAdapter: ThemeListAdapter

    private lateinit var slotSwitchContainer: View
    private lateinit var slotToggleGroup: MaterialButtonToggleGroup
    private lateinit var lightSlotBtn: MaterialButton
    private lateinit var darkSlotBtn: MaterialButton
    private lateinit var filterChipGroup: ChipGroup
    private lateinit var emptyCustomView: TextView
    private lateinit var recyclerView: ResponsiveThemeListView

    private val filterChips = LinkedHashMap<Filter, Chip>()
    private var currentFilter: Filter = Filter.All
    private var editingSlot: EditSlot = EditSlot.Light
    private var suppressSlotCallback: Boolean = false
    private var suppressFilterCallback: Boolean = false

    private val followSystemPref = ThemeManager.prefs.followSystemDayNightTheme
    private var beingExported: Theme.Custom? = null

    @Keep
    private val onThemeChangeListener = ThemeManager.OnThemeChangeListener {
        lifecycleScope.launch {
            if (!isAdded) return@launch
            refreshUiState()
        }
    }

    @Keep
    private val onFollowSystemChanged = ManagedPreference.OnChangeListener<Boolean> { _, _ ->
        lifecycleScope.launch {
            if (!isAdded) return@launch
            refreshUiState(syncPreview = true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        editingSlot = if (resources.configuration.isDarkMode()) EditSlot.Dark else EditSlot.Light

        imageLauncher = registerForActivityResult(CustomThemeActivity.Contract()) { result ->
            if (result == null) return@registerForActivityResult
            when (result) {
                is CustomThemeActivity.BackgroundResult.Created -> {
                    val theme = result.theme
                    ThemeManager.saveTheme(theme)
                    assignThemeToCurrentTarget(theme)
                    refreshUiState(syncPreview = true)
                }
                is CustomThemeActivity.BackgroundResult.Deleted -> {
                    ThemeManager.deleteTheme(result.name)
                    refreshUiState(syncPreview = true)
                }
                is CustomThemeActivity.BackgroundResult.Updated -> {
                    ThemeManager.saveTheme(result.theme)
                    refreshUiState(syncPreview = true)
                }
            }
        }
        importLauncher =
            registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
                if (uri == null) return@registerForActivityResult
                val ctx = requireContext()
                val cr = ctx.contentResolver
                lifecycleScope.withLoadingDialog(ctx) {
                    val name = cr.queryFileName(uri) ?: return@withLoadingDialog
                    val ext = name.substringAfterLast('.')
                    if (ext != "zip") {
                        ctx.importErrorDialog(R.string.exception_theme_filename, ext)
                        return@withLoadingDialog
                    }
                    try {
                        val (_, theme, migrated) = withContext(Dispatchers.IO) {
                            val inputStream = cr.openInputStream(uri)!!
                            ThemeFilesManager.importTheme(inputStream).getOrThrow()
                        }
                        ThemeManager.refreshThemes()
                        assignThemeToCurrentTarget(theme)
                        refreshUiState(syncPreview = true)
                        if (migrated) {
                            ctx.toast(R.string.theme_migrated)
                        }
                    } catch (e: Exception) {
                        ctx.importErrorDialog(e)
                    }
                }
            }
        exportLauncher =
            registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
                if (uri == null) return@registerForActivityResult
                val ctx = requireContext()
                val exported = beingExported ?: return@registerForActivityResult
                beingExported = null
                lifecycleScope.withLoadingDialog(requireContext()) {
                    try {
                        withContext(Dispatchers.IO) {
                            val outputStream = ctx.contentResolver.openOutputStream(uri)!!
                            ThemeFilesManager.exportTheme(exported, outputStream).getOrThrow()
                        }
                    } catch (e: Exception) {
                        ctx.toast(e)
                    }
                }
            }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = with(requireContext()) {
        val surfaceColor = m3Color(com.google.android.material.R.attr.colorSurface)
        val onSurfaceVariant = m3Color(com.google.android.material.R.attr.colorOnSurfaceVariant)
        val primaryContainer = m3Color(com.google.android.material.R.attr.colorPrimaryContainer)
        val onPrimaryContainer = m3Color(com.google.android.material.R.attr.colorOnPrimaryContainer)
        val secondaryContainer = m3Color(com.google.android.material.R.attr.colorSecondaryContainer)
        val onSecondaryContainer = m3Color(com.google.android.material.R.attr.colorOnSecondaryContainer)
        val outlineColor = m3Color(com.google.android.material.R.attr.colorOutline)

        // Authentic Material 3 Segmented Button Group for Light / Dark theme slot
        fun createSlotButton(iconRes: Int) = MaterialButton(
            this,
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            id = View.generateViewId()
            setIconResource(iconRes)
            iconSize = dp(16)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = dp(6)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            insetTop = 0
            insetBottom = 0
            minHeight = dp(40)
            minimumHeight = dp(40)
        }

        lightSlotBtn = createSlotButton(R.drawable.ic_baseline_light_mode_24)
        darkSlotBtn = createSlotButton(R.drawable.ic_baseline_dark_mode_24)

        slotToggleGroup = MaterialButtonToggleGroup(this).apply {
            isSingleSelection = true
            isSelectionRequired = true
            addView(lightSlotBtn, LinearLayout.LayoutParams(0, wrapContent, 1f))
            addView(darkSlotBtn, LinearLayout.LayoutParams(0, wrapContent, 1f))
            addOnButtonCheckedListener { _, checkedId, isChecked ->
                if (!isChecked || suppressSlotCallback) return@addOnButtonCheckedListener
                val nextSlot = if (checkedId == lightSlotBtn.id) EditSlot.Light else EditSlot.Dark
                if (editingSlot != nextSlot) {
                    editingSlot = nextSlot
                    if (nextSlot == EditSlot.Light && currentFilter == Filter.Dark) {
                        selectFilter(Filter.Light)
                    } else if (nextSlot == EditSlot.Dark && currentFilter == Filter.Light) {
                        selectFilter(Filter.Dark)
                    }
                    syncParentPreview()
                }
            }
        }

        slotSwitchContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(2))
            addView(slotToggleGroup, LinearLayout.LayoutParams(matchParent, wrapContent))
        }

        // Authentic Material 3 Filter ChipGroup (All / Light / Dark / Custom)
        val chipStates = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        val chipBgColors = ColorStateList(chipStates, intArrayOf(secondaryContainer, android.graphics.Color.TRANSPARENT))
        val chipTextColors = ColorStateList(chipStates, intArrayOf(onSecondaryContainer, onSurfaceVariant))
        val chipStrokeColors = ColorStateList(chipStates, intArrayOf(android.graphics.Color.TRANSPARENT, outlineColor))
        val chipCheckedTint = ColorStateList.valueOf(onSecondaryContainer)

        filterChips.clear()
        filterChipGroup = ChipGroup(this).apply {
            isSingleSelection = true
            isSelectionRequired = true
            isSingleLine = true
            chipSpacingHorizontal = dp(8)
            listOf(
                Filter.All to R.string.theme_filter_all,
                Filter.Light to R.string.theme_filter_light,
                Filter.Dark to R.string.theme_filter_dark,
                Filter.Custom to R.string.theme_filter_custom
            ).forEach { (filter, resId) ->
                val chip = Chip(this@with).apply {
                    id = View.generateViewId()
                    setText(resId)
                    isCheckable = true
                    isCheckedIconVisible = true
                    setCheckedIconResource(R.drawable.ic_baseline_check_24)
                    checkedIconTint = chipCheckedTint
                    chipBackgroundColor = chipBgColors
                    setTextColor(chipTextColors)
                    chipStrokeColor = chipStrokeColors
                    chipStrokeWidth = dp(1f)
                    setEnsureMinTouchTargetSize(false)
                }
                filterChips[filter] = chip
                addView(chip)
            }
            setOnCheckedStateChangeListener { _, checkedIds ->
                if (suppressFilterCallback) return@setOnCheckedStateChangeListener
                val id = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
                val picked = filterChips.entries.firstOrNull { it.value.id == id }?.key ?: return@setOnCheckedStateChangeListener
                if (currentFilter != picked) {
                    currentFilter = picked
                    applyFilteredThemes()
                }
            }
        }

        val chipsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setPadding(dp(16), dp(8), dp(16), dp(4))
            clipToPadding = false
            addView(filterChipGroup, ViewGroup.LayoutParams(wrapContent, wrapContent))
        }

        themeListAdapter = object : ThemeListAdapter() {
            override fun onSelectTheme(theme: Theme) = selectTheme(theme)
            override fun onEditTheme(theme: Theme.Custom) = editTheme(theme)
            override fun onExportTheme(theme: Theme.Custom) = exportTheme(theme)
        }

        val fabClearance = dp(88)
        recyclerView = ResponsiveThemeListView(this).apply {
            backgroundColor = surfaceColor
            adapter = themeListAdapter
            clipToPadding = false
            setPadding(paddingLeft, dp(4), paddingRight, fabClearance)
        }

        emptyCustomView = TextView(this).apply {
            setText(R.string.theme_empty_custom)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(onSurfaceVariant)
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(40), dp(32), dp(88))
            isVisible = false
        }

        val listHost = frameLayout {
            add(recyclerView, lParams(matchParent, matchParent))
            add(emptyCustomView, lParams(matchParent, wrapContent) {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            })
        }

        val contentColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            backgroundColor = surfaceColor
            addView(slotSwitchContainer, LinearLayout.LayoutParams(matchParent, wrapContent))
            addView(chipsScroll, LinearLayout.LayoutParams(matchParent, wrapContent))
            addView(listHost, LinearLayout.LayoutParams(matchParent, 0, 1f))
        }

        // Standard Material 3 bottom-end FAB for "+ New Theme"
        val fab = FloatingActionButton(this).apply {
            backgroundTintList = ColorStateList.valueOf(primaryContainer)
            imageTintList = ColorStateList.valueOf(onPrimaryContainer)
            setImageResource(R.drawable.ic_baseline_plus_24)
            contentDescription = getString(R.string.new_theme)
            setOnClickListener { addTheme() }
        }

        ThemeManager.refreshThemes()
        ThemeManager.addOnChangedListener(onThemeChangeListener)
        followSystemPref.registerOnChangeListener(onFollowSystemChanged)
        refreshUiState(syncPreview = true)

        val baseFabMargin = dp(16)
        CoordinatorLayout(this).apply {
            backgroundColor = surfaceColor
            addView(contentColumn, CoordinatorLayout.LayoutParams(matchParent, matchParent))
            addView(
                fab,
                CoordinatorLayout.LayoutParams(wrapContent, wrapContent).apply {
                    gravity = Gravity.BOTTOM or Gravity.END
                    setMargins(baseFabMargin, baseFabMargin, baseFabMargin, baseFabMargin)
                }
            )
            ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
                val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
                fab.updateLayoutParams<CoordinatorLayout.LayoutParams> {
                    bottomMargin = baseFabMargin + navBottom
                }
                recyclerView.setPadding(
                    recyclerView.paddingLeft,
                    dp(4),
                    recyclerView.paddingRight,
                    fabClearance + navBottom
                )
                insets
            }
        }
    }

    private fun selectFilter(filter: Filter) {
        currentFilter = filter
        updateFilterChips()
        applyFilteredThemes()
    }

    private fun refreshUiState(syncPreview: Boolean = false) {
        updateSlotBar()
        updateFilterChips()
        applyFilteredThemes()
        updateSelectedThemes()
        if (syncPreview) {
            syncParentPreview()
        }
    }

    private fun updateSlotBar() {
        val ctx = context ?: return
        val follow = followSystemPref.getValue()
        slotSwitchContainer.isVisible = follow
        if (!follow) return

        val lightTheme = ThemeManager.prefs.lightModeTheme.getValue()
        val darkTheme = ThemeManager.prefs.darkModeTheme.getValue()
        lightSlotBtn.text = ctx.getString(R.string.theme_slot_light, lightTheme.displayName(ctx))
        darkSlotBtn.text = ctx.getString(R.string.theme_slot_dark, darkTheme.displayName(ctx))

        suppressSlotCallback = true
        slotToggleGroup.check(if (editingSlot == EditSlot.Light) lightSlotBtn.id else darkSlotBtn.id)
        suppressSlotCallback = false
    }

    private fun updateFilterChips() {
        val targetId = filterChips[currentFilter]?.id ?: return
        if (filterChipGroup.checkedChipId != targetId) {
            suppressFilterCallback = true
            filterChipGroup.check(targetId)
            suppressFilterCallback = false
        }
    }

    private fun applyFilteredThemes() {
        val all = ThemeManager.getAllThemes()
        val filtered = when (currentFilter) {
            Filter.All -> all
            Filter.Light -> all.filter { !it.isDark }
            Filter.Dark -> all.filter { it.isDark }
            Filter.Custom -> all.filterIsInstance<Theme.Custom>()
        }
        themeListAdapter.setThemes(filtered)
        emptyCustomView.isVisible = currentFilter == Filter.Custom && filtered.isEmpty()
    }

    private fun updateSelectedThemes() {
        val follow = followSystemPref.getValue()
        val active = ThemeManager.activeTheme
        if (follow) {
            themeListAdapter.setSelectedThemes(
                active = active,
                light = ThemeManager.prefs.lightModeTheme.getValue(),
                dark = ThemeManager.prefs.darkModeTheme.getValue()
            )
        } else {
            themeListAdapter.setSelectedThemes(active = active, light = null, dark = null)
        }
    }

    private fun syncParentPreview() {
        val host = parentFragment as? ThemeFragment ?: return
        val targetTheme = if (followSystemPref.getValue()) {
            when (editingSlot) {
                EditSlot.Light -> ThemeManager.prefs.lightModeTheme.getValue()
                EditSlot.Dark -> ThemeManager.prefs.darkModeTheme.getValue()
            }
        } else {
            ThemeManager.activeTheme
        }
        host.previewTheme(targetTheme)
    }

    private fun assignThemeToCurrentTarget(theme: Theme) {
        if (followSystemPref.getValue()) {
            when (editingSlot) {
                EditSlot.Light -> ThemeManager.prefs.lightModeTheme.setValue(theme)
                EditSlot.Dark -> ThemeManager.prefs.darkModeTheme.setValue(theme)
            }
        } else {
            ThemeManager.setNormalModeTheme(theme)
        }
    }

    private fun selectTheme(theme: Theme) {
        assignThemeToCurrentTarget(theme)
        updateSlotBar()
        updateSelectedThemes()
        (parentFragment as? ThemeFragment)?.previewTheme(theme)
    }

    private fun addTheme() {
        val ctx = requireContext()
        val actions = arrayOf(
            getString(R.string.choose_image),
            getString(R.string.import_from_file),
            getString(R.string.duplicate_builtin_theme)
        )
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.new_theme)
            .setNegativeButton(android.R.string.cancel, null)
            .setItems(actions) { _, i ->
                when (i) {
                    0 -> imageLauncher.launch(null)
                    1 -> importLauncher.launch("application/zip")
                    2 -> {
                        val listView = ResponsiveThemeListView(ctx)
                        val container = ctx.frameLayout {
                            val maxHeight = (ctx.resources.displayMetrics.heightPixels * 0.58f).toInt()
                                .coerceAtLeast(dp(260))
                            add(listView, lParams(matchParent, maxHeight))
                        }
                        val dialog = MaterialAlertDialogBuilder(ctx)
                            .setTitle(getString(R.string.duplicate_builtin_theme).removeSuffix("…"))
                            .setNegativeButton(android.R.string.cancel, null)
                            .setView(container)
                            .create()
                        listView.adapter = object :
                            SimpleThemeListAdapter<Theme.Builtin>(ThemeManager.BuiltinThemes) {
                            override fun onClick(theme: Theme.Builtin) {
                                val newTheme =
                                    theme.deriveCustomNoBackground(UUID.randomUUID().toString())
                                ThemeManager.saveTheme(newTheme)
                                refreshUiState()
                                dialog.dismiss()
                            }
                        }
                        dialog.show()
                    }
                }
            }
            .show()
    }

    private fun editTheme(theme: Theme.Custom) {
        imageLauncher.launch(theme)
    }

    private fun exportTheme(theme: Theme.Custom) {
        beingExported = theme
        exportLauncher.launch(theme.name + ".zip")
    }

    override fun onDestroyView() {
        ThemeManager.removeOnChangedListener(onThemeChangeListener)
        followSystemPref.unregisterOnChangeListener(onFollowSystemChanged)
        super.onDestroyView()
    }
}
