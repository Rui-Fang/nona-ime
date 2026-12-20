/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.graphics.Rect
import android.view.View
import androidx.recyclerview.widget.RecyclerView

class ThemeListItemDecoration(
    var spanCount: Int,
    private val spacingPx: Int
) : RecyclerView.ItemDecoration() {

    override fun getItemOffsets(
        outRect: Rect,
        view: View,
        parent: RecyclerView,
        state: RecyclerView.State
    ) {
        val position = parent.getChildAdapterPosition(view)
        if (position == RecyclerView.NO_POSITION || spanCount <= 0) return
        val column = position % spanCount
        val left = column * spacingPx / spanCount
        val right = spacingPx - (column + 1) * spacingPx / spanCount
        val top = if (position < spanCount) 0 else spacingPx
        if (parent.layoutDirection == View.LAYOUT_DIRECTION_RTL) {
            outRect.set(right, top, left, 0)
        } else {
            outRect.set(left, top, right, 0)
        }
    }
}
