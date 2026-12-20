/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.common

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageButton
import android.widget.ImageView
import androidx.activity.OnBackPressedDispatcher
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnAttach
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.widget.addTextChangedListener
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import arrow.core.identity
import com.google.android.material.behavior.HideViewOnScrollBehavior
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.snackbar.Snackbar
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.utils.m3Color
import org.fcitx.fcitx5.android.utils.materialTextInput
import org.fcitx.fcitx5.android.utils.onPositiveButtonClick
import org.fcitx.fcitx5.android.utils.str
import splitties.dimensions.dp
import splitties.resources.drawable
import splitties.views.backgroundColor
import splitties.views.bottomPadding
import splitties.views.dsl.coordinatorlayout.coordinatorLayout
import splitties.views.dsl.coordinatorlayout.defaultLParams
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.margin
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.verticalLayout
import splitties.views.dsl.core.view
import splitties.views.dsl.core.wrapContent
import splitties.views.dsl.recyclerview.recyclerView
import splitties.views.gravityEndBottom
import splitties.views.imageDrawable
import splitties.views.recyclerview.verticalLayoutManager
import splitties.views.setPaddingDp
import splitties.views.topPadding
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

abstract class BaseDynamicListUi<T>(
    override val ctx: Context,
    private val mode: Mode<T>,
    initialEntries: List<T>,
    enableOrder: Boolean = false,
    initCheckBox: (CheckBox.(T) -> Unit) = { visibility = View.GONE },
    initSettingsButton: (ImageButton.(T) -> Unit) = { visibility = View.GONE },
    initLeadingIcon: (ImageView.(T) -> Unit) = { visibility = View.GONE },
) : Ui,
    DynamicListAdapter<T>(
        initialEntries,
        enableAddAndDelete = mode !is Mode.Immutable,
        enableOrder,
        initCheckBox,
        initEditButton = {},
        initSettingsButton,
        initLeadingIcon
    ) {

    protected var shouldShowFab = false

    protected val fab = view(::FloatingActionButton) {
        backgroundTintList = ColorStateList.valueOf(
            ctx.m3Color(com.google.android.material.R.attr.colorPrimaryContainer)
        )
        imageDrawable = drawable(R.drawable.ic_baseline_plus_24)!!.mutate().apply {
            setTint(ctx.m3Color(com.google.android.material.R.attr.colorOnPrimaryContainer))
        }
    }

    protected val emptyView = textView {
        setText(R.string.list_empty_hint)
        textSize = 14f
        setTextColor(ctx.m3Color(com.google.android.material.R.attr.colorOnSurfaceVariant))
        gravity = Gravity.CENTER
        setPaddingDp(24, 24, 24, 24)
        visibility = if (initialEntries.isEmpty()) View.VISIBLE else View.GONE
    }

    sealed class Mode<T> {
        /**
         * Pick one from a list of [T]
         */
        data class ChooseOne<T>(val candidatesSource: BaseDynamicListUi<T>.() -> Array<T>) :
            Mode<T>()

        /**
         * Enter a string that can be converted into [T]
         */
        data class FreeAdd<T>(
            val hint: String,
            val converter: (String) -> T,
            val validator: (String) -> Boolean = { it.isNotBlank() }
        ) : Mode<T>()

        class Immutable<T> : Mode<T>()

        /**
         * Do nothing
         */
        class Custom<T> : Mode<T>()

        @Suppress("FunctionName")
        companion object {
            fun FreeAddString() = FreeAdd("", ::identity)
        }
    }

    /**
     * whether to show "undo" snackbar after item update
     */
    var enableUndo = true

    /**
     * whether to prompt for confirmation before permanently removing items (swipe or multi-select)
     */
    var confirmDelete = false

    /**
     * suspend "undo" snackbar temporarily to prevent undo undo
     */
    private var suspendUndo = false

    init {
        initEditButton = when (mode) {
            is Mode.ChooseOne -> { _ -> visibility = View.GONE }
            is Mode.FreeAdd -> { entry ->
                visibility = View.VISIBLE
                setOnClickListener {
                    showEditDialog(ctx.getString(R.string.edit), entry) {
                        if (it != entry) updateItem(indexItem(entry), it)
                    }
                }
            }
            is Mode.Immutable -> { _ -> visibility = View.GONE }
            is Mode.Custom -> { _ -> visibility = View.GONE }
        }
        addOnItemChangedListener(object : OnItemChangedListener<T> {
            override fun onItemAdded(idx: Int, item: T) {
                updateEmptyState()
                updateFAB()
                showSnackbar(ctx.getString(R.string.added_x, showEntry(item))) {
                    removeItem(idx)
                }
            }

            override fun onItemRemoved(idx: Int, item: T) {
                updateEmptyState()
                updateFAB()
                showSnackbar(ctx.getString(R.string.removed_x, showEntry(item))) {
                    addItem(idx, item)
                }
            }

            override fun onItemUpdated(idx: Int, old: T, new: T) {
                updateFAB()
                if (mode is Mode.Immutable) return
                showSnackbar(ctx.getString(R.string.edited_x, showEntry(new))) {
                    updateItem(idx, old)
                }
            }

            override fun onItemRemovedBatch(indexed: List<Pair<Int, T>>) {
                updateEmptyState()
                updateFAB()
                showSnackbar(ctx.getString(R.string.removed_n_items, indexed.size)) {
                    indexed.sortedBy { it.first }.forEach {
                        addItem(it.first, it.second)
                    }
                }
            }
        })
    }

    protected fun updateEmptyState() {
        emptyView.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
    }

    override fun requestRemoveItem(idx: Int) {
        if (idx !in entries.indices) return
        if (!confirmDelete) {
            removeItem(idx)
            return
        }
        val item = entries[idx]
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.confirm_delete_title)
            .setMessage(ctx.getString(R.string.confirm_delete_single_msg, showEntry(item)))
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                if (idx in entries.indices) notifyItemChanged(idx)
            }
            .setOnCancelListener {
                if (idx in entries.indices) notifyItemChanged(idx)
            }
            .setPositiveButton(R.string.delete) { _, _ ->
                val currentIdx = indexItem(item)
                if (currentIdx >= 0) {
                    removeItem(currentIdx)
                }
            }
            .show()
    }

    override fun requestDeleteSelected(onDone: () -> Unit) {
        val count = selectedCount
        if (count <= 0) {
            onDone()
            return
        }
        if (!confirmDelete) {
            deleteSelected()
            onDone()
            return
        }
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.confirm_delete_title)
            .setMessage(ctx.getString(R.string.confirm_delete_items_msg, count))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                deleteSelected()
                onDone()
            }
            .show()
    }

    private fun showSnackbar(text: String, action: () -> Unit) {
        if (suspendUndo) return
        val snackbar = Snackbar.make(root, text, Snackbar.LENGTH_SHORT)
        if (enableUndo) {
            snackbar.setAction(R.string.undo) {
                suspendUndo = true
                action.invoke()
                suspendUndo = false
            }
        }
        snackbar.show()
    }

    open fun updateFAB() {
        when (mode) {
            is Mode.ChooseOne -> {
                val candidatesSource = mode.candidatesSource(this)
                if (candidatesSource.isEmpty()) {
                    shouldShowFab = false
                    fab.hide()
                } else {
                    shouldShowFab = true
                    fab.show()
                    fab.setOnClickListener {
                        val items = candidatesSource.map { showEntry(it) }.toTypedArray()
                        MaterialAlertDialogBuilder(ctx)
                            .setTitle(R.string.add)
                            .setItems(items) { _, which -> addItem(item = candidatesSource[which]) }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    }
                }
            }
            is Mode.FreeAdd -> {
                shouldShowFab = true
                fab.show()
                fab.setOnClickListener {
                    showEditDialog(ctx.getString(R.string.add)) { addItem(item = it) }
                }
            }
            is Mode.Immutable -> {
                shouldShowFab = false
                fab.hide()
            }
            is Mode.Custom -> {
            }
        }
    }

    override fun enterMultiSelect(onBackPressedDispatcher: OnBackPressedDispatcher) {
        if (shouldShowFab) {
            fab.hide()
        }
        super.enterMultiSelect(onBackPressedDispatcher)
    }

    override fun exitMultiSelect() {
        if (shouldShowFab) {
            fab.show()
        }
        super.exitMultiSelect()
    }

    override fun replaceItems(newItems: List<T>) {
        super.replaceItems(newItems)
        updateEmptyState()
        updateFAB()
    }

    open fun showEditDialog(
        title: String,
        entry: T? = null,
        block: (T) -> Unit
    ) {
        if (mode !is Mode.FreeAdd) return
        val (inputLayout, editText) = ctx.materialTextInput {
            if (mode.hint.isNotEmpty()) {
                hint = mode.hint
            }
        }
        if (entry != null) {
            editText.setText(showEntry(entry))
        }
        editText.addTextChangedListener { inputLayout.error = null }
        val layout = ctx.verticalLayout {
            setPaddingDp(20, 12, 20, 0)
            add(inputLayout, lParams(matchParent, wrapContent))
        }
        MaterialAlertDialogBuilder(ctx)
            .setTitle(title)
            .setView(layout)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
            .onPositiveButtonClick {
                val str = editText.str
                if (mode.validator(str)) {
                    inputLayout.error = null
                    block(mode.converter(str))
                    true
                } else {
                    inputLayout.error = ctx.getString(R.string.invalid_value)
                    false
                }
            }
        editText.requestFocus()
    }

    protected val recyclerView = recyclerView {
        adapter = this@BaseDynamicListUi
        layoutManager = verticalLayoutManager()
        clipToPadding = false
        topPadding = dp(12)
        bottomPadding = dp(88)
    }

    fun addTouchCallback(
        touchCallback: DynamicListTouchCallback<T> = DynamicListTouchCallback(ctx, this)
    ) {
        itemTouchHelper = ItemTouchHelper(touchCallback).also {
            it.attachToRecyclerView(recyclerView)
        }
    }

    private fun updateViewMargin(insets: WindowInsetsCompat? = null) {
        val windowInsets = (insets ?: ViewCompat.getRootWindowInsets(root)) ?: return
        val navBars = windowInsets.getInsets(WindowInsetsCompat.Type.navigationBars())
        fab.updateLayoutParams<ViewGroup.MarginLayoutParams> {
            bottomMargin = navBars.bottom + ctx.dp(16)
        }
        recyclerView.bottomPadding = navBars.bottom + ctx.dp(88)
    }

    override val root = coordinatorLayout {
        backgroundColor = ctx.m3Color(com.google.android.material.R.attr.colorSurface)
        add(recyclerView, defaultLParams {
            height = matchParent
            width = matchParent
        })
        add(emptyView, defaultLParams {
            width = matchParent
            height = wrapContent
            gravity = Gravity.CENTER
        })
        add(fab, defaultLParams {
            gravity = gravityEndBottom
            margin = dp(16)
            behavior = object : HideViewOnScrollBehavior<FloatingActionButton>(EDGE_BOTTOM) {
                var scrollInOffset = 0f

                @SuppressLint("RestrictedApi")
                override fun layoutDependsOn(
                    parent: CoordinatorLayout,
                    child: FloatingActionButton,
                    dependency: View
                ): Boolean {
                    return dependency is Snackbar.SnackbarLayout
                }

                override fun onDependentViewChanged(
                    parent: CoordinatorLayout,
                    child: FloatingActionButton,
                    dependency: View
                ): Boolean {
                    scrollInOffset = min(0f, dependency.translationY - dependency.height)
                    if (isScrolledIn && dependency.isVisible) {
                        child.animate().cancel()
                        child.translationY = scrollInOffset
                        return true
                    }
                    return false
                }

                override fun onDependentViewRemoved(
                    parent: CoordinatorLayout,
                    child: FloatingActionButton,
                    dependency: View
                ) {
                    if (isScrolledIn) {
                        child.animate().translationY(0f)
                    }
                }
            }.apply {
                addOnScrollStateChangedListener { view, _ ->
                    if (isScrolledIn && scrollInOffset < 0f) {
                        ContextCompat.getMainExecutor(ctx).execute {
                            view.clearAnimation()
                            view.animate().translationY(scrollInOffset)
                        }
                    }
                }
            }
        })
        doOnAttach { updateViewMargin() }
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, windowInsets ->
            updateViewMargin(windowInsets)
            windowInsets
        }
        updateEmptyState()
        updateFAB()
    }
}
