package org.fcitx.fcitx5.android.ui.main.settings

import android.os.Bundle
import android.text.Editable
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
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.MenuProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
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
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.engine.CustomPhraseItem
import org.fcitx.fcitx5.android.engine.NonaEngineManager
import org.fcitx.fcitx5.android.engine.UserDictEntry
import org.fcitx.fcitx5.android.engine.UserDictStats
import org.fcitx.fcitx5.android.utils.item
import org.fcitx.fcitx5.android.utils.m3Color
import splitties.dimensions.dp

/**
 * Native Material 3 2-Tab Personal Dictionary & Custom Phrases Manager,
 * backed directly by Rust `nona-user` WAL (`NonaEngineManager`).
 */
class UserDictionaryManagerFragment : Fragment() {

    private var activeTab = 0
    private var query = ""
    private var stats = UserDictStats()
    private var allWords: List<UserDictEntry> = emptyList()
    private var filteredWords: List<UserDictEntry> = emptyList()
    private var allPhrases: List<CustomPhraseItem> = emptyList()
    private var filteredPhrases: List<CustomPhraseItem> = emptyList()

    private lateinit var rootFrame: FrameLayout
    private lateinit var summaryText: TextView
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

    private val wordAdapter = object : RecyclerView.Adapter<WordHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): WordHolder {
            val ctx = parent.context
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(10), dp(8), dp(10))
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
                background = null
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
            val boostSign = if (e.scoreBoostQ1000 >= 0) "+" else ""
            val boostStr = String.format("%s%.2f", boostSign, e.scoreBoostQ1000 / 1000.0)
            val py = e.pinyin.ifBlank { "历史调频" }
            holder.metaTv.text = "$py · ${ctx.getString(R.string.user_dict_freq_fmt, e.frequency)} · $boostStr"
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
                background = null
                setColorFilter(ctx.m3Color(com.google.android.material.R.attr.colorOnSurfaceVariant))
            }
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(toggle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            row.addView(del, LinearLayout.LayoutParams(ctx.dp(40), ctx.dp(40)))
            return PhraseHolder(row, keyTv, valTv, toggle, del)
        }

        override fun getItemCount(): Int = filteredPhrases.size

        override fun onBindViewHolder(holder: PhraseHolder, position: Int) {
            val item = filteredPhrases[position]
            val ctx = holder.row.context
            holder.keyTv.text = "${item.key}  (#${item.order})"
            holder.valTv.text = item.value
            holder.row.setOnClickListener { showAddOrEditPhraseDialog(item) }
            holder.toggle.setOnCheckedChangeListener(null)
            holder.toggle.isChecked = item.enabled
            holder.toggle.setOnCheckedChangeListener { _, checked ->
                val updated = allPhrases.map {
                    if (it == item) it.copy(enabled = checked) else it
                }
                savePhrases(updated)
            }
            holder.deleteBtn.setOnClickListener {
                MaterialAlertDialogBuilder(ctx)
                    .setMessage(ctx.getString(R.string.user_dict_phrase_delete_confirm, item.key, item.value))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        savePhrases(allPhrases.filterNot { it == item })
                    }
                    .show()
            }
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

        val tabs = TabLayout(ctx).apply {
            addTab(newTab().setText("个人词条"))
            addTab(newTab().setText("自定义短语"))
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
            setPadding(dp(16), dp(10), dp(16), dp(6))
        }
        searchEdit = EditText(ctx).apply {
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setSingleLine(true)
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

        col.addView(tabs, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(summaryText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(searchEdit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = ctx.dp(12)
            marginEnd = ctx.dp(12)
        })
        col.addView(listBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        fab = ExtendedFloatingActionButton(ctx).apply {
            setIconResource(R.drawable.ic_baseline_plus_24)
            setOnClickListener {
                if (activeTab == 0) showAddWordDialog() else showAddOrEditPhraseDialog(null)
            }
        }
        rootFrame.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        rootFrame.addView(
            fab,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM or Gravity.END
                setMargins(ctx.dp(16), ctx.dp(16), ctx.dp(16), ctx.dp(16))
            }
        )
        ViewCompat.setOnApplyWindowInsetsListener(fab) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            (v.layoutParams as FrameLayout.LayoutParams).bottomMargin = ctx.dp(16) + nav.bottom
            insets
        }
        return rootFrame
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
                            lifecycleScope.launch(Dispatchers.IO) {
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
                            lifecycleScope.launch(Dispatchers.IO) {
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
        val ctx = context ?: return
        if (activeTab == 0) {
            searchEdit.setHint(R.string.user_dict_search_hint)
            fab.setText(R.string.user_dict_add_word)
            recyclerView.adapter = wordAdapter
        } else {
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
            summaryText.text = "自造词 ${stats.totalUserWords} · 历史调频 ${stats.totalBoostedWords} · 近 1h ${stats.count1h} / 24h ${stats.count24h}"
            filteredWords = if (q.isEmpty()) allWords else allWords.filter {
                it.word.lowercase().contains(q) || it.pinyin.lowercase().contains(q)
            }
            wordAdapter.notifyDataSetChanged()
            emptyText.visibility = if (filteredWords.isEmpty()) View.VISIBLE else View.GONE
            emptyText.setText(if (q.isEmpty()) R.string.user_dict_empty else R.string.user_dict_search_empty)
        } else {
            val enabledCount = allPhrases.count { it.enabled }
            summaryText.text = ctx.getString(R.string.user_dict_phrases_summary_fmt, enabledCount, allPhrases.size)
            filteredPhrases = if (q.isEmpty()) allPhrases else allPhrases.filter {
                it.key.lowercase().contains(q) || it.value.lowercase().contains(q)
            }
            phraseAdapter.notifyDataSetChanged()
            emptyText.visibility = if (filteredPhrases.isEmpty()) View.VISIBLE else View.GONE
            emptyText.setText(if (q.isEmpty()) R.string.user_dict_phrases_empty else R.string.user_dict_search_empty)
        }
    }

    private fun showAddWordDialog() {
        val ctx = requireContext()
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val wordIn = TextInputEditText(ctx).apply { hint = ctx.getString(R.string.user_dict_word_label) }
        val pyIn = TextInputEditText(ctx).apply { hint = ctx.getString(R.string.user_dict_pinyin_helper) }
        box.addView(TextInputLayout(ctx).apply { addView(wordIn) })
        box.addView(TextInputLayout(ctx).apply { addView(pyIn) })

        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.user_dict_add_word)
            .setView(box)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val word = wordIn.text?.toString()?.trim().orEmpty()
                val py = pyIn.text?.toString()?.trim().orEmpty()
                if (word.isEmpty() || py.isEmpty()) return@setPositiveButton
                lifecycleScope.launch(Dispatchers.IO) {
                    val ok = NonaEngineManager.addUserWord(py, word)
                    withContext(Dispatchers.Main) {
                        if (ok) loadAll() else Snackbar.make(rootFrame, R.string.user_dict_invalid_pinyin, Snackbar.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }

    private fun showAddOrEditPhraseDialog(existing: CustomPhraseItem?) {
        val ctx = requireContext()
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val keyIn = TextInputEditText(ctx).apply {
            hint = ctx.getString(R.string.user_dict_phrase_key_label)
            setText(existing?.key.orEmpty())
        }
        val ordIn = TextInputEditText(ctx).apply {
            hint = ctx.getString(R.string.user_dict_phrase_order_label)
            setText((existing?.order ?: 1).toString())
        }
        val valIn = TextInputEditText(ctx).apply {
            hint = ctx.getString(R.string.user_dict_phrase_value_label)
            setText(existing?.value.orEmpty())
        }
        box.addView(TextInputLayout(ctx).apply { addView(keyIn) })
        box.addView(TextInputLayout(ctx).apply { addView(ordIn) })
        box.addView(TextInputLayout(ctx).apply { addView(valIn) })

        MaterialAlertDialogBuilder(ctx)
            .setTitle(if (existing == null) R.string.user_dict_add_phrase else R.string.user_dict_edit_phrase)
            .setView(box)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val key = keyIn.text?.toString()?.filterNot { it.isWhitespace() }?.lowercase().orEmpty()
                val ord = ordIn.text?.toString()?.trim()?.toIntOrNull()?.coerceIn(1, 20) ?: 1
                val value = valIn.text?.toString().orEmpty()
                if (key.isEmpty() || value.isEmpty()) return@setPositiveButton
                val item = CustomPhraseItem(key, ord, existing?.enabled ?: true, value)
                val updated = if (existing == null) {
                    allPhrases + item
                } else {
                    allPhrases.map { if (it == existing) item else it }
                }
                savePhrases(updated)
            }
            .show()
    }

    private fun savePhrases(updated: List<CustomPhraseItem>) {
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            NonaEngineManager.setCustomPhrases(updated)
            withContext(Dispatchers.Main) { loadAll() }
        }
    }
}
