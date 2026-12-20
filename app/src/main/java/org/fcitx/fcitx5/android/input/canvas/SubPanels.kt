package org.fcitx.fcitx5.android.input.canvas

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.data.InputFeedbacks
import org.fcitx.fcitx5.android.data.RecentlyUsed
import org.fcitx.fcitx5.android.data.clipboard.ClipboardManager
import org.fcitx.fcitx5.android.data.clipboard.CommonPhraseManager
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.picker.PickerData
import splitties.dimensions.dp
import kotlin.math.ceil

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
            val radiusPx = dp(ThemeManager.prefs.clipboardEntryRadius.getValue()).toFloat()
            holder.tv.text = text
            theme?.let { t ->
                holder.tv.setTextColor(t.keyTextColor)
                holder.tv.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = radiusPx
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
        if (t is Theme.Custom) {
            background = null
        } else {
            setBackgroundColor(t.keyboardColor)
        }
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
 * Self-contained Symbol & Emoji Picker Panel using horizontal [ViewPager2] swipe paging,
 * matching v0.1.0 density & typography (Emoji 7x3 @ 24sp, Symbol 10x3 @ 19sp) with RecentlyUsed.
 */
class SymbolPickerPanelView(
    context: Context,
    private val onCommitSymbol: (String) -> Unit,
    private val onBackspace: () -> Unit,
    private val onClose: () -> Unit,
    private val onModeChanged: ((Boolean) -> Unit)? = null
) : LinearLayout(context) {

    private data class PageSpec(
        val catIndex: Int,
        val pageIndexInCat: Int,
        val totalPagesInCat: Int,
        val cols: Int,
        val rows: Int,
        val textSizeSp: Float,
        val items: List<String>
    )

    private var theme: Theme? = null
    private var emojiMode = false
    private var selectedCatIdx = 0
    private var pages: List<PageSpec> = emptyList()
    private var catFirstPage: IntArray = IntArray(0)
    private var suppressPageCallback = false

    private val recentEmoji = runCatching { RecentlyUsed("emoji", 42) }.getOrNull()
    private val recentSymbol = runCatching { RecentlyUsed("symbol", 60) }.getOrNull()

    private val catBar = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private val pageIndicatorBar = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
    }

    private class PageHolder(val container: LinearLayout) : RecyclerView.ViewHolder(container)

    private val pagerAdapter = object : RecyclerView.Adapter<PageHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageHolder {
            val colLayout = LinearLayout(parent.context).apply {
                orientation = VERTICAL
                setPadding(dp(4), dp(2), dp(4), dp(2))
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            return PageHolder(colLayout)
        }

        override fun getItemCount(): Int = pages.size

        override fun onBindViewHolder(holder: PageHolder, position: Int) {
            val spec = pages[position]
            val t = theme
            holder.container.removeAllViews()
            var idx = 0
            for (r in 0 until spec.rows) {
                val rowView = LinearLayout(holder.container.context).apply {
                    orientation = HORIZONTAL
                    gravity = Gravity.CENTER
                }
                for (c in 0 until spec.cols) {
                    val sym = spec.items.getOrNull(idx++)
                    val tv = TextView(holder.container.context).apply {
                        gravity = Gravity.CENTER
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, spec.textSizeSp)
                        maxLines = 1
                        includeFontPadding = false
                        if (sym != null) {
                            text = sym
                            t?.let { setTextColor(it.keyTextColor) }
                            setOnClickListener {
                                InputFeedbacks.hapticFeedback(this)
                                if (emojiMode) recentEmoji?.insert(sym) else recentSymbol?.insert(sym)
                                onCommitSymbol(sym)
                            }
                        } else {
                            text = ""
                        }
                    }
                    rowView.addView(tv, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
                }
                holder.container.addView(rowView, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
            }
        }
    }

    private val viewPager = ViewPager2(context).apply {
        orientation = ViewPager2.ORIENTATION_HORIZONTAL
        offscreenPageLimit = 1
        adapter = pagerAdapter
        registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                if (suppressPageCallback) return
                val spec = pages.getOrNull(position) ?: return
                if (spec.catIndex != selectedCatIdx) {
                    selectedCatIdx = spec.catIndex
                    updateCategorySelectionVisuals()
                }
                updatePageDots(spec.pageIndexInCat, spec.totalPagesInCat)
            }
        })
    }

    private val bottomBar = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(6), dp(2), dp(6), dp(4))
    }

    init {
        orientation = VERTICAL
        addView(catBar, LayoutParams(LayoutParams.MATCH_PARENT, dp(34)))
        addView(viewPager, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(pageIndicatorBar, LayoutParams(LayoutParams.MATCH_PARENT, dp(10)))
        addView(bottomBar, LayoutParams(LayoutParams.MATCH_PARENT, dp(38)))
    }

    fun openMode(emoji: Boolean, t: Theme) {
        theme = t
        emojiMode = emoji
        if (t is Theme.Custom) {
            background = null
        } else {
            setBackgroundColor(t.keyboardColor)
        }
        buildPages()
        // Default to first non-empty category (skip empty RecentlyUsed)
        val recent = if (emojiMode) recentEmoji?.items.orEmpty() else recentSymbol?.items.orEmpty()
        selectedCatIdx = if (recent.isNotEmpty()) 0 else 1
        rebuildCategoryBar()
        rebuildBottomBar()
        val targetPage = catFirstPage.getOrElse(selectedCatIdx) { 0 }
        suppressPageCallback = true
        viewPager.setCurrentItem(targetPage, false)
        suppressPageCallback = false
        pages.getOrNull(targetPage)?.let { updatePageDots(it.pageIndexInCat, it.totalPagesInCat) }
    }

    private fun categoriesWithRecent(): List<Pair<PickerData.Category, List<String>>> {
        val recent = if (emojiMode) recentEmoji?.items.orEmpty() else recentSymbol?.items.orEmpty()
        val base = if (emojiMode) PickerData.Emoji else PickerData.Symbol
        val out = ArrayList<Pair<PickerData.Category, List<String>>>(base.size + 1)
        out.add(PickerData.RecentlyUsedCategory to recent)
        for ((cat, arr) in base) {
            out.add(cat to arr.toList())
        }
        return out
    }

    private fun buildPages() {
        val cats = categoriesWithRecent()
        val built = ArrayList<PageSpec>(64)
        val firstPages = IntArray(cats.size)
        val rows = 3
        cats.forEachIndexed { catIdx, (_, items) ->
            firstPages[catIdx] = built.size
            val cols = when {
                emojiMode -> 7
                // Paired brackets / wider symbols look better at 7 cols; standard symbols at 10 cols
                items.any { it.length >= 2 } -> 7
                else -> 10
            }
            val textSp = if (emojiMode) 24f else 19f
            val perPage = cols * rows
            val pageCount = maxOf(1, ceil(items.size / perPage.toDouble()).toInt())
            for (p in 0 until pageCount) {
                val from = p * perPage
                val to = minOf(items.size, from + perPage)
                val slice = if (from < to) items.subList(from, to) else emptyList()
                built.add(
                    PageSpec(
                        catIndex = catIdx,
                        pageIndexInCat = p,
                        totalPagesInCat = pageCount,
                        cols = cols,
                        rows = rows,
                        textSizeSp = textSp,
                        items = slice
                    )
                )
            }
        }
        pages = built
        catFirstPage = firstPages
        pagerAdapter.notifyDataSetChanged()
    }

    private fun rebuildCategoryBar() {
        catBar.removeAllViews()
        val t = theme ?: return
        catBar.setBackgroundColor(t.barColor)
        val cats = categoriesWithRecent()
        cats.forEachIndexed { idx, (cat, _) ->
            val v: View = if (cat.icon != 0 && emojiMode) {
                ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    setImageResource(cat.icon)
                    setPadding(dp(4), dp(6), dp(4), dp(6))
                    setColorFilter(if (idx == selectedCatIdx) t.accentKeyBackgroundColor else t.altKeyTextColor)
                    setOnClickListener { selectCategory(idx) }
                }
            } else {
                TextView(context).apply {
                    text = cat.label.ifEmpty { "•" }
                    textSize = 13f
                    gravity = Gravity.CENTER
                    setTextColor(if (idx == selectedCatIdx) t.accentKeyBackgroundColor else t.altKeyTextColor)
                    setOnClickListener { selectCategory(idx) }
                }
            }
            catBar.addView(v, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        }
    }

    private fun updateCategorySelectionVisuals() {
        val t = theme ?: return
        for (i in 0 until catBar.childCount) {
            val active = i == selectedCatIdx
            val color = if (active) t.accentKeyBackgroundColor else t.altKeyTextColor
            when (val child = catBar.getChildAt(i)) {
                is ImageView -> child.setColorFilter(color)
                is TextView -> child.setTextColor(color)
            }
        }
    }

    private fun selectCategory(idx: Int) {
        selectedCatIdx = idx
        updateCategorySelectionVisuals()
        val target = catFirstPage.getOrElse(idx) { 0 }
        suppressPageCallback = true
        viewPager.setCurrentItem(target, false)
        suppressPageCallback = false
        pages.getOrNull(target)?.let { updatePageDots(it.pageIndexInCat, it.totalPagesInCat) }
    }

    private fun updatePageDots(pageIdx: Int, totalPages: Int) {
        pageIndicatorBar.removeAllViews()
        val t = theme ?: return
        if (totalPages <= 1) return
        val maxDots = minOf(totalPages, 12)
        val activeDot = if (totalPages <= maxDots) pageIdx else (pageIdx * maxDots / totalPages).coerceIn(0, maxDots - 1)
        val dotSize = dp(4)
        for (i in 0 until maxDots) {
            val dot = View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (i == activeDot) t.accentKeyBackgroundColor else t.dividerColor)
                }
            }
            pageIndicatorBar.addView(
                dot,
                LayoutParams(dotSize, dotSize).apply {
                    marginStart = dp(3)
                    marginEnd = dp(3)
                }
            )
        }
    }

    private fun rebuildBottomBar() {
        bottomBar.removeAllViews()
        val t = theme ?: return
        val radiusPx = dp(ThemeManager.prefs.keyRadius.getValue()).toFloat()
        fun makeBtn(label: String, accent: Boolean = false, onClick: () -> Unit): TextView =
            TextView(context).apply {
                text = label
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(if (accent) t.accentKeyBackgroundColor else t.altKeyTextColor)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = radiusPx
                    setColor(t.altKeyBackgroundColor)
                }
                setOnClickListener {
                    InputFeedbacks.hapticFeedback(this)
                    onClick()
                }
            }
        bottomBar.addView(makeBtn("返回") { onClose() }, LayoutParams(0, dp(32), 1f).apply { marginEnd = dp(4) })
        bottomBar.addView(makeBtn("符号", !emojiMode) { openMode(false, t); onModeChanged?.invoke(false) }, LayoutParams(0, dp(32), 1f).apply { marginEnd = dp(4) })
        bottomBar.addView(makeBtn("表情", emojiMode) { openMode(true, t); onModeChanged?.invoke(true) }, LayoutParams(0, dp(32), 1f).apply { marginEnd = dp(4) })
        bottomBar.addView(makeBtn("⌫") { onBackspace() }, LayoutParams(0, dp(32), 1f))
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
        if (t is Theme.Custom) {
            background = null
        } else {
            setBackgroundColor(t.keyboardColor)
        }
        rebuild()
    }

    fun resetSelectionState() {
        if (selecting) {
            selecting = false
            rebuild()
        }
    }

    private fun rebuild() {
        removeAllViews()
        val t = theme ?: return
        val radiusPx = dp(ThemeManager.prefs.textEditingButtonRadius.getValue()).toFloat()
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
                        cornerRadius = radiusPx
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
