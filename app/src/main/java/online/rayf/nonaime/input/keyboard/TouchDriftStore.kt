/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Nona IME Contributors
 */
package online.rayf.nonaime.input.keyboard

import android.content.Context
import androidx.core.os.UserManagerCompat
import timber.log.Timber
import java.io.File
import java.util.concurrent.Executors

/**
 * Process-wide offline persistence manager for [TouchDriftModel].
 * Stores compact normalized per-key Gaussians (`nona_user/touch_bias_v1.dat`, ~1–3 KB)
 * strictly inside unlocked credential-encrypted app storage, flushed asynchronously on IO thread.
 */
object TouchDriftStore {

    private const val FILE_NAME = "touch_bias_v1.dat"
    private const val AUTO_FLUSH_UPDATES = 20

    val model = TouchDriftModel()

    @Volatile
    private var loadedUnlocked: Boolean = false
    private val ioLock = Any()
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nona-touch-bias-io").apply { isDaemon = true }
    }

    private fun biasFile(context: Context): File =
        File(File(context.applicationContext.filesDir, "nona_user"), FILE_NAME)

    fun ensureLoadedAsync(context: Context) {
        if (loadedUnlocked) return
        val app = context.applicationContext
        ioExecutor.execute { ensureLoaded(app) }
    }

    fun ensureLoaded(context: Context) {
        if (loadedUnlocked || !UserManagerCompat.isUserUnlocked(context)) return
        synchronized(ioLock) {
            if (loadedUnlocked || !UserManagerCompat.isUserUnlocked(context)) return
            val f = biasFile(context)
            if (f.isFile) {
                runCatching {
                    val ok = model.deserialize(f.readText())
                    if (ok) {
                        val st = model.stats()
                        Timber.i(
                            "Loaded persistent touch-bias memory: %d samples across %d keys",
                            st.totalSamples,
                            st.learnedKeys
                        )
                    }
                }.onFailure { e ->
                    Timber.w(e, "Ignoring unreadable touch-bias file")
                }
            }
            loadedUnlocked = true
        }
    }

    fun maybePersistAsync(context: Context) {
        if (model.pendingDirtyUpdates() >= AUTO_FLUSH_UPDATES) {
            flushAsync(context)
        }
    }

    fun flushAsync(context: Context) {
        if (model.pendingDirtyUpdates() <= 0 || !UserManagerCompat.isUserUnlocked(context)) return
        val appCtx = context.applicationContext
        ioExecutor.execute {
            if (model.pendingDirtyUpdates() <= 0) return@execute
            synchronized(ioLock) {
                runCatching {
                    val f = biasFile(appCtx)
                    f.parentFile?.mkdirs()
                    val payload = model.serialize()
                    val tmp = File(f.parentFile, "$FILE_NAME.tmp")
                    tmp.writeText(payload)
                    if (!tmp.renameTo(f)) {
                        tmp.copyTo(f, overwrite = true)
                        tmp.delete()
                    }
                    model.markPersisted()
                }.onFailure { e ->
                    Timber.w(e, "Failed to persist touch-bias memory")
                }
            }
        }
    }

    fun clearAndPersist(context: Context) {
        model.resetBias(null)
        if (!UserManagerCompat.isUserUnlocked(context)) return
        val appCtx = context.applicationContext
        ioExecutor.execute {
            synchronized(ioLock) {
                runCatching {
                    biasFile(appCtx).delete()
                    File(biasFile(appCtx).parentFile, "$FILE_NAME.tmp").delete()
                }
            }
        }
    }
}
