package online.rayf.nonaime.ui.main.settings

import android.content.DialogInterface
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.MenuProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.tabs.TabLayout
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.rayf.nonaime.R
import online.rayf.nonaime.engine.CustomPhraseItem
import online.rayf.nonaime.engine.NonaEngineManager
import online.rayf.nonaime.engine.UserDictEntry
import online.rayf.nonaime.engine.UserDictStats
import online.rayf.nonaime.utils.item
import online.rayf.nonaime.utils.lazyRoute
import online.rayf.nonaime.utils.m3BorderlessRipple
import online.rayf.nonaime.utils.m3Color
import online.rayf.nonaime.utils.dp
import java.util.Locale

/**
 * Native Material 3 2-Tab Personal Dictionary & Custom Phrases Manager,
 * backed directly by Rust `nona-user` WAL (`NonaEngineManager`).
 */
class UserDictionaryManagerFragment : Fragment() {

    private val args by lazyRoute<SettingsRoute.UserDictionary>()

    private enum class WordFilter { ALL, PERSONAL, BOOSTED }
    private enum class WordSort { BOOST, FREQ, RECENT }

    private data class IndexedPhrase(val index: Int, val item: CustomPhraseItem)

    private var activeTab = 0
    private var wordFilter = WordFilter.ALL
    private var wordSort = WordSort.BOOST
    private var query = ""
    private var stats = UserDictStats()
    private var allWords: List<UserDictEntry> = emptyList()
    private var filteredWords: List<UserDictEntry> = emptyList()
    private var allPhrases: List<CustomPhraseItem> = emptyList()
    private var filteredPhrases: List<IndexedPhrase> = emptyList()

    private lateinit var rootFrame: FrameLayout
    private lateinit var tabLayout: TabLayout
    private lateinit var summaryText: TextView
    private lateinit var filterBar: HorizontalScrollView
    private lateinit var sortChip: Chip
    private lateinit var searchEdit: EditText
    private lateinit var recyclerView: RecyclerView
    private lateinit var emptyText: TextView
    private lateinit var fab: ExtendedFloatingActionButton

    private class WordHolder(
        val row: LinearLayout,
        val wordTv: TextView,
        val metaTv: TextView,
        val deleteBtn: ImageButton
    ) : RecyclerView.ViewHolder(row)

    private class PhraseHolder(
        val row: LinearLayout,
        val keyTv: TextView,
        val valTv: TextView,
        val toggle: MaterialSwitch,
        val deleteBtn: ImageButton
    ) : RecyclerView.ViewHolder(row)

    private fun formatBoost(boostQ1000: Int): String {
        val sign = if (boostQ1000 >= 0) "+" else ""
        return String.format(Locale.US, "%s%.2f", sign, boostQ1000 / 1000.0)
    }

    private fun formatRelativeTime(ms: Long): String {
        val ctx = context ?: return ""
        if (ms <= 0L) return ctx.getString(R.string.user_dict_time_earlier)
        val diff = (System.currentTimeMillis() - ms).coerceAtLeast(0L)
        return when {
            diff < 60_000L -> ctx.getString(R.string.user_dict_time_just_now)
            diff < 3_600_000L -> ctx.getString(R.string.user_dict_time_mins_ago, (diff / 60_000L).toInt())
            diff < 86_400_000L -> ctx.getString(R.string.user_dict_time_hours_ago, (diff / 3_600_000L).toInt())
            diff < 30L * 86_400_000L -> ctx.getString(R.string.user_dict_time_days_ago, (diff / 86_400_000L).toInt())
            else -> ctx.getString(R.string.user_dict_time_earlier)
        }
    }

    private val wordAdapter = object : RecyclerView.Adapter<WordHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): WordHolder {
            val ctx = parent.context
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(10), dp(8), dp(10))
                background = ctx.m3BorderlessRipple(8f)
                isClickable = true
                isFocusable = true
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            val wordTv = TextView(ctx).apply {
                textSize = 16f
                setTextColor(ctx.m3Color(com.google.android.material.R.attr.colorOnSurface))
            }
            val metaTv = TextView(ctx).apply {
                textSize = 12.5f
                setTextColor(ctx.m3Color(com.google.android.material.R.attr.colorOnSurfaceVariant))
            }
            col.addView(wordTv)
            col.addView(metaTv)
            val del = ImageButton(ctx).apply {
                setImageResource(R.drawable.ic_baseline_delete_24)
                background = ctx.m3BorderlessRipple(20f)
                contentDescription = ctx.getString(R.string.delete)
                setColorFilter(ctx.m3Color(com.google.android.material.R.attr.colorOnSurfaceVariant))
            }
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(del, LinearLayout.LayoutParams(ctx.dp(40), ctx.dp(40)))
            return WordHolder(row, wordTv, metaTv, del)
        }

        override fun getItemCount(): Int = filteredWords.size

        override fun onBindViewHolder(holder: WordHolder, position: Int) {
            val e = filteredWords[position]
            val ctx = holder.row.context
            holder.wordTv.text = e.word
            val boostStr = formatBoost(e.scoreBoostQ1000)
            val sourceTag = if (e.isUserWord) {
                ctx.getString(R.string.user_dict_source_personal)
            } else {
                ctx.getString(R.string.user_dict_source_boosted)
            }
            val py = e.pinyin.ifBlank { ctx.getString(R.string.user_dict_default_reading) }
            holder.metaTv.text = "$sourceTag · $py · ${ctx.getString(R.string.user_dict_freq_fmt, e.frequency)} · $boostStr"
            holder.row.setOnClickListener {
                if (e.isUserWord) {
                    showEditWordDialog(e)
                } else {
                    showBoostedWordDetailDialog(e)
                }
            }
            holder.deleteBtn.setOnClickListener {
                MaterialAlertDialogBuilder(ctx)
                    .setMessage(ctx.getString(R.string.user_dict_delete_confirm, e.word, py))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                            if (e.isUserWord && e.pinyin.isNotBlank()) {
                                NonaEngineManager.removeUserWord(e.pinyin, e.word)
                            }
                            NonaEngineManager.forgetHistoryWord(e.word)
                            withContext(Dispatchers.Main) {
                                loadAll()
                                Snackbar.make(rootFrame, ctx.getString(R.string.user_dict_deleted_word, e.word), Snackbar.LENGTH_SHORT).show()
                            }
                        }
                    }
                    .show()
            }
        }
    }

    private val phraseAdapter = object : RecyclerView.Adapter<PhraseHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PhraseHolder {
            val ctx = parent.context
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(10), dp(8), dp(10))
                background = ctx.m3BorderlessRipple(8f)
                isClickable = true
                isFocusable = true
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            val keyTv = TextView(ctx).apply {
                textSize = 15f
                setTextColor(ctx.m3Color(androidx.appcompat.R.attr.colorPrimary))
            }
            val valTv = TextView(ctx).apply {
                textSize = 14f
                setTextColor(ctx.m3Color(com.google.android.material.R.attr.colorOnSurface))
            }
            col.addView(keyTv)
            col.addView(valTv)
            val toggle = MaterialSwitch(ctx)
            val del = ImageButton(ctx).apply {
                setImageResource(R.drawable.ic_baseline_delete_24)
                background = ctx.m3BorderlessRipple(20f)
                contentDescription = ctx.getString(R.string.delete)
                setColorFilter(ctx.m3Color(com.google.android.material.R.attr.colorOnSurfaceVariant))
            }
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(toggle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            row.addView(del, LinearLayout.LayoutParams(ctx.dp(40), ctx.dp(40)))
            return PhraseHolder(row, keyTv, valTv, toggle, del)
        }

        override fun getItemCount(): Int = filteredPhrases.size

        override fun onBindViewHolder(holder: PhraseHolder, position: Int) {
            val entry = filteredPhrases[position]
            val item = entry.item
            val origIdx = entry.index
            val ctx = holder.row.context
            holder.keyTv.text = "${item.key}  (#${item.order})"
            holder.valTv.text = item.value
            holder.row.setOnClickListener { showAddOrEditPhraseDialog(origIdx, item) }
            holder.toggle.setOnCheckedChangeListener(null)
            holder.toggle.isChecked = item.enabled
            holder.toggle.setOnCheckedChangeListener { _, checked ->
                if (origIdx in allPhrases.indices) {
                    val updated = allPhrases.toMutableList()
                    updated[origIdx] = item.copy(enabled = checked)
                    savePhrases(updated)
                }
            }
            holder.deleteBtn.setOnClickListener {
                MaterialAlertDialogBuilder(ctx)
                    .setMessage(ctx.getString(R.string.user_dict_phrase_delete_confirm, item.key, item.value))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        if (origIdx in allPhrases.indices) {
                            val updated = allPhrases.toMutableList()
                            updated.removeAt(origIdx)
                            savePhrases(updated)
                        }
                    }
                    .show()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_TAB, activeTab)
        outState.putInt(STATE_FILTER, wordFilter.ordinal)
        outState.putInt(STATE_SORT, wordSort.ordinal)
        outState.putString(STATE_QUERY, query)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            activeTab = args.initialTab.coerceIn(0, 1)
        } else {
            activeTab = savedInstanceState.getInt(STATE_TAB, 0).coerceIn(0, 1)
            wordFilter = WordFilter.entries.getOrElse(savedInstanceState.getInt(STATE_FILTER, 0)) { WordFilter.ALL }
            wordSort = WordSort.entries.getOrElse(savedInstanceState.getInt(STATE_SORT, 0)) { WordSort.BOOST }
            query = savedInstanceState.getString(STATE_QUERY, "")
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val ctx = requireContext()
        rootFrame = FrameLayout(ctx)
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        tabLayout = TabLayout(ctx).apply {
            addTab(newTab().setText(R.string.user_dict_tab_learned))
            addTab(newTab().setText(R.string.user_dict_tab_custom_phrases))
            getTabAt(activeTab)?.select()
            addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
                override fun onTabSelected(tab: TabLayout.Tab) {
                    activeTab = tab.position
                    applyTabState()
                }
                override fun onTabUnselected(tab: TabLayout.Tab) {}
                override fun onTabReselected(tab: TabLayout.Tab) {}
            })
        }
        summaryText = TextView(ctx).apply {
            textSize = 13f
            setTextColor(ctx.m3Color(com.google.android.material.R.attr.colorOnSurfaceVariant))
            setPadding(dp(16), dp(10), dp(16), dp(4))
        }

        // Filter chips + Sort chip row (Tab 0 only)
        val chipRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(2), dp(12), dp(2))
        }
        val filterGroup = ChipGroup(ctx).apply {
            isSingleSelection = true
            isSelectionRequired = true
        }
        val chipAll = Chip(ctx).apply {
            id = View.generateViewId()
            setText(R.string.user_dict_filter_all)
            isCheckable = true
            isChecked = wordFilter == WordFilter.ALL
        }
        val chipPersonal = Chip(ctx).apply {
            id = View.generateViewId()
            setText(R.string.user_dict_filter_personal)
            isCheckable = true
            isChecked = wordFilter == WordFilter.PERSONAL
        }
        val chipBoosted = Chip(ctx).apply {
            id = View.generateViewId()
            setText(R.string.user_dict_filter_boosted)
            isCheckable = true
            isChecked = wordFilter == WordFilter.BOOSTED
        }
        filterGroup.addView(chipAll)
        filterGroup.addView(chipPersonal)
        filterGroup.addView(chipBoosted)
        filterGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            wordFilter = when (checkedIds.firstOrNull()) {
                chipPersonal.id -> WordFilter.PERSONAL
                chipBoosted.id -> WordFilter.BOOSTED
                else -> WordFilter.ALL
            }
            applyFilter()
        }
        sortChip = Chip(ctx).apply {
            isCheckable = false
            updateSortChipLabel(this)
            setOnClickListener {
                val labels = arrayOf(
                    ctx.getString(R.string.user_dict_sort_boost),
                    ctx.getString(R.string.user_dict_sort_freq),
                    ctx.getString(R.string.user_dict_sort_recent)
                )
                MaterialAlertDialogBuilder(ctx)
                    .setTitle(R.string.user_dict_sort_title)
                    .setSingleChoiceItems(labels, wordSort.ordinal) { dlg, which ->
                        wordSort = WordSort.entries.getOrElse(which) { WordSort.BOOST }
                        updateSortChipLabel(this)
                        applyFilter()
                        dlg.dismiss()
                    }
                    .show()
            }
        }
        chipRow.addView(filterGroup, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        chipRow.addView(sortChip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = ctx.dp(8)
        })
        filterBar = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            addView(chipRow)
        }

        searchEdit = EditText(ctx).apply {
            id = R.id.user_dict_search_input
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setSingleLine(true)
            if (query.isNotEmpty()) setText(query)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString()?.trim().orEmpty()
                    applyFilter()
                }
            })
        }
        recyclerView = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx)
            clipToPadding = false
            setPadding(0, dp(4), 0, dp(88))
        }
        emptyText = TextView(ctx).apply {
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(ctx.m3Color(com.google.android.material.R.attr.colorOnSurfaceVariant))
            setPadding(dp(32), dp(48), dp(32), dp(48))
        }

        val listBox = FrameLayout(ctx).apply {
            addView(recyclerView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(emptyText, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }

        col.addView(tabLayout, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(summaryText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(filterBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(searchEdit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = ctx.dp(12)
            marginEnd = ctx.dp(12)
        })
        col.addView(listBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        fab = ExtendedFloatingActionButton(ctx).apply {
            setIconResource(R.drawable.ic_baseline_plus_24)
            setOnClickListener {
                if (activeTab == 0) showAddWordDialog() else showAddOrEditPhraseDialog(null, null)
            }
        }
        val baseListBottom = ctx.dp(88)
        val baseFabMargin = ctx.dp(16)
        rootFrame.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        rootFrame.addView(
            fab,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM or Gravity.END
                setMargins(baseFabMargin, baseFabMargin, baseFabMargin, baseFabMargin)
            }
        )
        ViewCompat.setOnApplyWindowInsetsListener(rootFrame) { _, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            fab.updateLayoutParams<FrameLayout.LayoutParams> {
                bottomMargin = baseFabMargin + nav.bottom
            }
            recyclerView.updatePadding(bottom = baseListBottom + nav.bottom)
            insets
        }
        return rootFrame
    }

    private fun updateSortChipLabel(chip: Chip) {
        val ctx = chip.context
        val shortRes = when (wordSort) {
            WordSort.BOOST -> R.string.user_dict_sort_boost_short
            WordSort.FREQ -> R.string.user_dict_sort_freq_short
            WordSort.RECENT -> R.string.user_dict_sort_recent_short
        }
        chip.text = "⇅ ${ctx.getString(shortRes)}"
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        requireActivity().addMenuProvider(object : MenuProvider {
            override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
                menu.item(getString(R.string.user_dict_clear_1h, stats.count1h)) {
                    clearRecent(3_600_000L, R.string.user_dict_clear_1h_done)
                }
                menu.item(getString(R.string.user_dict_clear_24h, stats.count24h)) {
                    clearRecent(86_400_000L, R.string.user_dict_clear_24h_done)
                }
                menu.item(getString(R.string.user_dict_clear_7d, stats.count7d)) {
                    clearRecent(7L * 86_400_000L, R.string.user_dict_clear_7d_done)
                }
                menu.item(R.string.user_dict_clear_all_history) {
                    MaterialAlertDialogBuilder(requireContext())
                        .setMessage(R.string.user_dict_clear_all_history_confirm)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                                NonaEngineManager.clearUserHistory()
                                withContext(Dispatchers.Main) {
                                    loadAll()
                                    Snackbar.make(rootFrame, R.string.user_dict_clear_all_history_done, Snackbar.LENGTH_SHORT).show()
                                }
                            }
                        }
                        .show()
                }
                menu.item(R.string.user_dict_clear_all_words) {
                    MaterialAlertDialogBuilder(requireContext())
                        .setMessage(R.string.user_dict_clear_all_words_confirm)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                                NonaEngineManager.clearUserDict()
                                withContext(Dispatchers.Main) {
                                    loadAll()
                                    Snackbar.make(rootFrame, R.string.user_dict_clear_all_words_done, Snackbar.LENGTH_SHORT).show()
                                }
                            }
                        }
                        .show()
                }
            }

            override fun onMenuItemSelected(menuItem: MenuItem): Boolean = false
        }, viewLifecycleOwner, Lifecycle.State.STARTED)

        applyTabState()
        loadAll()
    }

    private fun clearRecent(windowMs: Long, doneRes: Int) {
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val n = NonaEngineManager.clearRecentLearning(windowMs)
            withContext(Dispatchers.Main) {
                loadAll()
                Snackbar.make(rootFrame, getString(doneRes, n), Snackbar.LENGTH_SHORT).show()
            }
        }
    }

    private fun loadAll() {
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val snap = NonaEngineManager.getUserDictSnapshot()
            val phrases = NonaEngineManager.getCustomPhrases()
            withContext(Dispatchers.Main) {
                if (!isAdded) return@withContext
                stats = snap.stats
                allWords = snap.entries
                allPhrases = phrases
                requireActivity().invalidateMenu()
                applyFilter()
            }
        }
    }

    private fun applyTabState() {
        if (activeTab == 0) {
            filterBar.visibility = View.VISIBLE
            searchEdit.setHint(R.string.user_dict_search_hint)
            fab.setText(R.string.user_dict_add_word)
            recyclerView.adapter = wordAdapter
        } else {
            filterBar.visibility = View.GONE
            searchEdit.setHint(R.string.user_dict_phrases_search_hint)
            fab.setText(R.string.user_dict_add_phrase)
            recyclerView.adapter = phraseAdapter
        }
        applyFilter()
    }

    private fun applyFilter() {
        val ctx = context ?: return
        val q = query.lowercase()
        if (activeTab == 0) {
            summaryText.text = ctx.getString(
                R.string.user_dict_stats_fmt,
                stats.totalUserWords,
                stats.totalBoostedWords,
                stats.count1h
            )
            val base = allWords.asSequence()
                .filter { e ->
                    when (wordFilter) {
                        WordFilter.ALL -> true
                        WordFilter.PERSONAL -> e.isUserWord
                        WordFilter.BOOSTED -> !e.isUserWord
                    }
                }
                .filter { e ->
                    q.isEmpty() || e.word.lowercase().contains(q) || e.pinyin.lowercase().contains(q)
                }
            val comparator = when (wordSort) {
                WordSort.BOOST -> compareByDescending<UserDictEntry> { it.scoreBoostQ1000 }
                    .thenByDescending { it.frequency }
                    .thenByDescending { it.lastUsedMs }
                WordSort.FREQ -> compareByDescending<UserDictEntry> { it.frequency }
                    .thenByDescending { it.scoreBoostQ1000 }
                    .thenByDescending { it.lastUsedMs }
                WordSort.RECENT -> compareByDescending<UserDictEntry> { it.lastUsedMs }
                    .thenByDescending { it.scoreBoostQ1000 }
            }
            filteredWords = base.sortedWith(comparator).toList()
            wordAdapter.notifyDataSetChanged()
            emptyText.visibility = if (filteredWords.isEmpty()) View.VISIBLE else View.GONE
            emptyText.setText(
                when {
                    q.isNotEmpty() -> R.string.user_dict_search_empty
                    wordFilter == WordFilter.BOOSTED -> R.string.user_dict_boosted_empty
                    else -> R.string.user_dict_empty
                }
            )
        } else {
            val enabledCount = allPhrases.count { it.enabled }
            summaryText.text = ctx.getString(R.string.user_dict_phrases_summary_fmt, enabledCount, allPhrases.size)
            filteredPhrases = allPhrases.mapIndexedNotNull { idx, item ->
                if (q.isEmpty() || item.key.lowercase().contains(q) || item.value.lowercase().contains(q)) {
                    IndexedPhrase(idx, item)
                } else {
                    null
                }
            }
            phraseAdapter.notifyDataSetChanged()
            emptyText.visibility = if (filteredPhrases.isEmpty()) View.VISIBLE else View.GONE
            emptyText.setText(if (q.isEmpty()) R.string.user_dict_phrases_empty else R.string.user_dict_search_empty)
        }
    }

    private fun showBoostedWordDetailDialog(e: UserDictEntry) {
        val ctx = requireContext()
        val py = e.pinyin.ifBlank { ctx.getString(R.string.user_dict_default_reading) }
        val msg = ctx.getString(
            R.string.user_dict_detail_stats_fmt,
            py,
            ctx.getString(R.string.user_dict_source_system_detail),
            e.frequency,
            formatBoost(e.scoreBoostQ1000),
            formatRelativeTime(e.lastUsedMs)
        )
        MaterialAlertDialogBuilder(ctx)
            .setTitle(e.word)
            .setMessage(msg)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.user_dict_reset_weight) { _, _ ->
                MaterialAlertDialogBuilder(ctx)
                    .setMessage(ctx.getString(R.string.user_dict_reset_weight_confirm, e.word))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                            NonaEngineManager.forgetHistoryWord(e.word)
                            withContext(Dispatchers.Main) {
                                loadAll()
                                Snackbar.make(rootFrame, ctx.getString(R.string.user_dict_reset_weight_done, e.word), Snackbar.LENGTH_SHORT).show()
                            }
                        }
                    }
                    .show()
            }
            .show()
    }

    private fun showEditWordDialog(existing: UserDictEntry) {
        val ctx = requireContext()
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val statsTv = TextView(ctx).apply {
            textSize = 13f
            setTextColor(ctx.m3Color(com.google.android.material.R.attr.colorOnSurfaceVariant))
            text = ctx.getString(R.string.user_dict_edit_stats_fmt, existing.frequency, formatBoost(existing.scoreBoostQ1000))
            setPadding(0, 0, 0, dp(8))
        }
        val wordIn = TextInputEditText(ctx).apply { setText(existing.word) }
        val wordLayout = TextInputLayout(ctx).apply {
            hint = ctx.getString(R.string.user_dict_word_label)
            addView(wordIn)
        }
        val pyIn = TextInputEditText(ctx).apply { setText(existing.pinyin) }
        val pyLayout = TextInputLayout(ctx).apply {
            hint = ctx.getString(R.string.user_dict_pinyin_label)
            helperText = ctx.getString(R.string.user_dict_pinyin_helper)
            addView(pyIn)
        }
        box.addView(statsTv)
        box.addView(wordLayout)
        box.addView(pyLayout)

        val dlg = MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.user_dict_edit_word)
            .setView(box)
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.user_dict_reset_weight) { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                    NonaEngineManager.forgetHistoryWord(existing.word)
                    withContext(Dispatchers.Main) {
                        loadAll()
                        Snackbar.make(rootFrame, ctx.getString(R.string.user_dict_reset_weight_done, existing.word), Snackbar.LENGTH_SHORT).show()
                    }
                }
            }
            .setPositiveButton(android.R.string.ok, null)
            .show()

        dlg.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val newWord = wordIn.text?.toString()?.trim().orEmpty()
            val newPy = pyIn.text?.toString()?.trim().orEmpty()
            wordLayout.error = null
            pyLayout.error = null
            if (newWord.isEmpty() || newWord.any { it.isISOControl() }) {
                wordLayout.error = ctx.getString(R.string.user_dict_invalid_word)
                return@setOnClickListener
            }
            if (newPy.isEmpty()) {
                pyLayout.error = ctx.getString(R.string.user_dict_invalid_pinyin)
                return@setOnClickListener
            }
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                val ok = NonaEngineManager.addUserWord(newPy, newWord)
                if (ok && (newWord != existing.word || newPy != existing.pinyin) && existing.pinyin.isNotBlank()) {
                    NonaEngineManager.removeUserWord(existing.pinyin, existing.word)
                }
                withContext(Dispatchers.Main) {
                    if (ok) {
                        dlg.dismiss()
                        loadAll()
                    } else {
                        pyLayout.error = ctx.getString(R.string.user_dict_invalid_pinyin)
                    }
                }
            }
        }
    }

    private fun showAddWordDialog() {
        val ctx = requireContext()
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val wordIn = TextInputEditText(ctx)
        val wordLayout = TextInputLayout(ctx).apply {
            hint = ctx.getString(R.string.user_dict_word_label)
            addView(wordIn)
        }
        val pyIn = TextInputEditText(ctx)
        val pyLayout = TextInputLayout(ctx).apply {
            hint = ctx.getString(R.string.user_dict_pinyin_label)
            helperText = ctx.getString(R.string.user_dict_pinyin_helper)
            addView(pyIn)
        }
        box.addView(wordLayout)
        box.addView(pyLayout)

        val dlg = MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.user_dict_add_word)
            .setView(box)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok, null)
            .show()

        dlg.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val word = wordIn.text?.toString()?.trim().orEmpty()
            val py = pyIn.text?.toString()?.trim().orEmpty()
            wordLayout.error = null
            pyLayout.error = null
            if (word.isEmpty() || word.any { it.isISOControl() }) {
                wordLayout.error = ctx.getString(R.string.user_dict_invalid_word)
                return@setOnClickListener
            }
            if (py.isEmpty()) {
                pyLayout.error = ctx.getString(R.string.user_dict_invalid_pinyin)
                return@setOnClickListener
            }
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                val ok = NonaEngineManager.addUserWord(py, word)
                withContext(Dispatchers.Main) {
                    if (ok) {
                        dlg.dismiss()
                        loadAll()
                    } else {
                        pyLayout.error = ctx.getString(R.string.user_dict_invalid_pinyin)
                    }
                }
            }
        }
    }

    private fun showAddOrEditPhraseDialog(existingIdx: Int?, existing: CustomPhraseItem?) {
        val ctx = requireContext()
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val keyIn = TextInputEditText(ctx).apply { setText(existing?.key.orEmpty()) }
        val keyLayout = TextInputLayout(ctx).apply {
            hint = ctx.getString(R.string.user_dict_phrase_key_label)
            helperText = ctx.getString(R.string.user_dict_phrase_key_helper)
            addView(keyIn)
        }
        val ordIn = TextInputEditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText((existing?.order ?: 1).toString())
        }
        val ordLayout = TextInputLayout(ctx).apply {
            hint = ctx.getString(R.string.user_dict_phrase_order_label)
            addView(ordIn)
        }
        val valIn = TextInputEditText(ctx).apply { setText(existing?.value.orEmpty()) }
        val valLayout = TextInputLayout(ctx).apply {
            hint = ctx.getString(R.string.user_dict_phrase_value_label)
            addView(valIn)
        }
        box.addView(keyLayout)
        box.addView(ordLayout)
        box.addView(valLayout)

        val dlg = MaterialAlertDialogBuilder(ctx)
            .setTitle(if (existing == null) R.string.user_dict_add_phrase else R.string.user_dict_edit_phrase)
            .setView(box)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok, null)
            .show()

        dlg.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val key = keyIn.text?.toString()?.filterNot { it.isWhitespace() }?.lowercase().orEmpty()
            val ordRaw = ordIn.text?.toString()?.trim().orEmpty()
            val ord = ordRaw.toIntOrNull()
            val value = valIn.text?.toString().orEmpty()
            keyLayout.error = null
            ordLayout.error = null
            valLayout.error = null
            if (key.isEmpty()) {
                keyLayout.error = ctx.getString(R.string.user_dict_phrase_key_helper)
                return@setOnClickListener
            }
            if (ord == null || ord !in 1..20) {
                ordLayout.error = ctx.getString(R.string.invalid_value)
                return@setOnClickListener
            }
            if (value.isEmpty()) {
                valLayout.error = ctx.getString(R.string.user_dict_invalid_word)
                return@setOnClickListener
            }
            val item = CustomPhraseItem(key, ord, existing?.enabled ?: true, value)
            val updated = if (existingIdx == null || existingIdx !in allPhrases.indices) {
                allPhrases + item
            } else {
                allPhrases.toMutableList().apply { set(existingIdx, item) }
            }
            dlg.dismiss()
            savePhrases(updated)
        }
    }

    private fun savePhrases(updated: List<CustomPhraseItem>) {
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            NonaEngineManager.setCustomPhrases(updated)
            withContext(Dispatchers.Main) { loadAll() }
        }
    }

    companion object {
        private const val STATE_TAB = "state_tab"
        private const val STATE_FILTER = "state_filter"
        private const val STATE_SORT = "state_sort"
        private const val STATE_QUERY = "state_query"
    }
}
