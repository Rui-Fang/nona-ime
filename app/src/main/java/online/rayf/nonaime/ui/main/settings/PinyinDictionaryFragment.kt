package online.rayf.nonaime.ui.main.settings

import android.net.Uri
import android.os.Bundle
import android.text.format.Formatter
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.rayf.nonaime.R
import online.rayf.nonaime.engine.ExternalDictMeta
import online.rayf.nonaime.engine.NonaEngineManager
import online.rayf.nonaime.ui.common.withLoadingDialog
import online.rayf.nonaime.utils.m3BorderlessRipple
import online.rayf.nonaime.utils.m3Color
import online.rayf.nonaime.utils.queryFileName
import online.rayf.nonaime.utils.dp
import java.io.File

/**
 * Native Material 3 External Dictionary Manager (.ndict).
 * Supports on-device Rust compilation from Rime `.dict.yaml`/`.zip`, Sogou `.scel`,
 * legacy `.dict`, TSV `.txt`, or precompiled `.ndict` slices, plus live toggle and removal.
 */
class PinyinDictionaryFragment : Fragment() {

    private lateinit var importLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var rootView: FrameLayout
    private lateinit var recyclerView: RecyclerView
    private lateinit var emptyView: TextView
    private var entries: List<ExternalDictMeta> = emptyList()

    private class Holder(
        val container: LinearLayout,
        val title: TextView,
        val subtitle: TextView,
        val toggle: MaterialSwitch,
        val deleteBtn: ImageButton
    ) : RecyclerView.ViewHolder(container)

    private val adapter = object : RecyclerView.Adapter<Holder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val ctx = parent.context
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(12), dp(8), dp(12))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val textCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
            }
            val title = TextView(ctx).apply {
                textSize = 16f
                setTextColor(ctx.m3Color(com.google.android.material.R.attr.colorOnSurface))
            }
            val subtitle = TextView(ctx).apply {
                textSize = 13f
                setTextColor(ctx.m3Color(com.google.android.material.R.attr.colorOnSurfaceVariant))
            }
            textCol.addView(title)
            textCol.addView(subtitle)

            val toggle = MaterialSwitch(ctx)
            val deleteBtn = ImageButton(ctx).apply {
                setImageResource(R.drawable.ic_baseline_delete_24)
                background = ctx.m3BorderlessRipple(20f)
                contentDescription = ctx.getString(R.string.delete)
                setColorFilter(ctx.m3Color(com.google.android.material.R.attr.colorOnSurfaceVariant))
            }
            row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(toggle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = ctx.dp(4)
            })
            row.addView(deleteBtn, LinearLayout.LayoutParams(ctx.dp(40), ctx.dp(40)))
            return Holder(row, title, subtitle, toggle, deleteBtn)
        }

        override fun getItemCount(): Int = entries.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = entries[position]
            val ctx = holder.container.context
            holder.title.text = item.name
            val sizeStr = Formatter.formatShortFileSize(ctx, item.sizeBytes)
            holder.subtitle.text = ctx.getString(R.string.external_dict_meta_fmt, item.entryCount, sizeStr)
            holder.toggle.setOnCheckedChangeListener(null)
            holder.toggle.isChecked = item.enabled
            holder.toggle.setOnCheckedChangeListener { _, checked ->
                viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                    NonaEngineManager.setExternalDictEnabled(ctx.applicationContext, item.id, checked)
                    withContext(Dispatchers.Main) { reloadList() }
                }
            }
            holder.deleteBtn.setOnClickListener {
                MaterialAlertDialogBuilder(ctx)
                    .setTitle(R.string.delete)
                    .setMessage(item.name)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                            NonaEngineManager.deleteExternalDict(ctx.applicationContext, item.id)
                            withContext(Dispatchers.Main) { reloadList() }
                        }
                    }
                    .show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        importLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importUri(uri)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val ctx = requireContext()
        rootView = FrameLayout(ctx)
        recyclerView = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx)
            adapter = this@PinyinDictionaryFragment.adapter
            clipToPadding = false
            setPadding(0, dp(8), 0, dp(88))
        }
        emptyView = TextView(ctx).apply {
            setText(R.string.external_dicts_empty)
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(ctx.m3Color(com.google.android.material.R.attr.colorOnSurfaceVariant))
            setPadding(dp(32), dp(48), dp(32), dp(48))
        }
        val fab = FloatingActionButton(ctx).apply {
            setImageResource(R.drawable.ic_baseline_plus_24)
            contentDescription = ctx.getString(R.string.add)
            setOnClickListener {
                importLauncher.launch(arrayOf("*/*"))
            }
        }
        val baseListBottom = ctx.dp(88)
        val baseFabMargin = ctx.dp(16)
        rootView.addView(recyclerView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        rootView.addView(emptyView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        rootView.addView(
            fab,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM or Gravity.END
                setMargins(baseFabMargin, baseFabMargin, baseFabMargin, baseFabMargin)
            }
        )
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { _, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            fab.updateLayoutParams<FrameLayout.LayoutParams> {
                bottomMargin = baseFabMargin + nav.bottom
            }
            recyclerView.updatePadding(bottom = baseListBottom + nav.bottom)
            insets
        }
        return rootView
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        reloadList()
        val pendingUri = arguments?.getString("uri")
        if (!pendingUri.isNullOrEmpty()) {
            arguments?.remove("uri")
            promptAndImportExternalUri(Uri.parse(pendingUri))
        }
    }

    private fun promptAndImportExternalUri(uri: Uri) {
        val ctx = requireContext()
        // Reject file:// URIs pointing inside this app's own private data directory
        if (uri.scheme.equals("file", ignoreCase = true)) {
            val rawPath = uri.path ?: return
            val insideData = runCatching {
                val dataRoot = File(ctx.applicationInfo.dataDir).canonicalPath
                val target = File(rawPath).canonicalPath
                target == dataRoot || target.startsWith(dataRoot + File.separator)
            }.getOrDefault(true)
            if (insideData) return
        }
        val displayName = ctx.contentResolver.queryFileName(uri)
            ?: uri.lastPathSegment?.substringAfterLast('/')
            ?: uri.toString()
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.external_dicts_title)
            .setMessage(ctx.getString(R.string.external_dict_import_confirm_fmt, displayName))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ -> importUri(uri) }
            .show()
    }

    private fun reloadList() {
        val ctx = context ?: return
        val appCtx = ctx.applicationContext
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val loaded = NonaEngineManager.listExternalDicts(appCtx)
            withContext(Dispatchers.Main) {
                if (!isAdded) return@withContext
                entries = loaded
                adapter.notifyDataSetChanged()
                emptyView.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
            }
        }
    }

    private fun importUri(uri: Uri) {
        val ctx = requireContext()
        val cr = ctx.contentResolver
        viewLifecycleOwner.lifecycleScope.withLoadingDialog(ctx, R.string.external_dict_compiling) {
            val fileName = cr.queryFileName(uri)
                ?: uri.lastPathSegment?.substringAfterLast('/')
                ?: "imported.dict.yaml"
            val result = withContext(Dispatchers.IO) {
                cr.openInputStream(uri)?.use { stream ->
                    NonaEngineManager.importExternalDict(ctx.applicationContext, fileName, stream)
                } ?: Result.failure(IllegalStateException("Cannot open input stream"))
            }
            result.onSuccess { meta ->
                reloadList()
                Snackbar.make(
                    rootView,
                    getString(R.string.external_dict_imported_fmt, meta.name, meta.entryCount),
                    Snackbar.LENGTH_LONG
                ).show()
            }.onFailure { err ->
                Snackbar.make(
                    rootView,
                    "${getString(R.string.external_dict_import_failed)}: ${err.localizedMessage ?: ""}",
                    Snackbar.LENGTH_LONG
                ).show()
            }
        }
    }
}
