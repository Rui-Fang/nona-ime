/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package online.rayf.nonaime.data.theme

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import kotlinx.serialization.Serializable
import online.rayf.nonaime.R
import online.rayf.nonaime.utils.DarkenColorFilter
import online.rayf.nonaime.utils.RectSerializer
import online.rayf.nonaime.utils.alpha
import online.rayf.nonaime.utils.appContext
import java.io.File

sealed class Theme : Parcelable {

    abstract val name: String
    abstract val isDark: Boolean

    abstract val backgroundColor: Int
    abstract val barColor: Int
    abstract val keyboardColor: Int

    abstract val keyBackgroundColor: Int
    abstract val keyTextColor: Int

    //  Color of candidate text
    abstract val candidateTextColor: Int
    abstract val candidateLabelColor: Int
    abstract val candidateCommentColor: Int

    abstract val altKeyBackgroundColor: Int
    abstract val altKeyTextColor: Int

    abstract val accentKeyBackgroundColor: Int
    abstract val accentKeyTextColor: Int

    abstract val keyPressHighlightColor: Int
    abstract val keyShadowColor: Int

    abstract val popupBackgroundColor: Int
    abstract val popupTextColor: Int

    abstract val spaceBarColor: Int
    abstract val dividerColor: Int
    abstract val clipboardEntryColor: Int

    abstract val genericActiveBackgroundColor: Int
    abstract val genericActiveForegroundColor: Int

    open fun backgroundDrawable(keyBorder: Boolean = false): Drawable {
        return ColorDrawable(if (keyBorder) backgroundColor else keyboardColor)
    }

    fun displayName(ctx: Context): String {
        if (this is Custom) return name
        val resId = when (name) {
            "MonetLight" -> R.string.theme_name_monet_light
            "MonetDark" -> R.string.theme_name_monet_dark
            "PenguinLight" -> R.string.theme_name_penguin_light
            "PenguinDark" -> R.string.theme_name_penguin_dark
            "PaperInkLight" -> R.string.theme_name_paper_ink_light
            "CharcoalInkDark" -> R.string.theme_name_charcoal_ink_dark
            "PureWhite" -> R.string.theme_name_pure_white
            "WarmSandLight" -> R.string.theme_name_warm_sand_light
            "EspressoDark" -> R.string.theme_name_espresso_dark
            "CreamLight" -> R.string.theme_name_cream_light
            "Retro9009" -> R.string.theme_name_retro_9009
            "CarbonOrange" -> R.string.theme_name_carbon_orange
            "SageLight" -> R.string.theme_name_sage_light
            "PineDark" -> R.string.theme_name_pine_dark
            "MistBlueLight" -> R.string.theme_name_mist_blue_light
            "TokyoNightDark" -> R.string.theme_name_tokyo_night_dark
            "LavenderLight" -> R.string.theme_name_lavender_light
            "RoseMistLight" -> R.string.theme_name_rose_mist_light
            "RosePineDark" -> R.string.theme_name_rose_pine_dark
            "ObsidianGold" -> R.string.theme_name_obsidian_gold
            "CatppuccinLatte" -> R.string.theme_name_catppuccin_latte
            "CatppuccinMocha" -> R.string.theme_name_catppuccin_mocha
            "DraculaDark" -> R.string.theme_name_dracula_dark
            "SolarizedLight" -> R.string.theme_name_solarized_light
            "SolarizedDark" -> R.string.theme_name_solarized_dark
            "WeChatLight" -> R.string.theme_name_wechat_light
            "WeChatDark" -> R.string.theme_name_wechat_dark
            "IosLight" -> R.string.theme_name_ios_light
            "IosDark" -> R.string.theme_name_ios_dark
            "MaterialLight" -> R.string.theme_name_material_light
            "MaterialDark" -> R.string.theme_name_material_dark
            "PixelLight" -> R.string.theme_name_pixel_light
            "PixelDark" -> R.string.theme_name_pixel_dark
            "NordLight" -> R.string.theme_name_nord_light
            "NordDark" -> R.string.theme_name_nord_dark
            "DeepBlue" -> R.string.theme_name_deep_blue
            "Monokai" -> R.string.theme_name_monokai
            "AMOLEDBlack" -> R.string.theme_name_amoled_black
            "TransparentLight" -> R.string.theme_name_transparent_light
            "TransparentDark" -> R.string.theme_name_transparent_dark
            else -> 0
        }
        return if (resId != 0) ctx.getString(resId) else name
    }

    @Serializable
    @Parcelize
    data class Custom(
        override val name: String,
        override val isDark: Boolean,
        /**
         * absolute paths of cropped and src png files
         */
        val backgroundImage: CustomBackground?,
        override val backgroundColor: Int,
        override val barColor: Int,
        override val keyboardColor: Int,
        override val keyBackgroundColor: Int,
        override val keyTextColor: Int,
        override val candidateTextColor: Int,
        override val candidateLabelColor: Int,
        override val candidateCommentColor: Int,
        override val altKeyBackgroundColor: Int,
        override val altKeyTextColor: Int,
        override val accentKeyBackgroundColor: Int,
        override val accentKeyTextColor: Int,
        override val keyPressHighlightColor: Int,
        override val keyShadowColor: Int,
        override val popupBackgroundColor: Int,
        override val popupTextColor: Int,
        override val spaceBarColor: Int,
        override val dividerColor: Int,
        override val clipboardEntryColor: Int,
        override val genericActiveBackgroundColor: Int,
        override val genericActiveForegroundColor: Int
    ) : Theme() {
        @Parcelize
        @Serializable
        data class CustomBackground(
            val croppedFilePath: String,
            val srcFilePath: String,
            val brightness: Int = 70,
            val cropRect: @Serializable(RectSerializer::class) Rect?,
            val cropRotation: Int = 0
        ) : Parcelable {
            fun toDrawable(): Drawable? {
                val cropped = File(croppedFilePath)
                if (!cropped.exists()) return null
                val cacheKey = "$croppedFilePath:${cropped.lastModified()}"
                val bitmap = fullImageCache.get(cacheKey) ?: run {
                    val decoded = cropped.inputStream().use { BitmapFactory.decodeStream(it) } ?: return null
                    fullImageCache.put(cacheKey, decoded)
                    decoded
                }
                return BitmapDrawable(appContext.resources, bitmap).apply {
                    colorFilter = DarkenColorFilter(100 - brightness)
                }
            }

            fun toThumbnailDrawable(reqWidthPx: Int, reqHeightPx: Int): Drawable? {
                val cropped = File(croppedFilePath)
                if (!cropped.exists()) return null
                val cacheKey = "$croppedFilePath:${cropped.lastModified()}:${reqWidthPx}x$reqHeightPx"
                val bitmap = thumbnailCache.get(cacheKey) ?: run {
                    val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    cropped.inputStream().use { BitmapFactory.decodeStream(it, null, boundsOpts) }
                    var sample = 1
                    val w = boundsOpts.outWidth
                    val h = boundsOpts.outHeight
                    if (w > 0 && h > 0 && reqWidthPx > 0 && reqHeightPx > 0) {
                        while ((w / (sample * 2)) >= reqWidthPx && (h / (sample * 2)) >= reqHeightPx) {
                            sample *= 2
                        }
                    }
                    val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
                    val decoded = cropped.inputStream().use { BitmapFactory.decodeStream(it, null, decodeOpts) }
                        ?: return null
                    thumbnailCache.put(cacheKey, decoded)
                    decoded
                }
                return BitmapDrawable(appContext.resources, bitmap).apply {
                    colorFilter = DarkenColorFilter(100 - brightness)
                }
            }

            companion object {
                private val fullImageCache = android.util.LruCache<String, android.graphics.Bitmap>(2)
                private val thumbnailCache = android.util.LruCache<String, android.graphics.Bitmap>(16)
            }
        }

        override fun backgroundDrawable(keyBorder: Boolean): Drawable {
            return backgroundImage?.toDrawable() ?: super.backgroundDrawable(keyBorder)
        }

    }

    @Parcelize
    data class Builtin(
        override val name: String,
        override val isDark: Boolean,
        override val backgroundColor: Int,
        override val barColor: Int,
        override val keyboardColor: Int,
        override val keyBackgroundColor: Int,
        override val keyTextColor: Int,
        override val candidateTextColor: Int,
        override val candidateLabelColor: Int,
        override val candidateCommentColor: Int,
        override val altKeyBackgroundColor: Int,
        override val altKeyTextColor: Int,
        override val accentKeyBackgroundColor: Int,
        override val accentKeyTextColor: Int,
        override val keyPressHighlightColor: Int,
        override val keyShadowColor: Int,
        override val popupBackgroundColor: Int,
        override val popupTextColor: Int,
        override val spaceBarColor: Int,
        override val dividerColor: Int,
        override val clipboardEntryColor: Int,
        override val genericActiveBackgroundColor: Int,
        override val genericActiveForegroundColor: Int
    ) : Theme() {

        // an alias to use 0xAARRGGBB color literal in code
        // because kotlin compiler treats `0xff000000` as Long, not Int
        constructor(
            name: String,
            isDark: Boolean,
            backgroundColor: Number,
            barColor: Number,
            keyboardColor: Number,
            keyBackgroundColor: Number,
            keyTextColor: Number,
            candidateTextColor: Number,
            candidateLabelColor: Number,
            candidateCommentColor: Number,
            altKeyBackgroundColor: Number,
            altKeyTextColor: Number,
            accentKeyBackgroundColor: Number,
            accentKeyTextColor: Number,
            keyPressHighlightColor: Number,
            keyShadowColor: Number,
            popupBackgroundColor: Number,
            popupTextColor: Number,
            spaceBarColor: Number,
            dividerColor: Number,
            clipboardEntryColor: Number,
            genericActiveBackgroundColor: Number,
            genericActiveForegroundColor: Number
        ) : this(
            name,
            isDark,
            backgroundColor.toInt(),
            barColor.toInt(),
            keyboardColor.toInt(),
            keyBackgroundColor.toInt(),
            keyTextColor.toInt(),
            candidateTextColor.toInt(),
            candidateLabelColor.toInt(),
            candidateCommentColor.toInt(),
            altKeyBackgroundColor.toInt(),
            altKeyTextColor.toInt(),
            accentKeyBackgroundColor.toInt(),
            accentKeyTextColor.toInt(),
            keyPressHighlightColor.toInt(),
            keyShadowColor.toInt(),
            popupBackgroundColor.toInt(),
            popupTextColor.toInt(),
            spaceBarColor.toInt(),
            dividerColor.toInt(),
            clipboardEntryColor.toInt(),
            genericActiveBackgroundColor.toInt(),
            genericActiveForegroundColor.toInt()
        )

        fun deriveCustomNoBackground(name: String) = Custom(
            name,
            isDark,
            null,
            backgroundColor,
            barColor,
            keyboardColor,
            keyBackgroundColor,
            keyTextColor,
            candidateTextColor,
            candidateLabelColor,
            candidateCommentColor,
            altKeyBackgroundColor,
            altKeyTextColor,
            accentKeyBackgroundColor,
            accentKeyTextColor,
            keyPressHighlightColor,
            keyShadowColor,
            popupBackgroundColor,
            popupTextColor,
            spaceBarColor,
            dividerColor,
            clipboardEntryColor,
            genericActiveBackgroundColor,
            genericActiveForegroundColor
        )

        fun deriveCustomBackground(
            name: String,
            croppedBackgroundImage: String,
            originBackgroundImage: String,
            brightness: Int = 70,
            cropBackgroundRect: Rect? = null,
            cropBackgroundRotation: Int = 0
        ) = Custom(
            name,
            isDark,
            Custom.CustomBackground(
                croppedBackgroundImage,
                originBackgroundImage,
                brightness,
                cropBackgroundRect,
                cropBackgroundRotation
            ),
            backgroundColor,
            barColor,
            keyboardColor,
            keyBackgroundColor,
            keyTextColor,
            candidateTextColor,
            candidateLabelColor,
            candidateCommentColor,
            altKeyBackgroundColor,
            altKeyTextColor,
            accentKeyBackgroundColor,
            accentKeyTextColor,
            keyPressHighlightColor,
            keyShadowColor,
            popupBackgroundColor,
            popupTextColor,
            spaceBarColor,
            dividerColor,
            clipboardEntryColor,
            genericActiveBackgroundColor,
            genericActiveForegroundColor
        )
    }

    @Parcelize
    data class Monet(
        override val name: String,
        override val isDark: Boolean,
        override val backgroundColor: Int,
        override val barColor: Int,
        override val keyboardColor: Int,
        override val keyBackgroundColor: Int,
        override val keyTextColor: Int,
        override val candidateTextColor: Int,
        override val candidateLabelColor: Int,
        override val candidateCommentColor: Int,
        override val altKeyBackgroundColor: Int,
        override val altKeyTextColor: Int,
        override val accentKeyBackgroundColor: Int,
        override val accentKeyTextColor: Int,
        override val keyPressHighlightColor: Int,
        override val keyShadowColor: Int,
        override val popupBackgroundColor: Int,
        override val popupTextColor: Int,
        override val spaceBarColor: Int,
        override val dividerColor: Int,
        override val clipboardEntryColor: Int,
        override val genericActiveBackgroundColor: Int,
        override val genericActiveForegroundColor: Int
    ) : Theme() {
        constructor(
            isDark: Boolean,
            surfaceContainer: Int,
            surfaceContainerHigh: Int,
            surfaceBright: Int,
            onSurface: Int,
            primary: Int,
            onPrimary: Int,
            secondaryContainer: Int,
            onSurfaceVariant: Int,
        ) : this(
            name = "Monet" + if (isDark) "Dark" else "Light",
            isDark = isDark,
            backgroundColor = surfaceContainer,
            barColor = surfaceContainerHigh,
            keyboardColor = surfaceContainer,
            keyBackgroundColor = surfaceBright,
            keyTextColor = onSurface,
            candidateTextColor = onSurface,
            candidateLabelColor = onSurface,
            candidateCommentColor = onSurfaceVariant,
            altKeyBackgroundColor = secondaryContainer,
            altKeyTextColor = onSurfaceVariant,
            accentKeyBackgroundColor = primary,
            accentKeyTextColor = onPrimary,
            keyPressHighlightColor = onSurface.alpha(if (isDark) 0.2f else 0.12f),
            keyShadowColor = if (isDark) 0x45000000 else 0x22000000,
            popupBackgroundColor = if (isDark) surfaceBright else 0xFFFFFFFF.toInt(),
            popupTextColor = onSurface,
            spaceBarColor = surfaceBright,
            dividerColor = onSurface.alpha(if (isDark) 0.14f else 0.11f),
            clipboardEntryColor = surfaceBright,
            genericActiveBackgroundColor = primary,
            genericActiveForegroundColor = onPrimary
        )

        @OptIn(ExperimentalStdlibApi::class)
        fun toCustom() = Custom(
            name = name + "#" + this.accentKeyBackgroundColor.toHexString(), // Use primary color as identifier
            isDark = isDark,
            backgroundImage = null,
            backgroundColor = backgroundColor,
            barColor = barColor,
            keyboardColor = keyboardColor,
            keyBackgroundColor = keyBackgroundColor,
            keyTextColor = keyTextColor,
            candidateTextColor = candidateTextColor,
            candidateLabelColor = candidateLabelColor,
            candidateCommentColor = candidateCommentColor,
            altKeyBackgroundColor = altKeyBackgroundColor,
            altKeyTextColor = altKeyTextColor,
            accentKeyBackgroundColor = accentKeyBackgroundColor,
            accentKeyTextColor = accentKeyTextColor,
            keyPressHighlightColor = keyPressHighlightColor,
            keyShadowColor = keyShadowColor,
            popupBackgroundColor = popupBackgroundColor,
            popupTextColor = popupTextColor,
            spaceBarColor = spaceBarColor,
            dividerColor = dividerColor,
            clipboardEntryColor = clipboardEntryColor,
            genericActiveBackgroundColor = genericActiveBackgroundColor,
            genericActiveForegroundColor = genericActiveForegroundColor
        )
    }
}
