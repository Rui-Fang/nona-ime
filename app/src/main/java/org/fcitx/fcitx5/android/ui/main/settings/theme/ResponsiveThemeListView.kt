/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.content.Context
import android.view.ViewGroup
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import splitties.dimensions.dp
import kotlin.math.max

class ResponsiveThemeListView(context: Context) : RecyclerView(context) {

    var minCardWidth = dp(164)
    var cardSpacing = dp(10)

    private lateinit var grid: GridLayoutManager
    private lateinit var decoration: ThemeListItemDecoration

    init {
        clipToPadding = false
        val hPad = dp(16)
        setPadding(hPad, dp(8), hPad, dp(16))
        itemAnimator = null
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0) return
        val contentWidth = (w - paddingLeft - paddingRight).coerceAtLeast(1)
        val spanCount = max(2, (contentWidth + cardSpacing) / (minCardWidth + cardSpacing))
        if (!this::grid.isInitialized) {
            grid = object : GridLayoutManager(context, spanCount) {
                override fun generateDefaultLayoutParams() =
                    LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            layoutManager = grid
            decoration = ThemeListItemDecoration(spanCount, cardSpacing)
            addItemDecoration(decoration)
        } else if (grid.spanCount != spanCount) {
            grid.spanCount = spanCount
            decoration.spanCount = spanCount
            invalidateItemDecorations()
        }
    }
}
