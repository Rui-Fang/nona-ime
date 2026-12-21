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

    @Volatile
    private var process: java.lang.Process? = null
    @Volatile
    private var shutdownRequested: Boolean = false
    private var emittingJob: Job? = null
    private val flow = MutableSharedFlow<String>()

    val logFlow: SharedFlow<String> by lazy { flow.asSharedFlow() }

    fun initLogFlow() =
        if (process != null) {
            errorState(R.string.exception_logcat_created)
        } else {
            shutdownRequested = false
            launch {
                runCatching {
                    val cmd = buildList {
                        add("logcat")
                        if (pid != null && pid > 0) add("--pid=$pid")
                        add("-v")
                        add("brief")
                    }.toTypedArray()
                    val proc = Runtime.getRuntime().exec(cmd)
                    process = proc
                    if (shutdownRequested) {
                        proc.destroy()
                        return@runCatching
                    }
                    proc.inputStream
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
        shutdownRequested = true
        process?.destroy()
        process = null
        emittingJob?.cancel()
    }
}
