/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.ui.main.settings.theme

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
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.viewpager2.adapter.FragmentStateAdapter
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.tabs.TabLayout
import com.google.android.material.tabs.TabLayoutMediator
import kotlinx.coroutines.launch
import online.rayf.nonaime.R
import online.rayf.nonaime.data.prefs.NonaPrefs
import online.rayf.nonaime.data.theme.Theme
import online.rayf.nonaime.data.theme.ThemeManager
import online.rayf.nonaime.utils.alpha
import online.rayf.nonaime.utils.dp
import online.rayf.nonaime.utils.m3Color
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
    private var lastObservedActiveName: String = ThemeManager.activeTheme.name
    private var currentPreviewScale: Float = 0.70f

    private val onThemeChangeListener = ThemeManager.OnThemeChangeListener { active ->
        lifecycleScope.launch {
            if (!isAdded) return@launch
            val activeChanged = active.name != lastObservedActiveName
            lastObservedActiveName = active.name
            val latest = if (activeChanged) {
                active
            } else {
                ThemeManager.getTheme(previewedTheme.name) ?: active
            }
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
    ): View {
        val ctx = requireContext()
        val surfaceColor = ctx.m3Color(com.google.android.material.R.attr.colorSurface)
        val primaryColor = ctx.m3Color(androidx.appcompat.R.attr.colorPrimary)
        val secondaryContainer = ctx.m3Color(com.google.android.material.R.attr.colorSecondaryContainer)
        val onSecondaryContainer = ctx.m3Color(com.google.android.material.R.attr.colorOnSecondaryContainer)
        val onSurface = ctx.m3Color(com.google.android.material.R.attr.colorOnSurface)
        val onSurfaceVariant = ctx.m3Color(com.google.android.material.R.attr.colorOnSurfaceVariant)
        val outlineVariant = ctx.m3Color(com.google.android.material.R.attr.colorOutlineVariant)

        previewedTheme = ThemeManager.activeTheme
        previewUi = KeyboardPreviewUi(ctx, previewedTheme, includeNavbarPadding = false)
        ThemeManager.addOnChangedListener(onThemeChangeListener)

        val cornerPx = ctx.dp(16f)
        previewUi.root.apply {
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    val r = (cornerPx / currentPreviewScale).coerceAtLeast(cornerPx)
                    outline.setRoundRect(0, 0, view.width, view.height, r)
                }
            }
            elevation = ctx.dp(2f)
        }

        previewHost = object : FrameLayout(ctx) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val availW = MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(1)
                val iw = previewUi.intrinsicWidth.takeIf { it > 0 }
                    ?: resources.displayMetrics.widthPixels.coerceAtLeast(1)
                val ih = previewUi.intrinsicHeight.takeIf { it > 0 } ?: ctx.dp(280)
                val maxH = (resources.displayMetrics.heightPixels * 0.25f)
                    .roundToInt()
                    .coerceAtLeast(ctx.dp(170))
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
                previewUi.root.layout(0, 0, previewUi.root.measuredWidth, previewUi.root.measuredHeight)
                previewUi.root.invalidateOutline()
            }
        }.apply {
            clipChildren = false
            clipToPadding = false
            addView(previewUi.root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        val mediumTypeface = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Typeface.create(Typeface.DEFAULT, 500, false)
        } else {
            Typeface.DEFAULT_BOLD
        }

        previewTitleView = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(onSurface)
            typeface = mediumTypeface
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        previewBadgeView = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = mediumTypeface
            setTextColor(onSecondaryContainer)
            setPadding(ctx.dp(8), ctx.dp(2), ctx.dp(8), ctx.dp(2))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = ctx.dp(6f)
                setColor(secondaryContainer)
            }
        }

        val titleRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(ctx.dp(16), ctx.dp(8), ctx.dp(16), ctx.dp(4))
            addView(previewTitleView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(previewBadgeView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = ctx.dp(8)
            })
        }

        tabLayout = TabLayout(ctx).apply {
            setBackgroundColor(surfaceColor)
            tabMode = TabLayout.MODE_FIXED
            tabGravity = TabLayout.GRAVITY_FILL
            isTabIndicatorFullWidth = false
            setSelectedTabIndicatorColor(primaryColor)
            setTabTextColors(onSurfaceVariant, primaryColor)
            tabRippleColor = ColorStateList.valueOf(primaryColor.alpha(0.10f))
        }

        viewPager = ViewPager2(ctx).apply {
            id = R.id.theme_view_pager
            setBackgroundColor(surfaceColor)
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

        val headerSection = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(surfaceColor)
            addView(previewHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = ctx.dp(16)
                rightMargin = ctx.dp(16)
                topMargin = ctx.dp(6)
                bottomMargin = ctx.dp(2)
            })
            addView(titleRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(tabLayout, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(
                View(ctx).apply { setBackgroundColor(outlineVariant.alpha(0.45f)) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dp(1))
            )
        }

        applyPreviewTheme(previewedTheme)

        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(surfaceColor)
            addView(headerSection, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(viewPager, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
    }

    override fun onStop() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !NonaPrefs.isRestoringAndExiting) {
            NonaPrefs.getInstance().syncToDeviceProtectedStorage(requireContext().applicationContext)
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
