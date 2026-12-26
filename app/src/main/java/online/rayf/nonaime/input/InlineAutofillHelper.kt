package online.rayf.nonaime.input

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.util.TypedValue
import android.view.View
import android.view.inputmethod.InlineSuggestion
import android.view.inputmethod.InlineSuggestionsRequest
import android.view.inputmethod.InlineSuggestionsResponse
import android.widget.inline.InlinePresentationSpec
import androidx.annotation.RequiresApi
import online.rayf.nonaime.R
import online.rayf.nonaime.data.theme.Theme
import online.rayf.nonaime.utils.dp
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure-platform Android 11+ (API 30+) Inline Autofill helper.
 * Builds a standards-compliant `androidx.autofill.inline.ui.version:v1` style bundle
 * with zero external Maven dependencies so Bitwarden, 1Password, KeePassDX, Google Password
 * Manager, and Android SMS OTP chips render cleanly inside the Nona IME top bar.
 */
@RequiresApi(Build.VERSION_CODES.R)
object InlineAutofillHelper {

    private const val EXTRA_INLINE_CONTENT_VERSIONS = "androidx.autofill.inline.ui.version:key"
    private const val INLINE_UI_VERSION_1 = "androidx.autofill.inline.ui.version:v1"

    private const val KEY_STYLE_V1 = "style_v1"
    private const val KEY_VIEW_STYLE = "view_style"
    private const val KEY_TEXT_VIEW_STYLE = "text_view_style"
    private const val KEY_IMAGE_VIEW_STYLE = "image_view_style"
    private const val KEY_BACKGROUND = "background"
    private const val KEY_BACKGROUND_COLOR = "background_color"
    private const val KEY_PADDING = "padding"
    private const val KEY_LAYOUT_MARGIN = "layout_margin"
    private const val KEY_TEXT_COLOR = "text_color"
    private const val KEY_TEXT_SIZE = "text_size"
    private const val KEY_TEXT_SIZE_UNIT = "text_size_unit"
    private const val KEY_IMAGE_TINT_LIST = "image_tint_list"
    private const val KEY_IMAGE_MAX_WIDTH = "image_max_width"
    private const val KEY_IMAGE_MAX_HEIGHT = "image_max_height"

    private const val KEY_CHIP_STYLE = "chip_style"
    private const val KEY_TITLE_STYLE = "title_style"
    private const val KEY_SUBTITLE_STYLE = "subtitle_style"
    private const val KEY_START_ICON_STYLE = "start_icon_style"
    private const val KEY_END_ICON_STYLE = "end_icon_style"
    private const val KEY_SINGLE_ICON_CHIP_STYLE = "single_icon_chip_style"
    private const val KEY_SINGLE_ICON_CHIP_ICON_STYLE = "single_icon_chip_icon_style"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { command ->
        if (Looper.myLooper() == Looper.getMainLooper()) {
            command.run()
        } else {
            mainHandler.post(command)
        }
    }
    private val inflateGeneration = AtomicLong(0L)

    fun cancelPendingInflations() {
        inflateGeneration.incrementAndGet()
    }

    fun createRequest(context: Context, theme: Theme): InlineSuggestionsRequest {
        val minW = context.dp(52)
        val maxW = context.dp(240)
        val minH = context.dp(32)
        val maxH = context.dp(38)

        val chipFillColor = if (theme.clipboardEntryColor == theme.barColor) {
            theme.altKeyBackgroundColor
        } else {
            theme.clipboardEntryColor
        }
        val chipIcon = Icon.createWithResource(context, R.drawable.bg_inline_suggestion_chip).apply {
            setTint(chipFillColor)
        }
        val padH = context.dp(10)
        val padV = context.dp(4)
        val marginH = context.dp(3)

        val chipStyle = Bundle().apply {
            putBoolean(KEY_VIEW_STYLE, true)
            putParcelable(KEY_BACKGROUND, chipIcon)
            putInt(KEY_BACKGROUND_COLOR, chipFillColor)
            putIntArray(KEY_PADDING, intArrayOf(padH, padV, padH, padV))
            putIntArray(KEY_LAYOUT_MARGIN, intArrayOf(marginH, 0, marginH, 0))
        }
        val singleIconChipStyle = Bundle().apply {
            putBoolean(KEY_VIEW_STYLE, true)
            putParcelable(KEY_BACKGROUND, chipIcon)
            putInt(KEY_BACKGROUND_COLOR, chipFillColor)
            putIntArray(KEY_PADDING, intArrayOf(context.dp(8), padV, context.dp(8), padV))
            putIntArray(KEY_LAYOUT_MARGIN, intArrayOf(marginH, 0, marginH, 0))
        }
        val titleStyle = Bundle().apply {
            putBoolean(KEY_VIEW_STYLE, true)
            putBoolean(KEY_TEXT_VIEW_STYLE, true)
            putInt(KEY_TEXT_COLOR, theme.keyTextColor)
            putFloat(KEY_TEXT_SIZE, 13f)
            putInt(KEY_TEXT_SIZE_UNIT, TypedValue.COMPLEX_UNIT_SP)
        }
        val subtitleStyle = Bundle().apply {
            putBoolean(KEY_VIEW_STYLE, true)
            putBoolean(KEY_TEXT_VIEW_STYLE, true)
            putInt(KEY_TEXT_COLOR, theme.altKeyTextColor)
            putFloat(KEY_TEXT_SIZE, 11.5f)
            putInt(KEY_TEXT_SIZE_UNIT, TypedValue.COMPLEX_UNIT_SP)
        }
        val iconSize = context.dp(18)
        val iconStyle = Bundle().apply {
            putBoolean(KEY_VIEW_STYLE, true)
            putBoolean(KEY_IMAGE_VIEW_STYLE, true)
            putParcelable(KEY_IMAGE_TINT_LIST, ColorStateList.valueOf(theme.altKeyTextColor))
            putInt(KEY_IMAGE_MAX_WIDTH, iconSize)
            putInt(KEY_IMAGE_MAX_HEIGHT, iconSize)
        }

        val v1Style = Bundle().apply {
            putBoolean(KEY_STYLE_V1, true)
            putBundle(KEY_CHIP_STYLE, chipStyle)
            putBundle(KEY_SINGLE_ICON_CHIP_STYLE, singleIconChipStyle)
            putBundle(KEY_TITLE_STYLE, titleStyle)
            putBundle(KEY_SUBTITLE_STYLE, subtitleStyle)
            putBundle(KEY_START_ICON_STYLE, iconStyle)
            putBundle(KEY_END_ICON_STYLE, iconStyle)
            putBundle(KEY_SINGLE_ICON_CHIP_ICON_STYLE, iconStyle)
        }

        val stylesBundle = Bundle().apply {
            putStringArrayList(EXTRA_INLINE_CONTENT_VERSIONS, arrayListOf(INLINE_UI_VERSION_1))
            putBundle(INLINE_UI_VERSION_1, v1Style)
        }

        val spec = InlinePresentationSpec.Builder(Size(minW, minH), Size(maxW, maxH))
            .setStyle(stylesBundle)
            .build()

        return InlineSuggestionsRequest.Builder(listOf(spec))
            .setMaxSuggestionCount(6)
            .build()
    }

    fun inflateResponse(
        context: Context,
        response: InlineSuggestionsResponse,
        onReady: (List<View>) -> Unit
    ): Boolean {
        val gen = inflateGeneration.incrementAndGet()
        val suggestions: List<InlineSuggestion> = response.inlineSuggestions
        if (suggestions.isEmpty()) {
            onReady(emptyList())
            return true
        }
        val total = suggestions.size
        val slots = arrayOfNulls<View>(total)
        val remaining = AtomicInteger(total)
        val defaultSize = Size(
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            context.dp(36)
        )

        suggestions.forEachIndexed { idx, suggestion ->
            runCatching {
                suggestion.inflate(context, defaultSize, mainExecutor) { contentView ->
                    if (inflateGeneration.get() != gen) return@inflate
                    slots[idx] = contentView
                    if (remaining.decrementAndGet() == 0) {
                        val ready = ArrayList<View>(total)
                        for (v in slots) {
                            if (v != null) ready.add(v)
                        }
                        onReady(ready)
                    }
                }
            }.onFailure {
                if (inflateGeneration.get() == gen && remaining.decrementAndGet() == 0) {
                    val ready = ArrayList<View>(total)
                    for (v in slots) {
                        if (v != null) ready.add(v)
                    }
                    onReady(ready)
                }
            }
        }
        return true
    }
}
