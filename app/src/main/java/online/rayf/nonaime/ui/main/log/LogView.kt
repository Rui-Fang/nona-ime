/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.ui.main.log

import android.content.Context
import android.util.AttributeSet
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import androidx.core.text.buildSpannedString
import androidx.core.text.color
import androidx.core.view.updatePadding
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import online.rayf.nonaime.R
import online.rayf.nonaime.utils.Logcat
import online.rayf.nonaime.utils.m3Color

class LogView @JvmOverloads constructor(context: Context, attributeSet: AttributeSet? = null) :
    HorizontalScrollView(context, attributeSet) {

    private var logcat: Logcat? = null
    private val logAdapter = LogAdapter()

    private val rv = RecyclerView(context).apply {
        adapter = logAdapter
        layoutManager = LinearLayoutManager(context)
    }

    init {
        addView(rv, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    override fun onDetachedFromWindow() {
        logcat?.shutdownLogFlow()
        super.onDetachedFromWindow()
    }

    fun append(content: String) {
        logAdapter.append(buildSpannedString {
            color(context.m3Color(com.google.android.material.R.attr.colorOnSurface)) { append(content) }
        })
    }

    fun setLogcat(logcat: Logcat) {
        this.logcat = logcat
        logcat.initLogFlow()
        logcat.logFlow.onEach { line ->
            val color = context.m3Color(
                when (line.firstOrNull()) {
                    'V' -> R.attr.colorLogVerbose
                    'D' -> R.attr.colorLogDebug
                    'I' -> R.attr.colorLogInfo
                    'W' -> R.attr.colorLogWarning
                    'E' -> R.attr.colorLogError
                    'F' -> R.attr.colorLogFatal
                    else -> com.google.android.material.R.attr.colorOnSurface
                }
            )
            logAdapter.append(buildSpannedString { color(color) { append(line) } })
        }.launchIn(findViewTreeLifecycleOwner()!!.lifecycleScope)
    }

    val currentLog: String get() = logAdapter.fullLogString()

    fun clear() = logAdapter.clear()

    fun setBottomPadding(padding: Int) {
        rv.clipToPadding = false
        rv.updatePadding(bottom = padding)
    }
}
