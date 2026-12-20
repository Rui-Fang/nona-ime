package org.fcitx.fcitx5.android.input.canvas

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.data.InputFeedbacks
import org.fcitx.fcitx5.android.data.clipboard.ClipboardManager
import org.fcitx.fcitx5.android.data.clipboard.CommonPhraseManager
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.input.picker.PickerData
import splitties.dimensions.dp

/**
 * Self-contained Clipboard + Common Phrases panel (2 tabs, zero mechdancer DI).
 */
class ClipboardPanelView(
    context: Context,
    private val scope: CoroutineScope,
    private val onCommitText: (String) -> Unit
) : LinearLayout(context) {

    private var theme: Theme? = null
    private var showingPhrases = false
    private var items: List<String> = emptyList()

    private val tabClip = TextView(context).apply {
        text = "剪贴板"
        textSize = 14f
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(6), dp(12), dp(6))
        setOnClickListener {
            showingPhrases = false
            refresh()
        }
    }
    private val tabPhrases = TextView(context).apply {
        text = "常用语"
        textSize = 14f
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(6), dp(12), dp(6))
        setOnClickListener {
            showingPhrases = true
            refresh()
        }
    }
    private val clearBtn = TextView(context).apply {
        text = "清空"
        textSize = 13f
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(6), dp(12), dp(6))
        setOnClickListener {
            if (!showingPhrases) {
                scope.launch {
                    ClipboardManager.deleteAll(skipPinned = true)
                    refresh()
                }
            }
        }
    }

    private class RowHolder(val tv: TextView) : RecyclerView.ViewHolder(tv)

    private val listAdapter = object : RecyclerView.Adapter<RowHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowHolder {
            val tv = TextView(parent.context).apply {
                textSize = 14f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(dp(8), dp(4), dp(8), dp(4)) }
            }
            return RowHolder(tv)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: RowHolder, position: Int) {
            val text = items[position]
            holder.tv.text = text
            theme?.let { t ->
                holder.tv.setTextColor(t.keyTextColor)
                holder.tv.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(8).toFloat()
                    setColor(t.clipboardEntryColor)
                }
            }
            holder.tv.setOnClickListener {
                InputFeedbacks.hapticFeedback(holder.tv)
                onCommitText(text)
            }
        }
    }

    private val rv = RecyclerView(context).apply {
        layoutManager = LinearLayoutManager(context)
        adapter = listAdapter
        itemAnimator = null
    }

    init {
        orientation = VERTICAL
        val tabBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(4), dp(6), dp(4))
            addView(tabClip, LayoutParams(0, dp(34), 1f))
            addView(tabPhrases, LayoutParams(0, dp(34), 1f))
            addView(clearBtn, LayoutParams(LayoutParams.WRAP_CONTENT, dp(34)))
        }
        addView(tabBar, LayoutParams(LayoutParams.MATCH_PARENT, dp(42)))
        addView(rv, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
    }

    fun applyTheme(t: Theme) {
        theme = t
        setBackgroundColor(t.keyboardColor)
        updateTabStyles()
        listAdapter.notifyDataSetChanged()
    }

    private fun updateTabStyles() {
        val t = theme ?: return
        tabClip.setTextColor(if (!showingPhrases) t.accentKeyBackgroundColor else t.altKeyTextColor)
        tabClip.typeface = if (!showingPhrases) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        tabPhrases.setTextColor(if (showingPhrases) t.accentKeyBackgroundColor else t.altKeyTextColor)
        tabPhrases.typeface = if (showingPhrases) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        clearBtn.setTextColor(t.altKeyTextColor)
        clearBtn.visibility = if (showingPhrases) GONE else VISIBLE
    }

    fun refresh() {
        updateTabStyles()
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                if (showingPhrases) {
                    CommonPhraseManager.phrases.value.map { it.text }
                } else {
                    ClipboardManager.getAllEntriesList().map { it.text }
                }
            }
            items = loaded
            listAdapter.notifyDataSetChanged()
        }
    }
}

/**
 * Self-contained Symbol & Emoji Picker Panel using [PickerData].
 */
class SymbolPickerPanelView(
    context: Context,
    private val onCommitSymbol: (String) -> Unit,
    private val onBackspace: () -> Unit,
    private val onClose: () -> Unit
) : LinearLayout(context) {

    private var theme: Theme? = null
    private var emojiMode = false
    private var selectedCatIdx = 0
    private var currentItems: Array<String> = emptyArray()

    private val catBar = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private class SymHolder(val tv: TextView) : RecyclerView.ViewHolder(tv)

    private val gridAdapter = object : RecyclerView.Adapter<SymHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SymHolder {
            val tv = TextView(parent.context).apply {
                gravity = Gravity.CENTER
                textSize = 18f
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(44)
                )
            }
            return SymHolder(tv)
        }

        override fun getItemCount(): Int = currentItems.size

        override fun onBindViewHolder(holder: SymHolder, position: Int) {
            val sym = currentItems[position]
            holder.tv.text = sym
            theme?.let { holder.tv.setTextColor(it.keyTextColor) }
            holder.tv.setOnClickListener {
                InputFeedbacks.hapticFeedback(holder.tv)
                onCommitSymbol(sym)
            }
        }
    }

    private val rv = RecyclerView(context).apply {
        layoutManager = GridLayoutManager(context, 7)
        adapter = gridAdapter
        itemAnimator = null
    }

    private val bottomBar = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(6), dp(2), dp(6), dp(4))
    }

    init {
        orientation = VERTICAL
        addView(catBar, LayoutParams(LayoutParams.MATCH_PARENT, dp(36)))
        addView(rv, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(bottomBar, LayoutParams(LayoutParams.MATCH_PARENT, dp(40)))
    }

    fun openMode(emoji: Boolean, t: Theme) {
        theme = t
        emojiMode = emoji
        selectedCatIdx = 0
        setBackgroundColor(t.keyboardColor)
        rebuildCategoryBar()
        rebuildBottomBar()
        loadSelectedCategory()
    }

    private fun categories(): List<Pair<PickerData.Category, Array<String>>> =
        if (emojiMode) PickerData.Emoji else PickerData.Symbol

    private fun rebuildCategoryBar() {
        catBar.removeAllViews()
        val t = theme ?: return
        catBar.setBackgroundColor(t.barColor)
        val cats = categories()
        cats.forEachIndexed { idx, (cat, _) ->
            val tv = TextView(context).apply {
                text = cat.label.ifEmpty { "•" }
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(if (idx == selectedCatIdx) t.accentKeyBackgroundColor else t.altKeyTextColor)
                setOnClickListener {
                    selectedCatIdx = idx
                    rebuildCategoryBar()
                    loadSelectedCategory()
                }
            }
            catBar.addView(tv, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        }
    }

    private fun rebuildBottomBar() {
        bottomBar.removeAllViews()
        val t = theme ?: return
        fun makeBtn(label: String, accent: Boolean = false, onClick: () -> Unit): TextView =
            TextView(context).apply {
                text = label
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(if (accent) t.accentKeyBackgroundColor else t.altKeyTextColor)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(6).toFloat()
                    setColor(t.altKeyBackgroundColor)
                }
                setOnClickListener {
                    InputFeedbacks.hapticFeedback(this)
                    onClick()
                }
            }
        bottomBar.addView(makeBtn("返回") { onClose() }, LayoutParams(0, dp(34), 1f).apply { marginEnd = dp(4) })
        bottomBar.addView(makeBtn("符号", !emojiMode) { openMode(false, t) }, LayoutParams(0, dp(34), 1f).apply { marginEnd = dp(4) })
        bottomBar.addView(makeBtn("表情", emojiMode) { openMode(true, t) }, LayoutParams(0, dp(34), 1f).apply { marginEnd = dp(4) })
        bottomBar.addView(makeBtn("⌫") { onBackspace() }, LayoutParams(0, dp(34), 1f))
    }

    private fun loadSelectedCategory() {
        val cats = categories()
        currentItems = cats.getOrNull(selectedCatIdx)?.second ?: emptyArray()
        (rv.layoutManager as? GridLayoutManager)?.spanCount = if (emojiMode) 7 else 6
        gridAdapter.notifyDataSetChanged()
        rv.scrollToPosition(0)
    }
}

/**
 * Self-contained Text Editing Panel (Cursor arrows, Select, Copy, Cut, Paste, Select All, Delete).
 */
class TextEditingPanelView(
    context: Context,
    private val onEditAction: (EditAction) -> Unit
) : LinearLayout(context) {

    enum class EditAction {
        UP, DOWN, LEFT, RIGHT, HOME, END, SELECT_TOGGLE, SELECT_ALL, COPY, CUT, PASTE, BACKSPACE
    }

    private var selecting = false
    private var theme: Theme? = null

    init {
        orientation = VERTICAL
        setPadding(dp(8), dp(8), dp(8), dp(8))
    }

    fun applyTheme(t: Theme) {
        theme = t
        setBackgroundColor(t.keyboardColor)
        rebuild()
    }

    private fun rebuild() {
        removeAllViews()
        val t = theme ?: return
        val rows = listOf(
            listOf("全选" to EditAction.SELECT_ALL, "↑" to EditAction.UP, "复制" to EditAction.COPY),
            listOf("←" to EditAction.LEFT, (if (selecting) "选择中" else "选择") to EditAction.SELECT_TOGGLE, "→" to EditAction.RIGHT),
            listOf("剪切" to EditAction.CUT, "↓" to EditAction.DOWN, "粘贴" to EditAction.PASTE),
            listOf("行首" to EditAction.HOME, "行尾" to EditAction.END, "⌫" to EditAction.BACKSPACE)
        )
        for (rowSpec in rows) {
            val row = LinearLayout(context).apply { orientation = HORIZONTAL }
            for ((label, act) in rowSpec) {
                val active = act == EditAction.SELECT_TOGGLE && selecting
                val tv = TextView(context).apply {
                    text = label
                    textSize = 15f
                    gravity = Gravity.CENTER
                    setTextColor(if (active) t.accentKeyTextColor else t.keyTextColor)
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(8).toFloat()
                        setColor(if (active) t.accentKeyBackgroundColor else t.keyBackgroundColor)
                    }
                    setOnClickListener {
                        InputFeedbacks.hapticFeedback(this)
                        if (act == EditAction.SELECT_TOGGLE) {
                            selecting = !selecting
                            rebuild()
                        }
                        onEditAction(act)
                    }
                }
                row.addView(tv, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply {
                    setMargins(dp(4), dp(4), dp(4), dp(4))
                })
            }
            addView(row, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        }
    }
}
