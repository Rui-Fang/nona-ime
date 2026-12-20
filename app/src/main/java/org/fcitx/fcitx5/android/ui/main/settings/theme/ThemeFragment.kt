/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.content.res.ColorStateList
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.Keep
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.viewpager2.adapter.FragmentStateAdapter
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.tabs.TabLayout
import com.google.android.material.tabs.TabLayoutMediator
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.utils.alpha
import org.fcitx.fcitx5.android.utils.m3Color
import splitties.dimensions.dp
import splitties.views.backgroundColor
import splitties.views.dsl.core.add
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.wrapContent
import kotlin.math.min
import kotlin.math.roundToInt

class ThemeFragment : Fragment() {

    private lateinit var previewUi: KeyboardPreviewUi
    private lateinit var previewHost: FrameLayout
    private lateinit var previewTitleView: TextView
    private lateinit var previewBadgeView: TextView
    private lateinit var tabLayout: TabLayout
    private lateinit var viewPager: ViewPager2
    private var tabMediator: TabLayoutMediator? = null

    private var previewedTheme: Theme = ThemeManager.activeTheme
    private var currentPreviewScale: Float = 0.70f

    @Keep
    private val onThemeChangeListener = ThemeManager.OnThemeChangeListener { active ->
        lifecycleScope.launch {
            if (!isAdded) return@launch
            val latest = ThemeManager.getTheme(previewedTheme.name) ?: active
            applyPreviewTheme(latest)
        }
    }

    fun previewTheme(theme: Theme) {
        previewedTheme = theme
        if (this::previewUi.isInitialized && isAdded) {
            applyPreviewTheme(theme)
        }
    }

    private fun applyPreviewTheme(theme: Theme) {
        val ctx = context ?: return
        previewedTheme = theme
        previewUi.setTheme(theme)
        previewUi.recalculateSize()
        previewHost.requestLayout()
        previewUi.root.invalidateOutline()
        previewTitleView.text = theme.displayName(ctx)
        previewBadgeView.text = when {
            theme is Theme.Monet -> ctx.getString(R.string.theme_badge_dynamic)
            theme.isDark -> ctx.getString(R.string.theme_badge_dark)
            else -> ctx.getString(R.string.theme_badge_light)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = with(requireContext()) {
        val surfaceColor = m3Color(com.google.android.material.R.attr.colorSurface)
        val primaryColor = m3Color(androidx.appcompat.R.attr.colorPrimary)
        val secondaryContainer = m3Color(com.google.android.material.R.attr.colorSecondaryContainer)
        val onSecondaryContainer = m3Color(com.google.android.material.R.attr.colorOnSecondaryContainer)
        val onSurface = m3Color(com.google.android.material.R.attr.colorOnSurface)
        val onSurfaceVariant = m3Color(com.google.android.material.R.attr.colorOnSurfaceVariant)
        val outlineVariant = m3Color(com.google.android.material.R.attr.colorOutlineVariant)

        previewedTheme = ThemeManager.activeTheme
        previewUi = KeyboardPreviewUi(this, previewedTheme, includeNavbarPadding = false)
        ThemeManager.addOnChangedListener(onThemeChangeListener)

        val cornerPx = dp(16f)
        previewUi.root.apply {
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    val r = (cornerPx / currentPreviewScale).coerceAtLeast(cornerPx)
                    outline.setRoundRect(0, 0, view.width, view.height, r)
                }
            }
            elevation = dp(2f)
        }

        previewHost = object : FrameLayout(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val availW = MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(1)
                val iw = previewUi.intrinsicWidth.takeIf { it > 0 }
                    ?: resources.displayMetrics.widthPixels.coerceAtLeast(1)
                val ih = previewUi.intrinsicHeight.takeIf { it > 0 } ?: dp(280)
                val maxH = (resources.displayMetrics.heightPixels * 0.25f)
                    .roundToInt()
                    .coerceAtLeast(dp(170))
                val scale = min(0.76f, min(availW.toFloat() / iw, maxH.toFloat() / ih))
                    .coerceAtLeast(0.42f)
                currentPreviewScale = scale
                val scaledW = (iw * scale).roundToInt()
                val scaledH = (ih * scale).roundToInt()
                previewUi.root.measure(
                    MeasureSpec.makeMeasureSpec(iw, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(ih, MeasureSpec.EXACTLY)
                )
                previewUi.root.pivotX = 0f
                previewUi.root.pivotY = 0f
                previewUi.root.scaleX = scale
                previewUi.root.scaleY = scale
                previewUi.root.translationX = (availW - scaledW) / 2f
                previewUi.root.translationY = 0f
                setMeasuredDimension(availW, scaledH)
            }

            override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
                previewUi.root.layout(
                    0,
                    0,
                    previewUi.root.measuredWidth,
                    previewUi.root.measuredHeight
                )
                previewUi.root.invalidateOutline()
            }
        }.apply {
            clipChildren = false
            clipToPadding = false
            add(previewUi.root, lParams(wrapContent, wrapContent))
        }

        val mediumTypeface = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Typeface.create(Typeface.DEFAULT, 500, false)
        } else {
            Typeface.DEFAULT_BOLD
        }

        previewTitleView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(onSurface)
            typeface = mediumTypeface
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        previewBadgeView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = mediumTypeface
            setTextColor(onSecondaryContainer)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(6f)
                setColor(secondaryContainer)
            }
        }

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(8), dp(16), dp(4))
            addView(previewTitleView, LinearLayout.LayoutParams(wrapContent, wrapContent))
            addView(previewBadgeView, LinearLayout.LayoutParams(wrapContent, wrapContent).apply {
                marginStart = dp(8)
            })
        }

        tabLayout = TabLayout(this).apply {
            backgroundColor = surfaceColor
            tabMode = TabLayout.MODE_FIXED
            tabGravity = TabLayout.GRAVITY_FILL
            isTabIndicatorFullWidth = false
            setSelectedTabIndicatorColor(primaryColor)
            setTabTextColors(onSurfaceVariant, primaryColor)
            tabRippleColor = ColorStateList.valueOf(primaryColor.alpha(0.10f))
        }

        viewPager = ViewPager2(this).apply {
            backgroundColor = surfaceColor
            adapter = object : FragmentStateAdapter(this@ThemeFragment) {
                override fun getItemCount() = 2
                override fun createFragment(position: Int): Fragment = when (position) {
                    0 -> ThemeListFragment()
                    else -> ThemeSettingsFragment()
                }
            }
        }

        tabMediator = TabLayoutMediator(tabLayout, viewPager) { tab, position ->
            tab.setText(if (position == 0) R.string.theme else R.string.configure)
        }.also { it.attach() }

        val headerSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            backgroundColor = surfaceColor
            addView(previewHost, LinearLayout.LayoutParams(matchParent, wrapContent).apply {
                leftMargin = dp(16)
                rightMargin = dp(16)
                topMargin = dp(6)
                bottomMargin = dp(2)
            })
            addView(titleRow, LinearLayout.LayoutParams(matchParent, wrapContent))
            addView(tabLayout, LinearLayout.LayoutParams(matchParent, wrapContent))
            addView(
                View(this@with).apply { backgroundColor = outlineVariant.alpha(0.45f) },
                LinearLayout.LayoutParams(matchParent, dp(1))
            )
        }

        applyPreviewTheme(previewedTheme)

        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            backgroundColor = surfaceColor
            addView(headerSection, LinearLayout.LayoutParams(matchParent, wrapContent))
            addView(viewPager, LinearLayout.LayoutParams(matchParent, 0, 1f))
        }
    }

    override fun onStop() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            ThemeManager.syncToDeviceEncryptedStorage()
        }
        super.onStop()
    }

    override fun onDestroyView() {
        tabMediator?.detach()
        tabMediator = null
        ThemeManager.removeOnChangedListener(onThemeChangeListener)
        super.onDestroyView()
    }
}
