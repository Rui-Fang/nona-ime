/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.common

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.annotation.CallSuper
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceGroupAdapter
import androidx.preference.PreferenceScreen
import androidx.preference.PreferenceViewHolder
import androidx.recyclerview.widget.RecyclerView
import org.fcitx.fcitx5.android.ui.main.modified.MyPreferenceFragment
import org.fcitx.fcitx5.android.utils.applyM3SegmentedBackground
import org.fcitx.fcitx5.android.utils.applyNavBarInsetsBottomPadding
import org.fcitx.fcitx5.android.utils.m3Color
import org.fcitx.fcitx5.android.utils.m3MediumTypeface
import splitties.dimensions.dp

/**
 * Material 3 Expressive segmented settings preference list:
 * - Tonal canvas (`?attr/colorSurface`) with grouped items in `?attr/colorSurfaceContainerLowest`
 *   (light) / `?attr/colorSurfaceContainerLow` (dark).
 * - 20dp outer corners on group start/end, 4dp inner corners with 2dp vertical separation,
 *   zero cutting horizontal divider lines, zero 1dp borders, theme-aware ripples.
 */
abstract class PaddingPreferenceFragment : MyPreferenceFragment() {

    @CallSuper
    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ) = super.onCreateView(inflater, container, savedInstanceState).apply {
        setDivider(null)
        setDividerHeight(0)
        listView.apply {
            clipToPadding = false
            setBackgroundColor(requireContext().m3Color(com.google.android.material.R.attr.colorSurface))
            setPadding(paddingLeft, dp(4), paddingRight, dp(20))
            applyNavBarInsetsBottomPadding(dp(20))
        }
    }

    @SuppressLint("RestrictedApi")
    override fun onCreateAdapter(preferenceScreen: PreferenceScreen): RecyclerView.Adapter<*> {
        return SegmentedPreferenceAdapter(preferenceScreen)
    }

    @SuppressLint("RestrictedApi")
    private class SegmentedPreferenceAdapter(
        preferenceScreen: PreferenceScreen
    ) : PreferenceGroupAdapter(preferenceScreen) {

        override fun onBindViewHolder(holder: PreferenceViewHolder, position: Int) {
            super.onBindViewHolder(holder, position)
            val ctx = holder.itemView.context
            val item = getItem(position)
            val prev = if (position > 0) getItem(position - 1) else null
            val next = if (position < itemCount - 1) getItem(position + 1) else null

            val lp = holder.itemView.layoutParams as? ViewGroup.MarginLayoutParams
                ?: RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )

            if (item is PreferenceCategory) {
                holder.itemView.background = null
                lp.marginStart = ctx.dp(16)
                lp.marginEnd = ctx.dp(16)
                lp.topMargin = ctx.dp(if (position == 0) 8 else 18)
                lp.bottomMargin = ctx.dp(6)
                holder.itemView.layoutParams = lp
                holder.itemView.setPadding(ctx.dp(12), ctx.dp(2), ctx.dp(12), ctx.dp(2))
                holder.findViewById(androidx.preference.R.id.icon_frame)?.visibility = View.GONE
                (holder.findViewById(android.R.id.title) as? TextView)?.apply {
                    setTextColor(ctx.m3Color(androidx.appcompat.R.attr.colorPrimary))
                    textSize = 13.5f
                    typeface = m3MediumTypeface
                }
            } else {
                val isFirstInGroup = position == 0 || prev is PreferenceCategory
                val isLastInGroup = position == itemCount - 1 || next is PreferenceCategory

                holder.itemView.applyM3SegmentedBackground(isFirstInGroup, isLastInGroup)
                lp.marginStart = ctx.dp(16)
                lp.marginEnd = ctx.dp(16)
                lp.topMargin = if (isFirstInGroup && prev == null) ctx.dp(8) else 0
                lp.bottomMargin = if (isLastInGroup) ctx.dp(6) else ctx.dp(2)
                holder.itemView.layoutParams = lp
                holder.itemView.setPadding(ctx.dp(16), ctx.dp(6), ctx.dp(16), ctx.dp(6))
                holder.itemView.minimumHeight = ctx.dp(58)
            }
        }
    }
}
