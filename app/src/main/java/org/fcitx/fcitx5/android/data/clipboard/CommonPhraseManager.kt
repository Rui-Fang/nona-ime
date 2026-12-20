/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 T9 Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.File
import kotlin.math.max

@Serializable
data class CommonPhrase(
    val id: Long,
    val text: String,
    val pinned: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis()
)

class CommonPhraseStore(
    private val storageFile: File
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val mutex = Mutex()
    private val _phrases = MutableStateFlow<List<CommonPhrase>>(emptyList())
    val phrases: StateFlow<List<CommonPhrase>> = _phrases.asStateFlow()

    private var loadedFromDisk = false
    private var lastLoadFailed = false

    suspend fun load() = withContext(Dispatchers.IO) {
        mutex.withLock {
            loadFromDiskLocked(force = true)
        }
    }

    fun get(id: Long): CommonPhrase? = _phrases.value.firstOrNull { it.id == id }

    suspend fun add(rawText: String, pinned: Boolean = false): CommonPhrase? =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                ensureLoadedLocked()
                if (lastLoadFailed) return@withLock null
                val text = rawText.trim()
                if (text.isEmpty()) return@withLock null
                val now = System.currentTimeMillis()
                val current = _phrases.value.toMutableList()
                val existingIdx = current.indexOfFirst { it.text == text }
                val result = if (existingIdx >= 0) {
                    val existing = current[existingIdx]
                    val updated = existing.copy(
                        pinned = existing.pinned || pinned,
                        updatedAt = now
                    )
                    current[existingIdx] = updated
                    updated
                } else {
                    val nextId = max(now, (current.maxOfOrNull { it.id } ?: 0L) + 1L)
                    val created = CommonPhrase(
                        id = nextId,
                        text = text,
                        pinned = pinned,
                        updatedAt = now
                    )
                    current.add(created)
                    created
                }
                if (persistLocked(current)) result else null
            }
        }

    suspend fun update(id: Long, rawText: String): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureLoadedLocked()
            if (lastLoadFailed) return@withLock false
            val text = rawText.trim()
            if (text.isEmpty()) return@withLock false
            val current = _phrases.value.toMutableList()
            val idx = current.indexOfFirst { it.id == id }
            if (idx < 0) return@withLock false
            current[idx] = current[idx].copy(
                text = text,
                updatedAt = System.currentTimeMillis()
            )
            persistLocked(current)
        }
    }

    suspend fun setPinned(id: Long, pinned: Boolean): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureLoadedLocked()
            if (lastLoadFailed) return@withLock false
            val current = _phrases.value.toMutableList()
            val idx = current.indexOfFirst { it.id == id }
            if (idx < 0) return@withLock false
            current[idx] = current[idx].copy(pinned = pinned)
            persistLocked(current)
        }
    }

    suspend fun delete(id: Long): CommonPhrase? = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureLoadedLocked()
            if (lastLoadFailed) return@withLock null
            val current = _phrases.value.toMutableList()
            val idx = current.indexOfFirst { it.id == id }
            if (idx < 0) return@withLock null
            val removed = current.removeAt(idx)
            if (persistLocked(current)) removed else null
        }
    }

    suspend fun restore(phrase: CommonPhrase) = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureLoadedLocked()
            if (lastLoadFailed) return@withLock
            val current = _phrases.value.toMutableList()
            if (current.none { it.id == phrase.id }) {
                current.add(phrase)
                persistLocked(current)
            }
        }
    }

    private fun sortPhrases(list: List<CommonPhrase>): List<CommonPhrase> =
        list.sortedWith(
            compareByDescending<CommonPhrase> { it.pinned }
                .thenByDescending { it.updatedAt }
                .thenByDescending { it.id }
        )

    private fun ensureLoadedLocked() {
        if (!loadedFromDisk) {
            loadFromDiskLocked(force = false)
        }
    }

    private fun loadFromDiskLocked(force: Boolean) {
        if (loadedFromDisk && !force) return
        if (!storageFile.isFile || storageFile.length() == 0L) {
            _phrases.value = emptyList()
            loadedFromDisk = true
            lastLoadFailed = false
            return
        }
        val res = runCatching {
            json.decodeFromString<List<CommonPhrase>>(storageFile.readText(Charsets.UTF_8))
        }
        res.onSuccess { list ->
            _phrases.value = sortPhrases(list)
            loadedFromDisk = true
            lastLoadFailed = false
        }.onFailure { e ->
            Timber.w(e, "Failed to read common phrases from ${storageFile.name}; keeping file untouched")
            loadedFromDisk = true
            lastLoadFailed = true
        }
    }

    private fun persistLocked(list: List<CommonPhrase>): Boolean {
        val sorted = sortPhrases(list)
        val ok = runCatching {
            storageFile.parentFile?.mkdirs()
            val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
            tmp.writeText(json.encodeToString(sorted), Charsets.UTF_8)
            if (!tmp.renameTo(storageFile)) {
                tmp.copyTo(storageFile, overwrite = true)
                tmp.delete()
            }
        }.onFailure { e ->
            Timber.w(e, "Failed to persist common phrases")
        }.isSuccess
        if (ok) {
            _phrases.value = sorted
        }
        return ok
    }
}

object CommonPhraseManager : CoroutineScope by CoroutineScope(SupervisorJob() + Dispatchers.IO) {

    @Volatile
    private var store: CommonPhraseStore? = null

    private val emptyFlow = MutableStateFlow<List<CommonPhrase>>(emptyList())

    val phrases: StateFlow<List<CommonPhrase>>
        get() = store?.phrases ?: emptyFlow

    fun init(context: Context) {
        val target = File(context.filesDir, "common_phrases.json")
        val instance = CommonPhraseStore(target)
        store = instance
        launch { instance.load() }
    }

    suspend fun reload() {
        store?.load()
    }

    fun get(id: Long): CommonPhrase? = store?.get(id)

    suspend fun add(text: String, pinned: Boolean = false): CommonPhrase? =
        store?.add(text, pinned)

    suspend fun update(id: Long, text: String): Boolean =
        store?.update(id, text) ?: false

    suspend fun setPinned(id: Long, pinned: Boolean): Boolean =
        store?.setPinned(id, pinned) ?: false

    suspend fun delete(id: Long): CommonPhrase? =
        store?.delete(id)

    suspend fun restore(phrase: CommonPhrase) {
        store?.restore(phrase)
    }
}
