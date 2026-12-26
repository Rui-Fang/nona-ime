package online.rayf.nonaime.input.canvas

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.os.UserManagerCompat
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import androidx.viewpager2.widget.ViewPager2
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.rayf.nonaime.R
import online.rayf.nonaime.data.InputFeedbacks
import online.rayf.nonaime.data.RecentlyUsed
import online.rayf.nonaime.data.clipboard.ClipboardManager
import online.rayf.nonaime.data.clipboard.CommonPhrase
import online.rayf.nonaime.data.clipboard.CommonPhraseManager
import online.rayf.nonaime.data.clipboard.db.ClipboardEntry
import online.rayf.nonaime.data.prefs.NonaPrefs
import online.rayf.nonaime.data.theme.Theme
import online.rayf.nonaime.data.theme.ThemeManager
import online.rayf.nonaime.input.picker.PickerData
import online.rayf.nonaime.input.popup.EmojiModifier
import online.rayf.nonaime.ui.main.ClipboardEditActivity
import online.rayf.nonaime.utils.dp
import kotlin.math.ceil

private fun makeRippleDrawable(color: Int, highlight: Int, radiusPx: Float): RippleDrawable {
    val content = if (color != 0) {
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(color)
        }
    } else null
    val mask = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusPx
        setColor(0xFFFFFFFF.toInt())
    }
    return RippleDrawable(ColorStateList.valueOf(highlight), content, mask)
}

/**
 * Self-contained Clipboard + Common Phrases panel (2 tabs, 2-column staggered grid,
 * sensitive-entry masking, pin/edit/delete/save-as-phrase menu, and real SQLite purge).
 */
class ClipboardPanelView(
    context: Context,
    private val scope: CoroutineScope,
    private val onCommitText: (String) -> Unit,
    private val onHideForActivity: () -> Unit = {}
) : LinearLayout(context) {

    private sealed class PanelItem {
        data class Clip(val entry: ClipboardEntry) : PanelItem()
        data class Phrase(val phrase: CommonPhrase) : PanelItem()
    }

    private var theme: Theme? = null
    private var showingPhrases = false
    private var items: List<PanelItem> = emptyList()
    private var refreshJob: Job? = null

    private val tabClip = TextView(context).apply {
        text = "剪贴板"
        textSize = 14f
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(6), dp(12), dp(6))
        setOnClickListener {
            InputFeedbacks.hapticFeedback(this)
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
            InputFeedbacks.hapticFeedback(this)
            showingPhrases = true
            refresh()
        }
    }
    private val actionBtn = TextView(context).apply {
        text = "清空"
        textSize = 13f
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(6), dp(12), dp(6))
        setOnClickListener {
            InputFeedbacks.hapticFeedback(this)
            if (showingPhrases) {
                launchEditActivity(
                    Intent(context, ClipboardEditActivity::class.java).apply {
                        putExtra(ClipboardEditActivity.MODE, ClipboardEditActivity.MODE_PHRASE_ADD)
                    }
                )
            } else {
                scope.launch {
                    withContext(Dispatchers.IO) {
                        ClipboardManager.deleteAll(skipPinned = true)
                        ClipboardManager.realDelete()
                    }
                    refresh()
                }
            }
        }
    }

    private val emptyView = TextView(context).apply {
        gravity = Gravity.CENTER
        textSize = 14f
        setPadding(dp(20), dp(24), dp(20), dp(24))
        visibility = GONE
        setOnClickListener {
            if (!showingPhrases && !NonaPrefs.getInstance().clipboard.clipboardListening.getValue()) {
                NonaPrefs.getInstance().clipboard.clipboardListening.setValue(true)
                refresh()
            } else if (showingPhrases) {
                launchEditActivity(
                    Intent(context, ClipboardEditActivity::class.java).apply {
                        putExtra(ClipboardEditActivity.MODE, ClipboardEditActivity.MODE_PHRASE_ADD)
                    }
                )
            }
        }
    }

    private class RowHolder(val tv: TextView) : RecyclerView.ViewHolder(tv)

    private fun formatClipDisplay(entry: ClipboardEntry): String {
        val maskSensitive = NonaPrefs.getInstance().clipboard.clipboardMaskSensitive.getValue()
        return if (entry.sensitive && maskSensitive) {
            "••••••••"
        } else {
            entry.text.trim().replace('\n', ' ')
        }
    }

    private fun launchEditActivity(intent: Intent) {
        if (!UserManagerCompat.isUserUnlocked(context)) {
            Toast.makeText(context, "请先解锁屏幕后再编辑", Toast.LENGTH_SHORT).show()
            return
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching {
            context.startActivity(intent)
            onHideForActivity()
        }.onFailure {
            Toast.makeText(context, "无法打开编辑界面", Toast.LENGTH_SHORT).show()
        }
    }

    private val listAdapter = object : RecyclerView.Adapter<RowHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowHolder {
            val tv = TextView(parent.context).apply {
                textSize = 13.5f
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(10), dp(9), dp(10), dp(9))
                layoutParams = StaggeredGridLayoutManager.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }
            }
            return RowHolder(tv)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: RowHolder, position: Int) {
            val item = items[position]
            val radiusPx = dp(ThemeManager.prefs.clipboardEntryRadius.getValue()).toFloat()
            val rawText = when (item) {
                is PanelItem.Clip -> item.entry.text
                is PanelItem.Phrase -> item.phrase.text
            }
            val isPinned = when (item) {
                is PanelItem.Clip -> item.entry.pinned
                is PanelItem.Phrase -> item.phrase.pinned
            }
            holder.tv.text = when (item) {
                is PanelItem.Clip -> formatClipDisplay(item.entry)
                is PanelItem.Phrase -> item.phrase.text
            }
            theme?.let { t ->
                holder.tv.setTextColor(t.keyTextColor)
                holder.tv.background = makeRippleDrawable(t.clipboardEntryColor, t.keyPressHighlightColor, radiusPx)
                if (isPinned) {
                    val rawPin = ContextCompat.getDrawable(holder.tv.context, R.drawable.ic_baseline_push_pin_24)
                    val pin = rawPin?.mutate()?.let { d ->
                        val w = DrawableCompat.wrap(d)
                        DrawableCompat.setTint(w, t.accentKeyBackgroundColor)
                        val sz = dp(14)
                        w.setBounds(0, 0, sz, sz)
                        w
                    }
                    holder.tv.setCompoundDrawablesRelative(pin, null, null, null)
                    holder.tv.compoundDrawablePadding = dp(5)
                } else {
                    holder.tv.setCompoundDrawablesRelative(null, null, null, null)
                }
            }
            holder.tv.setOnClickListener {
                InputFeedbacks.hapticFeedback(holder.tv)
                onCommitText(rawText)
            }
            holder.tv.setOnLongClickListener { anchor ->
                InputFeedbacks.hapticFeedback(anchor, longPress = true)
                showItemMenu(anchor, item)
                true
            }
        }
    }

    private fun showItemMenu(anchor: View, item: PanelItem) {
        val popup = PopupMenu(context, anchor)
        when (item) {
            is PanelItem.Clip -> {
                val e = item.entry
                popup.menu.add(0, 1, 0, if (e.pinned) "取消置顶" else "置顶")
                popup.menu.add(0, 2, 1, "编辑")
                popup.menu.add(0, 3, 2, "存为常用语")
                popup.menu.add(0, 4, 3, "删除")
                popup.setOnMenuItemClickListener { mi ->
                    when (mi.itemId) {
                        1 -> scope.launch {
                            withContext(Dispatchers.IO) {
                                if (e.pinned) ClipboardManager.unpin(e.id) else ClipboardManager.pin(e.id)
                            }
                            refresh()
                        }
                        2 -> launchEditActivity(
                            Intent(context, ClipboardEditActivity::class.java).apply {
                                putExtra(ClipboardEditActivity.MODE, ClipboardEditActivity.MODE_CLIPBOARD)
                                putExtra(ClipboardEditActivity.ENTRY_ID, e.id)
                            }
                        )
                        3 -> scope.launch {
                            CommonPhraseManager.add(e.text)
                            refresh()
                        }
                        4 -> scope.launch {
                            withContext(Dispatchers.IO) {
                                ClipboardManager.delete(e.id)
                                ClipboardManager.realDelete()
                            }
                            refresh()
                        }
                    }
                    true
                }
            }
            is PanelItem.Phrase -> {
                val p = item.phrase
                popup.menu.add(0, 1, 0, if (p.pinned) "取消置顶" else "置顶")
                popup.menu.add(0, 2, 1, "编辑")
                popup.menu.add(0, 3, 2, "删除")
                popup.setOnMenuItemClickListener { mi ->
                    when (mi.itemId) {
                        1 -> scope.launch {
                            CommonPhraseManager.setPinned(p.id, !p.pinned)
                            refresh()
                        }
                        2 -> launchEditActivity(
                            Intent(context, ClipboardEditActivity::class.java).apply {
                                putExtra(ClipboardEditActivity.MODE, ClipboardEditActivity.MODE_PHRASE_EDIT)
                                putExtra(ClipboardEditActivity.PHRASE_ID, p.id)
                            }
                        )
                        3 -> scope.launch {
                            CommonPhraseManager.delete(p.id)
                            refresh()
                        }
                    }
                    true
                }
            }
        }
        popup.show()
    }

    private val rv = RecyclerView(context).apply {
        layoutManager = StaggeredGridLayoutManager(2, StaggeredGridLayoutManager.VERTICAL)
        adapter = listAdapter
        itemAnimator = null
        setPadding(dp(4), 0, dp(4), dp(4))
        clipToPadding = false
    }

    init {
        orientation = VERTICAL
        val tabBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(2), dp(6), dp(2))
            addView(tabClip, LayoutParams(0, dp(34), 1f))
            addView(tabPhrases, LayoutParams(0, dp(34), 1f))
            addView(actionBtn, LayoutParams(LayoutParams.WRAP_CONTENT, dp(34)))
        }
        addView(tabBar, LayoutParams(LayoutParams.MATCH_PARENT, dp(38)))
        addView(emptyView, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(rv, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
    }

    fun applyTheme(t: Theme) {
        theme = t
        if (t is Theme.Custom) {
            background = null
        } else {
            setBackgroundColor(t.keyboardColor)
        }
        emptyView.setTextColor(t.altKeyTextColor)
        updateTabStyles()
        listAdapter.notifyDataSetChanged()
    }

    private fun updateTabStyles() {
        val t = theme ?: return
        tabClip.setTextColor(if (!showingPhrases) t.accentKeyBackgroundColor else t.altKeyTextColor)
        tabClip.typeface = if (!showingPhrases) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        tabClip.background = makeRippleDrawable(0, t.keyPressHighlightColor, dp(6).toFloat())
        tabPhrases.setTextColor(if (showingPhrases) t.accentKeyBackgroundColor else t.altKeyTextColor)
        tabPhrases.typeface = if (showingPhrases) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        tabPhrases.background = makeRippleDrawable(0, t.keyPressHighlightColor, dp(6).toFloat())
        actionBtn.text = if (showingPhrases) "+ 新增" else "清空"
        actionBtn.setTextColor(if (showingPhrases) t.accentKeyBackgroundColor else t.altKeyTextColor)
        actionBtn.background = makeRippleDrawable(0, t.keyPressHighlightColor, dp(6).toFloat())
    }

    override fun onDetachedFromWindow() {
        refreshJob?.cancel()
        refreshJob = null
        super.onDetachedFromWindow()
    }

    fun refresh() {
        updateTabStyles()
        val targetPhrases = showingPhrases
        refreshJob?.cancel()
        refreshJob = scope.launch {
            val loaded: List<PanelItem> = withContext(Dispatchers.IO) {
                if (targetPhrases) {
                    CommonPhraseManager.phrases.value.map { PanelItem.Phrase(it) }
                } else {
                    ClipboardManager.getAllEntriesList().map { PanelItem.Clip(it) }
                }
            }
            if (targetPhrases != showingPhrases) return@launch
            items = loaded
            if (loaded.isEmpty()) {
                rv.visibility = GONE
                emptyView.visibility = VISIBLE
                emptyView.text = when {
                    targetPhrases -> "暂无常用语，点击此处或右上角新增"
                    !NonaPrefs.getInstance().clipboard.clipboardListening.getValue() -> "剪贴板监听已关闭，点击开启"
                    else -> "暂无剪贴板记录"
                }
            } else {
                emptyView.visibility = GONE
                rv.visibility = VISIBLE
            }
            listAdapter.notifyDataSetChanged()
        }
    }
}

/**
 * Self-contained Symbol, Emoji & Emoticon Picker Panel using horizontal [ViewPager2] swipe paging,
 * matching v0.1.0 density, typography, RecentlyUsed keys (`"Emoji"`/`"Symbol"`/`"Emoticon"`),
 * automatic unsupported-emoji filtering, and hold-to-repeat Backspace.
 */
class SymbolPickerPanelView(
    context: Context,
    private val onCommitSymbol: (symbol: String, isSymbolMode: Boolean) -> Unit,
    private val onBackspace: () -> Unit,
    private val onClose: () -> Unit,
    private val onModeChanged: ((PickerKind) -> Unit)? = null,
    private val isIncognito: () -> Boolean = { false }
) : LinearLayout(context) {

    enum class PickerKind(val title: String) {
        SYMBOL("符号"),
        EMOJI("表情"),
        EMOTICON("颜文字")
    }

    private data class PageSpec(
        val catIndex: Int,
        val pageIndexInCat: Int,
        val totalPagesInCat: Int,
        val cols: Int,
        val rows: Int,
        val textSizeSp: Float,
        val items: List<String>
    )

    companion object {
        // Cache unsupported-emoji filtering once per process
        private val filteredEmojiCategories: List<Pair<PickerData.Category, List<String>>> by lazy {
            PickerData.Emoji.map { (cat, arr) ->
                cat to arr.filter { EmojiModifier.isValidEmoji(it) }
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var theme: Theme? = null
    private var currentKind = PickerKind.SYMBOL
    private var selectedCatIdx = 0
    private var pages: List<PageSpec> = emptyList()
    private var catFirstPage: IntArray = IntArray(0)
    private var suppressPageCallback = false
    private var bsRepeating = false
    private var bsConsumed = false

    private val bsRepeatRunnable = object : Runnable {
        override fun run() {
            if (!bsRepeating) return
            bsConsumed = true
            if (NonaPrefs.getInstance().keyboard.hapticOnRepeat.getValue()) {
                InputFeedbacks.hapticFeedback(this@SymbolPickerPanelView)
            }
            onBackspace()
            handler.postDelayed(this, 55L)
        }
    }

    // Preserve exact v0.1 RecentlyUsed keys so existing user recents carry over seamlessly
    private val recentEmoji = runCatching { RecentlyUsed("Emoji", 42) }.getOrNull()
    private val recentSymbol = runCatching { RecentlyUsed("Symbol", 60) }.getOrNull()
    private val recentEmoticon = runCatching { RecentlyUsed("Emoticon", 30) }.getOrNull()

    private fun activeRecent(): RecentlyUsed? = when (currentKind) {
        PickerKind.EMOJI -> recentEmoji
        PickerKind.SYMBOL -> recentSymbol
        PickerKind.EMOTICON -> recentEmoticon
    }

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
                        ellipsize = TextUtils.TruncateAt.END
                        includeFontPadding = false
                        if (sym != null) {
                            text = sym
                            t?.let {
                                setTextColor(it.keyTextColor)
                                background = makeRippleDrawable(0, it.keyPressHighlightColor, dp(6).toFloat())
                            }
                            setOnClickListener {
                                InputFeedbacks.hapticFeedback(this)
                                if (!isIncognito()) {
                                    activeRecent()?.insert(sym)
                                    refreshRecentPageLive()
                                }
                                onCommitSymbol(sym, currentKind == PickerKind.SYMBOL)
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

    override fun onDetachedFromWindow() {
        bsRepeating = false
        handler.removeCallbacks(bsRepeatRunnable)
        super.onDetachedFromWindow()
    }

    fun applyTheme(t: Theme) {
        theme = t
        if (t is Theme.Custom) {
            background = null
        } else {
            setBackgroundColor(t.keyboardColor)
        }
        rebuildCategoryBar()
        rebuildBottomBar()
        pagerAdapter.notifyDataSetChanged()
        pages.getOrNull(viewPager.currentItem)?.let { updatePageDots(it.pageIndexInCat, it.totalPagesInCat) }
    }

    fun openMode(kind: PickerKind, t: Theme) {
        theme = t
        currentKind = kind
        if (t is Theme.Custom) {
            background = null
        } else {
            setBackgroundColor(t.keyboardColor)
        }
        buildPages()
        val recent = activeRecent()?.items.orEmpty()
        selectedCatIdx = if (recent.isNotEmpty()) 0 else 1
        rebuildCategoryBar()
        rebuildBottomBar()
        val targetPage = catFirstPage.getOrElse(selectedCatIdx) { 0 }
        suppressPageCallback = true
        viewPager.setCurrentItem(targetPage, false)
        suppressPageCallback = false
        pages.getOrNull(targetPage)?.let { updatePageDots(it.pageIndexInCat, it.totalPagesInCat) }
    }

    private fun refreshRecentPageLive() {
        val curPage = viewPager.currentItem
        val curSpec = pages.getOrNull(curPage)
        // Rebuild Category 0 cleanly while viewing another category so multi-page recents never truncate
        if (curSpec != null && curSpec.catIndex != 0) {
            val savedCat = curSpec.catIndex
            val savedPageInCat = curSpec.pageIndexInCat
            buildPages()
            val newTarget = (catFirstPage.getOrElse(savedCat) { 0 } + savedPageInCat)
                .coerceIn(0, (pages.size - 1).coerceAtLeast(0))
            suppressPageCallback = true
            viewPager.setCurrentItem(newTarget, false)
            suppressPageCallback = false
            pages.getOrNull(newTarget)?.let { updatePageDots(it.pageIndexInCat, it.totalPagesInCat) }
        }
    }

    private fun categoriesWithRecent(): List<Pair<PickerData.Category, List<String>>> {
        val recent = activeRecent()?.items.orEmpty()
        val out = ArrayList<Pair<PickerData.Category, List<String>>>(12)
        out.add(PickerData.RecentlyUsedCategory to recent)
        when (currentKind) {
            PickerKind.EMOJI -> out.addAll(filteredEmojiCategories)
            PickerKind.SYMBOL -> {
                for ((cat, arr) in PickerData.Symbol) out.add(cat to arr.toList())
            }
            PickerKind.EMOTICON -> {
                for ((cat, arr) in PickerData.Emoticon) out.add(cat to arr.toList())
            }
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
            val cols = when (currentKind) {
                PickerKind.EMOJI -> 7
                PickerKind.EMOTICON -> 3
                PickerKind.SYMBOL -> if (items.any { it.length >= 2 }) 7 else 10
            }
            val textSp = when (currentKind) {
                PickerKind.EMOJI -> 24f
                PickerKind.EMOTICON -> 14.5f
                PickerKind.SYMBOL -> 19f
            }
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
        if (t is Theme.Custom) {
            catBar.background = null
        } else {
            catBar.setBackgroundColor(t.barColor)
        }
        val cats = categoriesWithRecent()
        cats.forEachIndexed { idx, (cat, _) ->
            val v: View = if (cat.icon != 0 && currentKind == PickerKind.EMOJI) {
                ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    setImageResource(cat.icon)
                    setPadding(dp(4), dp(6), dp(4), dp(6))
                    setColorFilter(if (idx == selectedCatIdx) t.accentKeyBackgroundColor else t.altKeyTextColor)
                    background = makeRippleDrawable(0, t.keyPressHighlightColor, dp(6).toFloat())
                    setOnClickListener { selectCategory(idx) }
                }
            } else {
                TextView(context).apply {
                    text = cat.label.ifEmpty { "•" }
                    textSize = if (currentKind == PickerKind.EMOTICON) 12f else 13f
                    gravity = Gravity.CENTER
                    maxLines = 1
                    setTextColor(if (idx == selectedCatIdx) t.accentKeyBackgroundColor else t.altKeyTextColor)
                    background = makeRippleDrawable(0, t.keyPressHighlightColor, dp(6).toFloat())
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

    @SuppressLint("ClickableViewAccessibility")
    private fun rebuildBottomBar() {
        bottomBar.removeAllViews()
        val t = theme ?: return
        val radiusPx = dp(ThemeManager.prefs.keyRadius.getValue()).toFloat()
        val cardColor = if (ThemeManager.prefs.keyBorder.getValue()) t.altKeyBackgroundColor else 0
        fun makeBtn(label: String, accent: Boolean = false, onClick: () -> Unit): TextView =
            TextView(context).apply {
                text = label
                textSize = 13.5f
                gravity = Gravity.CENTER
                setTextColor(if (accent) t.accentKeyBackgroundColor else t.altKeyTextColor)
                typeface = if (accent) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                background = makeRippleDrawable(cardColor, t.keyPressHighlightColor, radiusPx)
                setOnClickListener {
                    InputFeedbacks.hapticFeedback(this)
                    onClick()
                }
            }
        bottomBar.addView(makeBtn("返回") { onClose() }, LayoutParams(0, dp(32), 1f).apply { marginEnd = dp(4) })
        bottomBar.addView(makeBtn("符号", currentKind == PickerKind.SYMBOL) {
            openMode(PickerKind.SYMBOL, t)
            onModeChanged?.invoke(PickerKind.SYMBOL)
        }, LayoutParams(0, dp(32), 1f).apply { marginEnd = dp(4) })
        bottomBar.addView(makeBtn("表情", currentKind == PickerKind.EMOJI) {
            openMode(PickerKind.EMOJI, t)
            onModeChanged?.invoke(PickerKind.EMOJI)
        }, LayoutParams(0, dp(32), 1f).apply { marginEnd = dp(4) })
        bottomBar.addView(makeBtn("颜文字", currentKind == PickerKind.EMOTICON) {
            openMode(PickerKind.EMOTICON, t)
            onModeChanged?.invoke(PickerKind.EMOTICON)
        }, LayoutParams(0, dp(32), 1.1f).apply { marginEnd = dp(4) })
        val bsBtn = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setImageResource(R.drawable.ic_baseline_backspace_24)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            setColorFilter(t.altKeyTextColor)
            background = makeRippleDrawable(cardColor, t.keyPressHighlightColor, radiusPx)
            setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        InputFeedbacks.hapticFeedback(v)
                        bsRepeating = true
                        bsConsumed = false
                        handler.removeCallbacks(bsRepeatRunnable)
                        handler.postDelayed(bsRepeatRunnable, 360L)
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        bsRepeating = false
                        handler.removeCallbacks(bsRepeatRunnable)
                        if (!bsConsumed) onBackspace()
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        bsRepeating = false
                        handler.removeCallbacks(bsRepeatRunnable)
                        true
                    }
                    else -> false
                }
            }
        }
        bottomBar.addView(bsBtn, LayoutParams(0, dp(32), 0.9f))
    }
}

/**
 * Self-contained Text Editing Panel (Cursor arrows with hold-to-repeat, synced Select mode,
 * Copy, Cut, Paste, Select All, Home, End, Backspace with hold-to-repeat).
 */
class TextEditingPanelView(
    context: Context,
    private val onEditAction: (EditAction) -> Unit
) : LinearLayout(context) {

    enum class EditAction {
        UP, DOWN, LEFT, RIGHT, HOME, END, SELECT_TOGGLE, SELECT_ALL, COPY, CUT, PASTE, BACKSPACE
    }

    private val handler = Handler(Looper.getMainLooper())
    private var selecting = false
    private var theme: Theme? = null
    private var repeatAction: EditAction? = null
    private var repeatConsumed = false

    private val repeatRunnable = object : Runnable {
        override fun run() {
            val act = repeatAction ?: return
            repeatConsumed = true
            if (NonaPrefs.getInstance().keyboard.hapticOnRepeat.getValue()) {
                InputFeedbacks.hapticFeedback(this@TextEditingPanelView)
            }
            onEditAction(act)
            handler.postDelayed(this, 60L)
        }
    }

    init {
        orientation = VERTICAL
        setPadding(dp(8), dp(8), dp(8), dp(8))
    }

    override fun onDetachedFromWindow() {
        repeatAction = null
        handler.removeCallbacks(repeatRunnable)
        super.onDetachedFromWindow()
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

    fun setSelecting(active: Boolean) {
        if (selecting != active) {
            selecting = active
            rebuild()
        }
    }

    fun resetSelectionState() {
        setSelecting(false)
    }

    private fun isRepeatable(act: EditAction): Boolean =
        act == EditAction.UP || act == EditAction.DOWN ||
            act == EditAction.LEFT || act == EditAction.RIGHT ||
            act == EditAction.BACKSPACE

    @SuppressLint("ClickableViewAccessibility")
    private fun rebuild() {
        removeAllViews()
        val t = theme ?: return
        val radiusPx = dp(ThemeManager.prefs.textEditingButtonRadius.getValue()).toFloat()
        val keyBorder = ThemeManager.prefs.keyBorder.getValue()
        val rows = listOf(
            listOf("全选" to EditAction.SELECT_ALL, "↑" to EditAction.UP, "复制" to EditAction.COPY),
            listOf("←" to EditAction.LEFT, (if (selecting) "选择中" else "选择") to EditAction.SELECT_TOGGLE, "→" to EditAction.RIGHT),
            listOf("剪切" to EditAction.CUT, "↓" to EditAction.DOWN, "粘贴" to EditAction.PASTE),
            listOf("行首" to EditAction.HOME, "行尾" to EditAction.END, "⌫" to EditAction.BACKSPACE)
        )
        val iconForAction = mapOf(
            EditAction.UP to R.drawable.ic_baseline_arrow_upward_24,
            EditAction.DOWN to R.drawable.ic_baseline_arrow_downward_24,
            EditAction.LEFT to R.drawable.ic_baseline_arrow_back_24,
            EditAction.RIGHT to R.drawable.ic_baseline_arrow_forward_24,
            EditAction.BACKSPACE to R.drawable.ic_baseline_backspace_24
        )
        for (rowSpec in rows) {
            val row = LinearLayout(context).apply { orientation = HORIZONTAL }
            for ((label, act) in rowSpec) {
                val active = act == EditAction.SELECT_TOGGLE && selecting
                val fill = when {
                    active -> t.accentKeyBackgroundColor
                    keyBorder -> t.keyBackgroundColor
                    else -> t.altKeyBackgroundColor
                }
                val iconRes = iconForAction[act]
                val btnView: View = if (iconRes != null) {
                    ImageView(context).apply {
                        scaleType = ImageView.ScaleType.CENTER_INSIDE
                        setImageResource(iconRes)
                        setColorFilter(if (active) t.accentKeyTextColor else t.keyTextColor)
                        background = makeRippleDrawable(fill, t.keyPressHighlightColor, radiusPx)
                    }
                } else {
                    TextView(context).apply {
                        text = label
                        textSize = 15f
                        gravity = Gravity.CENTER
                        setTextColor(if (active) t.accentKeyTextColor else t.keyTextColor)
                        background = makeRippleDrawable(fill, t.keyPressHighlightColor, radiusPx)
                    }
                }
                if (isRepeatable(act)) {
                    btnView.setOnTouchListener { v, ev ->
                        when (ev.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                InputFeedbacks.hapticFeedback(v)
                                repeatAction = act
                                repeatConsumed = false
                                handler.removeCallbacks(repeatRunnable)
                                handler.postDelayed(repeatRunnable, 340L)
                                true
                            }
                            MotionEvent.ACTION_UP -> {
                                repeatAction = null
                                handler.removeCallbacks(repeatRunnable)
                                if (!repeatConsumed) {
                                    onEditAction(act)
                                }
                                true
                            }
                            MotionEvent.ACTION_CANCEL -> {
                                repeatAction = null
                                handler.removeCallbacks(repeatRunnable)
                                true
                            }
                            else -> false
                        }
                    }
                } else {
                    btnView.setOnClickListener {
                        InputFeedbacks.hapticFeedback(btnView)
                        onEditAction(act)
                    }
                }
                row.addView(btnView, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply {
                    setMargins(dp(4), dp(4), dp(4), dp(4))
                })
            }
            addView(row, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        }
    }
}
