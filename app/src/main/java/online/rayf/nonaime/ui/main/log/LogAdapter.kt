/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.ui.main.log

import android.graphics.Typeface
import android.os.Build
import android.view.ViewGroup
import android.view.ViewGroup.MarginLayoutParams
import android.view.textclassifier.TextClassifier
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import online.rayf.nonaime.utils.dp

class LogAdapter(private val entries: ArrayList<CharSequence> = ArrayList()) :
    RecyclerView.Adapter<LogAdapter.Holder>() {

    inner class Holder(val textView: TextView) : RecyclerView.ViewHolder(textView)

    fun append(line: CharSequence) {
        if (entries.size >= MAX_ENTRIES) {
            val drop = MAX_ENTRIES / 10
            entries.subList(0, drop).clear()
            notifyItemRangeRemoved(0, drop)
        }
        val size = entries.size
        entries.add(line)
        notifyItemInserted(size)
    }

    companion object {
        private const val MAX_ENTRIES = 10_000
    }

    fun clear() {
        val size = entries.size
        entries.clear()
        notifyItemRangeRemoved(0, size)
    }

    fun fullLogString(): String = entries.joinToString("\n")

    override fun getItemCount(): Int = entries.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(
        TextView(parent.context).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                setTextClassifier(TextClassifier.NO_OP)
            }
            layoutParams = MarginLayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
            }
        }
    )

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.textView.text = entries[position]
    }
}
