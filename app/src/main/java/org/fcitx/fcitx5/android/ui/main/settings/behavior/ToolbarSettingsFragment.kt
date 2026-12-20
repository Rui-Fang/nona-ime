package org.fcitx.fcitx5.android.ui.main.settings.behavior

import android.content.res.ColorStateList
import android.os.Build
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import androidx.core.view.MenuProvider
import androidx.lifecycle.Lifecycle
import com.google.android.material.snackbar.Snackbar
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.input.bar.ToolbarItem
import org.fcitx.fcitx5.android.ui.common.BaseDynamicListUi
import org.fcitx.fcitx5.android.ui.common.DynamicListUi
import org.fcitx.fcitx5.android.ui.common.OnItemChangedListener
import org.fcitx.fcitx5.android.ui.main.EditDeleteMenuProvider
import org.fcitx.fcitx5.android.ui.main.MainViewModel.ButtonMode
import org.fcitx.fcitx5.android.ui.main.settings.ProgressFragment
import org.fcitx.fcitx5.android.utils.item
import org.fcitx.fcitx5.android.utils.m3Color

class ToolbarSettingsFragment : ProgressFragment(), OnItemChangedListener<ToolbarItem> {

    private val toolbarItemsPref = AppPrefs.getInstance().keyboard.toolbarItems

    private lateinit var ui: BaseDynamicListUi<ToolbarItem>

    private fun persistToolbarItems() {
        if (isInitialized && ::ui.isInitialized) {
            toolbarItemsPref.setValue(ui.entries.toList())
        }
    }

    override suspend fun initialize(): View {
        val allCandidates = ToolbarItem.allCandidates()
        val initialItems = toolbarItemsPref.getValue()
        val ctx = requireContext()

        val iconTint = ColorStateList.valueOf(
            ctx.m3Color(com.google.android.material.R.attr.colorOnSurfaceVariant)
        )
        ui = ctx.DynamicListUi(
            mode = BaseDynamicListUi.Mode.ChooseOne {
                allCandidates.filter { it !in entries }.toTypedArray()
            },
            initialEntries = initialItems,
            enableOrder = true,
            initLeadingIcon = { item ->
                val iconRes = when (item) {
                    is ToolbarItem.BuiltinItem -> item.builtin.iconRes
                    is ToolbarItem.PinnedAction -> when (item.actionName) {
                        ToolbarItem.ACTION_CHTTRANS -> R.drawable.ic_fcitx_status_chttrans_simp
                        ToolbarItem.ACTION_PINYIN_PREDICTION -> R.drawable.ic_baseline_auto_awesome_24
                        else -> R.drawable.ic_baseline_tune_24
                    }
                }
                visibility = View.VISIBLE
                setImageResource(iconRes)
                imageTintList = iconTint
            },
            show = { it.displayLabel(ctx) }
        )
        ui.addOnItemChangedListener(this)
        ui.setViewModel(viewModel)
        viewModel.toolbarButton.value =
            if (ui.entries.isNotEmpty()) ButtonMode.EDIT else ButtonMode.NONE

        val activity = requireActivity()
        activity.addMenuProvider(
            EditDeleteMenuProvider(
                buttonMode = viewModel.toolbarButton,
                editButtonAction = { ui.enterMultiSelect(activity.onBackPressedDispatcher) },
                deleteButtonAction = { ui.deleteSelected(); ui.exitMultiSelect() },
                menuHost = activity,
                lifecycleOwner = viewLifecycleOwner,
            ),
            viewLifecycleOwner,
            Lifecycle.State.STARTED
        )
        activity.addMenuProvider(
            object : MenuProvider {
                override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
                    menu.item(R.string.toolbar_reset_default) {
                        ui.exitMultiSelect()
                        ui.replaceItems(ToolbarItem.DEFAULT_ITEMS)
                        persistToolbarItems()
                        Snackbar.make(ui.root, R.string.toolbar_reset_done, Snackbar.LENGTH_SHORT)
                            .show()
                    }
                }

                override fun onMenuItemSelected(menuItem: MenuItem): Boolean = false
            },
            viewLifecycleOwner,
            Lifecycle.State.STARTED
        )
        return ui.root
    }

    override fun onStop() {
        if (::ui.isInitialized) {
            ui.exitMultiSelect()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            AppPrefs.getInstance().syncToDeviceEncryptedStorage()
        }
        super.onStop()
    }

    override fun onDestroy() {
        if (::ui.isInitialized) {
            ui.removeItemChangedListener()
        }
        super.onDestroy()
    }

    override fun onItemSwapped(fromIdx: Int, toIdx: Int, item: ToolbarItem) = persistToolbarItems()
    override fun onItemAdded(idx: Int, item: ToolbarItem) = persistToolbarItems()
    override fun onItemRemoved(idx: Int, item: ToolbarItem) = persistToolbarItems()
    override fun onItemRemovedBatch(indexed: List<Pair<Int, ToolbarItem>>) = persistToolbarItems()
    override fun onItemUpdated(idx: Int, old: ToolbarItem, new: ToolbarItem) = persistToolbarItems()
}
