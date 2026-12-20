/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Nona IME Contributors
 */
package online.rayf.nonaime.ui.common

import android.content.Context
import android.view.Gravity
import android.widget.LinearLayout
import androidx.annotation.StringRes
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import online.rayf.nonaime.R
import online.rayf.nonaime.utils.dp

fun CoroutineScope.withLoadingDialog(
    context: Context,
    @StringRes title: Int = R.string.loading,
    threshold: Long = 200L,
    action: suspend () -> Unit
): Job = launch {
    val container = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(context.dp(24), context.dp(20), context.dp(24), context.dp(12))
        addView(
            LinearProgressIndicator(context).apply { isIndeterminate = true },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
    }
    val dialog = MaterialAlertDialogBuilder(context)
        .setTitle(title)
        .setView(container)
        .setCancelable(false)
        .create()
    val showJob = launch {
        delay(threshold)
        runCatching { dialog.show() }
    }
    try {
        action()
    } finally {
        showJob.cancel()
        if (dialog.isShowing) {
            runCatching { dialog.dismiss() }
        }
    }
}
