/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.data.clipboard

import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.room.Room
import androidx.room.withTransaction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import online.rayf.nonaime.data.clipboard.db.ClipboardDao
import online.rayf.nonaime.data.clipboard.db.ClipboardDatabase
import online.rayf.nonaime.data.clipboard.db.ClipboardEntry
import online.rayf.nonaime.data.prefs.NonaPrefs
import online.rayf.nonaime.data.prefs.Pref
import online.rayf.nonaime.utils.WeakHashSet
import online.rayf.nonaime.utils.appContext
import online.rayf.nonaime.utils.clipboardManager
import timber.log.Timber

object ClipboardManager : ClipboardManager.OnPrimaryClipChangedListener,
    CoroutineScope by CoroutineScope(SupervisorJob() + Dispatchers.Default) {

    private lateinit var clbDb: ClipboardDatabase
    private lateinit var clbDao: ClipboardDao

    fun interface OnClipboardUpdateListener {
        fun onUpdate(entry: ClipboardEntry)
    }

    private val systemClipboard by lazy { appContext.clipboardManager }
    private val mutex = Mutex()

    var itemCount: Int = 0
        private set

    private suspend fun updateItemCount() {
        itemCount = clbDao.itemCount()
    }

    private val onUpdateListeners = WeakHashSet<OnClipboardUpdateListener>()
    var transformer: ((String) -> String)? = null

    fun addOnUpdateListener(listener: OnClipboardUpdateListener) {
        onUpdateListeners.add(listener)
    }

    fun removeOnUpdateListener(listener: OnClipboardUpdateListener) {
        onUpdateListeners.remove(listener)
    }

    private val enabledPref get() = NonaPrefs.getInstance().clipboard.clipboardListening
    private val limitPref get() = NonaPrefs.getInstance().clipboard.clipboardHistoryLimit

    private val enabledListener = Pref.OnChangeListener<Boolean> { _, value ->
        if (value) {
            systemClipboard.addPrimaryClipChangedListener(this)
        } else {
            systemClipboard.removePrimaryClipChangedListener(this)
            clearLastEntry()
        }
    }

    private val limitListener = Pref.OnChangeListener<Int> { _, _ ->
        launch { removeOutdated() }
    }

    @Volatile
    var lastEntry: ClipboardEntry? = null

    fun clearLastEntry() {
        lastEntry = null
    }

    private fun updateLastEntry(entry: ClipboardEntry) {
        lastEntry = entry
        onUpdateListeners.forEach { it.onUpdate(entry) }
    }

    fun init(context: Context) {
        clbDb = Room
            .databaseBuilder(context, ClipboardDatabase::class.java, "clbdb")
            .fallbackToDestructiveMigrationOnDowngrade(dropAllTables = true)
            .build()
        clbDao = clbDb.clipboardDao()
        enabledListener.onChange(enabledPref.key, enabledPref.getValue())
        enabledPref.registerOnChangeListener(enabledListener)
        limitListener.onChange(limitPref.key, limitPref.getValue())
        limitPref.registerOnChangeListener(limitListener)
        launch { updateItemCount() }
    }

    suspend fun get(id: Int) = clbDao.get(id)
    suspend fun haveUnpinned() = clbDao.haveUnpinned()
    suspend fun getAllEntriesList() = clbDao.getAllEntriesList()
    suspend fun pin(id: Int) = clbDao.updatePinStatus(id, true)
    suspend fun unpin(id: Int) = clbDao.updatePinStatus(id, false)

    suspend fun updateText(id: Int, text: String) {
        lastEntry?.let {
            if (id == it.id) updateLastEntry(it.copy(text = text))
        }
        clbDao.updateText(id, text)
    }

    suspend fun delete(id: Int) {
        if (lastEntry?.id == id) clearLastEntry()
        clbDao.markAsDeleted(id)
        updateItemCount()
    }

    suspend fun deleteAll(skipPinned: Boolean = true): IntArray {
        val ids = if (skipPinned) clbDao.findUnpinnedIds() else clbDao.findAllIds()
        val currentLast = lastEntry
        if (currentLast != null && (!skipPinned || !currentLast.pinned || currentLast.id in ids)) {
            clearLastEntry()
        }
        clbDao.markAsDeleted(*ids)
        updateItemCount()
        return ids
    }

    suspend fun undoDelete(vararg ids: Int) {
        clbDao.undoDelete(*ids)
        updateItemCount()
    }

    suspend fun realDelete() = clbDao.realDelete()

    suspend fun nukeTable() {
        withContext(coroutineContext) {
            clearLastEntry()
            clbDb.clearAllTables()
            updateItemCount()
        }
    }

    private var lastClipTimestamp = -1L
    private var lastClipHash = 0

    override fun onPrimaryClipChanged() {
        val clip = systemClipboard.primaryClip ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val timestamp = clip.description.timestamp
            if (timestamp == lastClipTimestamp) return
            lastClipTimestamp = timestamp
        } else {
            val timestamp = System.currentTimeMillis()
            val hash = clip.hashCode()
            if (timestamp - lastClipTimestamp < 100L && hash == lastClipHash) return
            lastClipTimestamp = timestamp
            lastClipHash = hash
        }
        launch {
            mutex.withLock {
                val entry = ClipboardEntry.fromClipData(clip, transformer) ?: return@withLock
                if (entry.text.isBlank()) return@withLock
                if (entry.sensitive) {
                    updateLastEntry(entry)
                    return@withLock
                }
                try {
                    val limit = limitPref.getValue()
                    if (limit <= 0) {
                        removeOutdated()
                        updateLastEntry(entry)
                        updateItemCount()
                        return@withLock
                    }
                    clbDao.find(entry.text, entry.sensitive)?.let {
                        updateLastEntry(it.copy(timestamp = entry.timestamp))
                        clbDao.updateTime(it.id, entry.timestamp)
                        return@withLock
                    }
                    val insertedEntry = clbDb.withTransaction {
                        val rowId = clbDao.insert(entry)
                        removeOutdated()
                        clbDao.get(rowId) ?: entry
                    }
                    updateLastEntry(insertedEntry)
                    updateItemCount()
                } catch (exception: Exception) {
                    Timber.w("Failed to update clipboard database: %s", exception)
                    updateLastEntry(entry)
                }
            }
        }
    }

    private suspend fun removeOutdated() {
        val limit = limitPref.getValue().coerceAtLeast(0)
        val unpinned = clbDao.getAllUnpinned()
        if (unpinned.size > limit) {
            val ordered = unpinned.sortedWith(
                compareByDescending<ClipboardEntry> { it.timestamp }
                    .thenByDescending { it.id }
            )
            val toRemove = ordered.drop(limit).map { it.id }
            if (toRemove.isNotEmpty()) {
                clbDao.deleteUnpinnedByIds(toRemove)
                if (lastEntry?.id in toRemove) clearLastEntry()
            }
        }
    }
}
