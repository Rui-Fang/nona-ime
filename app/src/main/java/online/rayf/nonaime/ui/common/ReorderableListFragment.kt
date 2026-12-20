/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Nona IME Contributors
 */
package online.rayf.nonaime.ui.common

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.floatingactionbutton.FloatingActionButton
import online.rayf.nonaime.R
import online.rayf.nonaime.data.prefs.NonaPrefs
import online.rayf.nonaime.utils.applyM3SegmentedBackground
import online.rayf.nonaime.utils.dp
import online.rayf.nonaime.utils.m3BorderlessRipple
import online.rayf.nonaime.utils.m3Color
import online.rayf.nonaime.utils.m3MediumTypeface
import java.util.Collections

/**
 * Clean native Material 3 drag-reorderable list fragment with per-row delete/edit and FAB add.
 * Replaces legacy `BaseDynamicListUi` + `DynamicList*` + `splitties`.
 */
abstract class ReorderableListFragment<T> : Fragment() {

    protected val entries: MutableList<T> = mutableListOf()
    protected lateinit var rootContainer: FrameLayout
        private set
    private lateinit var recyclerView: RecyclerView
    private lateinit var emptyView: TextView
    private lateinit var fab: FloatingActionButton
    private lateinit var itemTouchHelper: ItemTouchHelper
    private val adapter = ListAdapter()

    protected abstract fun loadInitialEntries(): List<T>
    protected abstract fun persistEntries(items: List<T>)
    protected abstract fun itemLabel(item: T): String

    @DrawableRes
    protected open fun itemIconRes(item: T): Int = 0
    protected open fun canAddMore(): Boolean = true
    protected open fun onAddClick() {}
    protected open fun onItemClick(index: Int, item: T) {}
    protected open fun emptyHint(): String = ""

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val ctx = requireContext()
        entries.clear()
        entries.addAll(loadInitialEntries())

        rootContainer = FrameLayout(ctx).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val baseBottom = ctx.dp(88)
        recyclerView = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx)
            adapter = this@ReorderableListFragment.adapter
            clipToPadding = false
            setPadding(0, ctx.dp(12), 0, baseBottom)
        }
        emptyView = TextView(ctx).apply {
            text = emptyHint()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(ctx.m3Color(com.google.android.material.R.attr.colorOnSurfaceVariant))
            gravity = Gravity.CENTER
            setPadding(ctx.dp(32), ctx.dp(32), ctx.dp(32), ctx.dp(32))
            isVisible = entries.isEmpty() && emptyHint().isNotEmpty()
        }
        fab = FloatingActionButton(ctx).apply {
            setImageResource(R.drawable.ic_baseline_plus_24)
            setOnClickListener { onAddClick() }
        }

        rootContainer.addView(
            recyclerView,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        rootContainer.addView(
            emptyView,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        rootContainer.addView(
            fab,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM or Gravity.END
                marginEnd = ctx.dp(20)
                bottomMargin = ctx.dp(20)
            }
        )

        val touchCallback = object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN,
            0
        ) {
            override fun isLongPressDragEnabled(): Boolean = true

            override fun onMove(
                rv: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                Collections.swap(entries, from, to)
                adapter.notifyItemMoved(from, to)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}

            override fun clearView(rv: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(rv, viewHolder)
                persistEntries(entries.toList())
                adapter.notifyDataSetChanged()
            }
        }
        itemTouchHelper = ItemTouchHelper(touchCallback).also { it.attachToRecyclerView(recyclerView) }

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { _, insets ->
            val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            recyclerView.updatePadding(bottom = baseBottom + navBottom)
            val lp = fab.layoutParams as FrameLayout.LayoutParams
            lp.bottomMargin = ctx.dp(20) + navBottom
            fab.layoutParams = lp
            insets
        }

        updateUiChrome()
        return rootContainer
    }

    override fun onStop() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            NonaPrefs.getInstance().syncToDeviceProtectedStorage(requireContext().applicationContext)
        }
        super.onStop()
    }

    protected fun replaceEntries(newItems: List<T>) {
        entries.clear()
        entries.addAll(newItems)
        persistEntries(entries.toList())
        adapter.notifyDataSetChanged()
        updateUiChrome()
    }

    protected fun addEntry(item: T) {
        entries.add(item)
        persistEntries(entries.toList())
        adapter.notifyDataSetChanged()
        updateUiChrome()
    }

    protected fun updateEntry(index: Int, item: T) {
        if (index !in entries.indices) return
        entries[index] = item
        persistEntries(entries.toList())
        adapter.notifyItemChanged(index)
        updateUiChrome()
    }

    protected fun removeEntryAt(index: Int) {
        if (index !in entries.indices) return
        entries.removeAt(index)
        persistEntries(entries.toList())
        adapter.notifyDataSetChanged()
        updateUiChrome()
    }

    private fun updateUiChrome() {
        emptyView.isVisible = entries.isEmpty() && emptyHint().isNotEmpty()
        fab.isVisible = canAddMore()
    }

    private inner class ListAdapter : RecyclerView.Adapter<RowVH>() {
        override fun getItemCount(): Int = entries.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowVH =
            RowVH(parent.context)

        @SuppressLint("ClickableViewAccessibility")
        override fun onBindViewHolder(holder: RowVH, position: Int) {
            val item = entries[position]
            val isFirst = position == 0
            val isLast = position == entries.lastIndex
            val lp = holder.root.layoutParams as RecyclerView.LayoutParams
            lp.topMargin = if (isFirst) 0 else holder.root.dp(2)
            holder.root.layoutParams = lp
            holder.root.applyM3SegmentedBackground(isFirst, isLast)

            val iconRes = itemIconRes(item)
            if (iconRes != 0) {
                holder.iconView.setImageResource(iconRes)
                holder.iconView.isVisible = true
            } else {
                holder.iconView.isVisible = false
            }
            holder.labelView.text = itemLabel(item)
            holder.root.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos in entries.indices) onItemClick(pos, entries[pos])
            }
            holder.deleteBtn.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos in entries.indices) removeEntryAt(pos)
            }
            holder.dragHandle.setOnTouchListener { _, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                    itemTouchHelper.startDrag(holder)
                }
                false
            }
        }
    }

    private class RowVH(ctx: android.content.Context) : RecyclerView.ViewHolder(
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ctx.dp(56)
            setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(8), ctx.dp(8))
            layoutParams = RecyclerView.LayoutParams(
                RecyclerView.LayoutParams.MATCH_PARENT,
                RecyclerView.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = ctx.dp(16)
                marginEnd = ctx.dp(16)
            }
        }
    ) {
        val root = itemView as LinearLayout
        private val iconTint = ColorStateList.valueOf(
            ctx.m3Color(com.google.android.material.R.attr.colorOnSurfaceVariant)
        )

        val dragHandle = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_baseline_drag_handle_24)
            imageTintList = iconTint
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(ctx.dp(6), ctx.dp(6), ctx.dp(6), ctx.dp(6))
        }
        val iconView = ImageView(ctx).apply {
            imageTintList = iconTint
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            isVisible = false
        }
        val labelView = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            setTextColor(ctx.m3Color(com.google.android.material.R.attr.colorOnSurface))
            typeface = m3MediumTypeface
        }
        val deleteBtn = ImageButton(ctx).apply {
            setImageResource(R.drawable.ic_baseline_delete_24)
            imageTintList = iconTint
            background = ctx.m3BorderlessRipple(20f)
            contentDescription = ctx.getString(R.string.delete)
        }

        init {
            root.addView(dragHandle, LinearLayout.LayoutParams(ctx.dp(36), ctx.dp(36)))
            root.addView(iconView, LinearLayout.LayoutParams(ctx.dp(22), ctx.dp(22)).apply {
                marginStart = ctx.dp(6)
                marginEnd = ctx.dp(10)
            })
            root.addView(labelView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = ctx.dp(6)
            })
            root.addView(deleteBtn, LinearLayout.LayoutParams(ctx.dp(40), ctx.dp(40)))
        }
    }
}
