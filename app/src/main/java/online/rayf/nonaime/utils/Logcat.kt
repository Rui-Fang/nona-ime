/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.utils

import android.os.Process
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.cancellable
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import online.rayf.nonaime.BuildConfig
import online.rayf.nonaime.R
import timber.log.Timber

class VerboseTree : Timber.DebugTree() {
    override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
        super.log(priority, "[${Thread.currentThread().name}] $tag", message, t)
    }
}

class ConciseTree : Timber.Tree() {
    override fun isLoggable(tag: String?, priority: Int): Boolean = priority >= Log.INFO

    override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
        if (priority < Log.INFO) return
        Log.println(priority, "[${Thread.currentThread().name}]", message)
    }
}

fun Timber.Forest.setupForest(verbose: Boolean) {
    if (treeCount > 0) {
        uprootAll()
    }
    plant(if (BuildConfig.DEBUG || verbose) VerboseTree() else ConciseTree())
}

class Logcat(val pid: Int? = Process.myPid()) : CoroutineScope by CoroutineScope(Dispatchers.IO) {

    private var process: java.lang.Process? = null
    private var emittingJob: Job? = null
    private val flow = MutableSharedFlow<String>()

    val logFlow: SharedFlow<String> by lazy { flow.asSharedFlow() }

    fun initLogFlow() =
        if (process != null) {
            errorState(R.string.exception_logcat_created)
        } else {
            launch {
                runCatching {
                    Runtime.getRuntime()
                        .exec(arrayOf("logcat", pid?.let { "--pid=$it" } ?: "", "-v", "brief"))
                        .also { process = it }
                        .inputStream
                        .bufferedReader()
                        .lineSequence()
                        .asFlow()
                        .flowOn(Dispatchers.IO)
                        .cancellable()
                        .collect { flow.emit(it) }
                }
            }.also { emittingJob = it }
        }

    fun shutdownLogFlow() {
        process?.destroy()
        emittingJob?.cancel()
    }
}
