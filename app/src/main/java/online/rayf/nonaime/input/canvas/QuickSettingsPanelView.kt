package online.rayf.nonaime.input.canvas

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import online.rayf.nonaime.R
import online.rayf.nonaime.data.InputFeedbacks
import online.rayf.nonaime.data.prefs.NonaPrefs
import online.rayf.nonaime.data.theme.Theme
import online.rayf.nonaime.data.theme.ThemeManager
import online.rayf.nonaime.engine.OpenCcModeOption
import online.rayf.nonaime.input.keyboard.ChineseLayoutMode
import online.rayf.nonaime.utils.dp

/**
 * Clean 5 columns x 3 rows quick-settings grid with uniform rounded-rect tiles
 * (no circular icon backgrounds, matching user's visual specification).
 */
class QuickSettingsPanelView(context: Context) : LinearLayout(context) {

    enum class ActionId {
        CYCLE_LAYOUT,
        CYCLE_OPENCC,
        VOICE,
        CLIPBOARD,
        TEXT_EDIT,
        THEMES,
        EXTERNAL_DICTS,
        USER_DICT,
        TOGGLE_PREDICTION,
        TOGGLE_BORDER,
        TOGGLE_T9_MIXED,
        TOOLBAR_SETTINGS,
        EMOJI,
        SWITCH_IME,
        MORE_SETTINGS
    }

    interface Listener {
        fun onQuickAction(action: ActionId)
    }

    var listener: Listener? = null

    private data class TileSpec(
        val id: ActionId,
        val iconRes: Int,
        val label: String,
        val active: Boolean = false
    )

    private var theme: Theme = ThemeManager.activeTheme

    init {
        orientation = VERTICAL
        isClickable = true
        setPadding(dp(6), dp(6), dp(6), dp(6))
    }

    fun applyThemeAndRefresh(t: Theme) {
        theme = t
        val borderOn = ThemeManager.prefs.keyBorder.getValue()
        if (t is Theme.Custom) {
            background = null
        } else {
            setBackgroundColor(if (borderOn) t.backgroundColor else t.keyboardColor)
        }
        rebuildGrid()
    }

    fun rebuildGrid() {
        removeAllViews()
        val prefs = NonaPrefs.getInstance()
        val shuangpinEnabled = prefs.engine.enableShuangpin.getValue()
        val rawLayoutMode = prefs.keyboard.chineseLayoutMode.getValue()
        val layoutMode = if (!shuangpinEnabled && rawLayoutMode == ChineseLayoutMode.Shuangpin) {
            ChineseLayoutMode.T9
        } else {
            rawLayoutMode
        }
        val layoutLabel = when (layoutMode) {
            ChineseLayoutMode.T9 -> "九键"
            ChineseLayoutMode.Qwerty -> "26键"
            ChineseLayoutMode.Shuangpin -> "双拼"
        }
        val occMode = prefs.engine.resolveOpenCcMode()
        val occLabel = when (occMode) {
            OpenCcModeOption.Off -> "简体"
            OpenCcModeOption.S2T -> "繁体"
            OpenCcModeOption.S2TW -> "台繁"
            OpenCcModeOption.S2TWP -> "台词"
            OpenCcModeOption.S2HK -> "港繁"
            OpenCcModeOption.T2S -> "繁转简"
        }
        val predOn = prefs.engine.enablePrediction.getValue()
        val borderOn = ThemeManager.prefs.keyBorder.getValue()
        val mixedOn = prefs.engine.enableT9MixedEnglish.getValue()

        val tiles = listOf(
            TileSpec(ActionId.CYCLE_LAYOUT, R.drawable.ic_baseline_keyboard_24, layoutLabel, false),
            TileSpec(
                ActionId.CYCLE_OPENCC,
                if (occMode.isTraditional) R.drawable.ic_fcitx_status_chttrans_trad else R.drawable.ic_fcitx_status_chttrans_simp,
                occLabel,
                occMode.isTraditional
            ),
            TileSpec(ActionId.VOICE, R.drawable.ic_baseline_keyboard_voice_24, "语音输入"),
            TileSpec(ActionId.CLIPBOARD, R.drawable.ic_clipboard, "剪贴板"),
            TileSpec(ActionId.TEXT_EDIT, R.drawable.ic_cursor_move, "文本编辑"),
            TileSpec(ActionId.THEMES, R.drawable.ic_baseline_palette_24, "主题外观"),
            TileSpec(ActionId.EXTERNAL_DICTS, R.drawable.ic_baseline_library_books_24, "外挂词库"),
            TileSpec(ActionId.USER_DICT, R.drawable.ic_baseline_list_alt_24, "个人词库"),
            TileSpec(ActionId.TOGGLE_PREDICTION, R.drawable.ic_baseline_auto_awesome_24, "下词联想", predOn),
            TileSpec(ActionId.TOGGLE_BORDER, R.drawable.ic_baseline_dashboard_24, "按键边框", borderOn),
            TileSpec(ActionId.TOGGLE_T9_MIXED, R.drawable.ic_baseline_spellcheck_24, "中英混输", mixedOn),
            TileSpec(ActionId.TOOLBAR_SETTINGS, R.drawable.ic_baseline_tune_24, "工具栏"),
            TileSpec(ActionId.EMOJI, R.drawable.ic_baseline_tag_faces_24, "符号表情"),
            TileSpec(ActionId.SWITCH_IME, R.drawable.ic_baseline_language_24, "切换输入法"),
            TileSpec(ActionId.MORE_SETTINGS, R.drawable.ic_baseline_settings_24, "更多设置")
        )

        for (r in 0 until 3) {
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER
            }
            for (c in 0 until 5) {
                val spec = tiles[r * 5 + c]
                val tile = LinearLayout(context).apply {
                    orientation = VERTICAL
                    gravity = Gravity.CENTER
                    setPadding(dp(2), dp(6), dp(2), dp(6))
                    val mask = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(10).toFloat()
                        setColor(0xFFFFFFFF.toInt())
                    }
                    val content: GradientDrawable? = if (borderOn) {
                        GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = dp(10).toFloat()
                            if (spec.active) {
                                val blendRatio = if (theme.isDark) 0.24f else 0.16f
                                val tinted = ColorUtils.blendARGB(theme.keyBackgroundColor, theme.accentKeyBackgroundColor, blendRatio)
                                setColor(tinted)
                                setStroke(dp(1), (0x55 shl 24) or (theme.accentKeyBackgroundColor and 0x00FFFFFF))
                            } else {
                                setColor(theme.keyBackgroundColor)
                            }
                        }
                    } else if (spec.active) {
                        GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = dp(10).toFloat()
                            val alpha = if (theme.isDark) 0x30 else 0x1E
                            setColor(ColorUtils.setAlphaComponent(theme.accentKeyBackgroundColor, alpha))
                        }
                    } else {
                        null
                    }
                    background = RippleDrawable(ColorStateList.valueOf(theme.keyPressHighlightColor), content, mask)
                    setOnClickListener {
                        InputFeedbacks.hapticFeedback(this)
                        listener?.onQuickAction(spec.id)
                    }
                }
                val icon = ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    setImageResource(spec.iconRes)
                    setColorFilter(if (spec.active) theme.accentKeyBackgroundColor else theme.keyTextColor)
                }
                val tv = TextView(context).apply {
                    text = spec.label
                    textSize = 11.5f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER
                    setTextColor(if (spec.active) theme.accentKeyBackgroundColor else theme.altKeyTextColor)
                }
                tile.addView(icon, LayoutParams(dp(22), dp(22)))
                tile.addView(tv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(4)
                })
                row.addView(tile, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply {
                    setMargins(dp(3), dp(3), dp(3), dp(3))
                })
            }
            addView(row, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        }
    }
}
