package org.fcitx.fcitx5.android.input.bar

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreference

sealed class ToolbarItem {

    abstract val token: String

    enum class Builtin(
        val id: String,
        @StringRes val labelRes: Int,
        @DrawableRes val iconRes: Int
    ) {
        Undo("undo", R.string.undo, R.drawable.ic_baseline_undo_24),
        Redo("redo", R.string.redo, R.drawable.ic_baseline_redo_24),
        TextEditing("text_editing", R.string.text_editing, R.drawable.ic_cursor_move),
        Clipboard("clipboard", R.string.clipboard, R.drawable.ic_clipboard),
        Emoji("emoji", R.string.toolbar_item_emoji, R.drawable.ic_baseline_tag_faces_24),
        StatusArea("status_area", R.string.status_area, R.drawable.ic_baseline_more_horiz_24),
        HideKeyboard(
            "hide_keyboard",
            R.string.hide_keyboard,
            R.drawable.ic_baseline_arrow_drop_down_24
        ),
        SwitchInputMethod(
            "switch_im",
            R.string.toolbar_item_switch_im,
            R.drawable.ic_baseline_language_24
        ),
        VoiceInput(
            "voice_input",
            R.string.toolbar_item_voice_input,
            R.drawable.ic_baseline_keyboard_voice_24
        );

        companion object {
            fun fromId(id: String): Builtin? = entries.firstOrNull { it.id == id }
        }
    }

    data class BuiltinItem(val builtin: Builtin) : ToolbarItem() {
        override val token: String
            get() = "$BUILTIN_PREFIX${builtin.id}"
    }

    data class PinnedAction(val actionName: String) : ToolbarItem() {
        override val token: String
            get() = "$ACTION_PREFIX$actionName"
    }

    data class KnownActionMeta(
        val actionName: String,
        @StringRes val labelRes: Int
    )

    fun displayLabel(context: Context): String =
        when (this) {
            is BuiltinItem -> context.getString(builtin.labelRes)
            is PinnedAction -> {
                KNOWN_ACTIONS_BY_NAME[actionName]?.let { context.getString(it.labelRes) }
                    ?: actionName
            }
        }

    object ListCodec : ManagedPreference.StringLikeCodec<List<ToolbarItem>> {
        override fun encode(x: List<ToolbarItem>): String {
            if (x.isEmpty()) return ""
            val seen = LinkedHashSet<ToolbarItem>(x.size)
            val encoded = ArrayList<String>(x.size)
            for (item in x) {
                if (item is PinnedAction && !isValidActionName(item.actionName)) continue
                if (seen.add(item)) {
                    encoded.add(item.token)
                }
            }
            return encoded.joinToString(TOKEN_SEPARATOR)
        }

        override fun decode(raw: String): List<ToolbarItem>? {
            if (raw.isEmpty()) return emptyList()
            val result = LinkedHashSet<ToolbarItem>()
            for (segment in raw.split(TOKEN_SEPARATOR)) {
                val item = parseToken(segment) ?: continue
                result.add(item)
            }
            return result.takeIf { it.isNotEmpty() }?.toList()
        }
    }

    companion object {
        const val BUILTIN_PREFIX = "builtin:"
        const val ACTION_PREFIX = "action:"
        private const val TOKEN_SEPARATOR = ","

        const val ACTION_CHTTRANS = "chttrans"
        const val ACTION_PUNCTUATION = "punctuation"
        const val ACTION_FULLWIDTH = "fullwidth"
        const val ACTION_PINYIN_PREDICTION = "pinyin-prediction"

        val KNOWN_ACTIONS: List<KnownActionMeta> = listOf(
            KnownActionMeta(ACTION_CHTTRANS, R.string.toolbar_action_chttrans),
            KnownActionMeta(ACTION_PINYIN_PREDICTION, R.string.toolbar_action_prediction)
        )

        private val KNOWN_ACTIONS_BY_NAME: Map<String, KnownActionMeta> =
            KNOWN_ACTIONS.associateBy { it.actionName }

        val DEFAULT_ITEMS: List<ToolbarItem> = listOf(
            PinnedAction(ACTION_CHTTRANS),
            BuiltinItem(Builtin.VoiceInput),
            BuiltinItem(Builtin.Clipboard),
            BuiltinItem(Builtin.TextEditing),
            BuiltinItem(Builtin.Emoji),
            BuiltinItem(Builtin.StatusArea)
        )

        fun isValidActionName(name: String): Boolean =
            name.isNotBlank() &&
                name == name.trim() &&
                !name.contains(TOKEN_SEPARATOR) &&
                name.none { it.isISOControl() }

        fun parseToken(rawToken: String): ToolbarItem? {
            val token = rawToken.trim()
            if (token.isEmpty()) return null
            return when {
                token.startsWith(BUILTIN_PREFIX) -> {
                    val id = token.removePrefix(BUILTIN_PREFIX)
                    Builtin.fromId(id)?.let(::BuiltinItem)
                }
                token.startsWith(ACTION_PREFIX) -> {
                    val name = token.removePrefix(ACTION_PREFIX).trim()
                    if (isValidActionName(name)) PinnedAction(name) else null
                }
                else -> null
            }
        }

        fun allCandidates(): List<ToolbarItem> {
            val candidates = LinkedHashSet<ToolbarItem>()
            Builtin.entries.forEach { candidates.add(BuiltinItem(it)) }
            KNOWN_ACTIONS.forEach { candidates.add(PinnedAction(it.actionName)) }
            return candidates.toList()
        }
    }
}
