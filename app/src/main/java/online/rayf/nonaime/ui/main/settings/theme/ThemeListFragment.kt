/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.ui.main.settings.theme

import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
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
import online.rayf.nonaime.R
import online.rayf.nonaime.data.prefs.Pref
import online.rayf.nonaime.data.theme.Theme
import online.rayf.nonaime.data.theme.ThemeFilesManager
import online.rayf.nonaime.data.theme.ThemeManager
import online.rayf.nonaime.ui.common.withLoadingDialog
import online.rayf.nonaime.utils.dp
import online.rayf.nonaime.utils.importErrorDialog
import online.rayf.nonaime.utils.isDarkMode
import online.rayf.nonaime.utils.m3Color
import online.rayf.nonaime.utils.queryFileName
import online.rayf.nonaime.utils.toast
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
    private var suppressSlotCallback = false
    private var suppressFilterCallback = false

    private val followSystemPref get() = ThemeManager.prefs.followSystemDayNightTheme
    private var beingExported: Theme.Custom? = null

    private val onThemeChangeListener = ThemeManager.OnThemeChangeListener {
        lifecycleScope.launch {
            if (isAdded) refreshUiState()
        }
    }

    private val onFollowSystemChanged = Pref.OnChangeListener<Boolean> { _, _ ->
        lifecycleScope.launch {
            if (isAdded) refreshUiState(syncPreview = true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        editingSlot = if (resources.configuration.isDarkMode()) EditSlot.Dark else EditSlot.Light

        imageLauncher = registerForActivityResult(CustomThemeActivity.Contract()) { result ->
            when (result) {
                is CustomThemeActivity.BackgroundResult.Created -> {
                    ThemeManager.saveTheme(result.theme)
                    assignThemeToCurrentTarget(result.theme)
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
                null -> {}
            }
        }
        importLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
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
                    if (migrated) ctx.toast(R.string.theme_migrated)
                } catch (e: Exception) {
                    ctx.importErrorDialog(e)
                }
            }
        }
        exportLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
            if (uri == null) return@registerForActivityResult
            val ctx = requireContext()
            val exported = beingExported ?: return@registerForActivityResult
            beingExported = null
            lifecycleScope.withLoadingDialog(ctx) {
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
    ): View {
        val ctx = requireContext()
        val surfaceColor = ctx.m3Color(com.google.android.material.R.attr.colorSurface)
        val onSurfaceVariant = ctx.m3Color(com.google.android.material.R.attr.colorOnSurfaceVariant)
        val primaryContainer = ctx.m3Color(com.google.android.material.R.attr.colorPrimaryContainer)
        val onPrimaryContainer = ctx.m3Color(com.google.android.material.R.attr.colorOnPrimaryContainer)
        val secondaryContainer = ctx.m3Color(com.google.android.material.R.attr.colorSecondaryContainer)
        val onSecondaryContainer = ctx.m3Color(com.google.android.material.R.attr.colorOnSecondaryContainer)
        val outlineColor = ctx.m3Color(com.google.android.material.R.attr.colorOutline)

        fun createSlotButton(iconRes: Int) = MaterialButton(
            ctx,
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            id = View.generateViewId()
            setIconResource(iconRes)
            iconSize = ctx.dp(16)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = ctx.dp(6)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            insetTop = 0
            insetBottom = 0
            minHeight = ctx.dp(40)
            minimumHeight = ctx.dp(40)
        }

        lightSlotBtn = createSlotButton(R.drawable.ic_baseline_light_mode_24)
        darkSlotBtn = createSlotButton(R.drawable.ic_baseline_dark_mode_24)

        slotToggleGroup = MaterialButtonToggleGroup(ctx).apply {
            isSingleSelection = true
            isSelectionRequired = true
            addView(lightSlotBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(darkSlotBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addOnButtonCheckedListener { _, checkedId, isChecked ->
                if (!isChecked || suppressSlotCallback) return@addOnButtonCheckedListener
                val nextSlot = if (checkedId == lightSlotBtn.id) EditSlot.Light else EditSlot.Dark
                if (editingSlot != nextSlot) {
                    editingSlot = nextSlot
                    if (nextSlot == EditSlot.Light && currentFilter == Filter.Dark) selectFilter(Filter.Light)
                    else if (nextSlot == EditSlot.Dark && currentFilter == Filter.Light) selectFilter(Filter.Dark)
                    syncParentPreview()
                }
            }
        }

        slotSwitchContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(16), ctx.dp(12), ctx.dp(16), ctx.dp(2))
            addView(slotToggleGroup, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        val chipStates = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        val chipBgColors = ColorStateList(chipStates, intArrayOf(secondaryContainer, Color.TRANSPARENT))
        val chipTextColors = ColorStateList(chipStates, intArrayOf(onSecondaryContainer, onSurfaceVariant))
        val chipStrokeColors = ColorStateList(chipStates, intArrayOf(Color.TRANSPARENT, outlineColor))
        val chipCheckedTint = ColorStateList.valueOf(onSecondaryContainer)

        filterChips.clear()
        filterChipGroup = ChipGroup(ctx).apply {
            isSingleSelection = true
            isSelectionRequired = true
            isSingleLine = true
            chipSpacingHorizontal = ctx.dp(8)
            listOf(
                Filter.All to R.string.theme_filter_all,
                Filter.Light to R.string.theme_filter_light,
                Filter.Dark to R.string.theme_filter_dark,
                Filter.Custom to R.string.theme_filter_custom
            ).forEach { (filter, resId) ->
                val chip = Chip(ctx).apply {
                    id = View.generateViewId()
                    setText(resId)
                    isCheckable = true
                    isCheckedIconVisible = true
                    setCheckedIconResource(R.drawable.ic_baseline_check_24)
                    checkedIconTint = chipCheckedTint
                    chipBackgroundColor = chipBgColors
                    setTextColor(chipTextColors)
                    chipStrokeColor = chipStrokeColors
                    chipStrokeWidth = ctx.dp(1f)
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

        val chipsScroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setPadding(ctx.dp(16), ctx.dp(8), ctx.dp(16), ctx.dp(4))
            clipToPadding = false
            addView(filterChipGroup, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        themeListAdapter = object : ThemeListAdapter() {
            override fun onSelectTheme(theme: Theme) = selectTheme(theme)
            override fun onEditTheme(theme: Theme.Custom) { imageLauncher.launch(theme) }
            override fun onExportTheme(theme: Theme.Custom) {
                beingExported = theme
                exportLauncher.launch("${theme.name}.zip")
            }
        }

        val fabClearance = ctx.dp(88)
        recyclerView = ResponsiveThemeListView(ctx).apply {
            setBackgroundColor(surfaceColor)
            adapter = themeListAdapter
            clipToPadding = false
            setPadding(paddingLeft, ctx.dp(4), paddingRight, fabClearance)
        }

        emptyCustomView = TextView(ctx).apply {
            setText(R.string.theme_empty_custom)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(onSurfaceVariant)
            gravity = Gravity.CENTER
            setPadding(ctx.dp(32), ctx.dp(40), ctx.dp(32), ctx.dp(88))
            isVisible = false
        }

        val listHost = FrameLayout(ctx).apply {
            addView(recyclerView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(emptyCustomView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            })
        }

        val contentColumn = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(surfaceColor)
            addView(slotSwitchContainer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(chipsScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(listHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }

        val fab = FloatingActionButton(ctx).apply {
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

        val baseFabMargin = ctx.dp(16)
        return CoordinatorLayout(ctx).apply {
            setBackgroundColor(surfaceColor)
            addView(contentColumn, CoordinatorLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(
                fab,
                CoordinatorLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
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
                    ctx.dp(4),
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
        if (syncPreview) syncParentPreview()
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
            themeListAdapter.setSelectedThemes(active = active)
        }
    }

    private fun syncParentPreview() {
        val host = parentFragment as? ThemeFragment ?: return
        val targetTheme = if (followSystemPref.getValue()) {
            if (editingSlot == EditSlot.Light) ThemeManager.prefs.lightModeTheme.getValue()
            else ThemeManager.prefs.darkModeTheme.getValue()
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
                        val maxHeight = (ctx.resources.displayMetrics.heightPixels * 0.58f).toInt().coerceAtLeast(ctx.dp(260))
                        val container = FrameLayout(ctx).apply {
                            addView(listView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxHeight))
                        }
                        val dialog = MaterialAlertDialogBuilder(ctx)
                            .setTitle(getString(R.string.duplicate_builtin_theme).removeSuffix("…"))
                            .setNegativeButton(android.R.string.cancel, null)
                            .setView(container)
                            .create()
                        listView.adapter = object : SimpleThemeListAdapter<Theme.Builtin>(ThemeManager.BuiltinThemes) {
                            override fun onClick(theme: Theme.Builtin) {
                                ThemeManager.saveTheme(theme.deriveCustomNoBackground(UUID.randomUUID().toString()))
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

    override fun onDestroyView() {
        ThemeManager.removeOnChangedListener(onThemeChangeListener)
        followSystemPref.unregisterOnChangeListener(onFollowSystemChanged)
        super.onDestroyView()
    }
}
