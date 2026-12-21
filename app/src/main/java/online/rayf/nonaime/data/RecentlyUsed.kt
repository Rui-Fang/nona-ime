/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.data

import android.content.Context
import android.os.Build
import androidx.core.content.edit
import kotlinx.serialization.json.Json
import online.rayf.nonaime.NonaApplication
import timber.log.Timber

class RecentlyUsed(val type: String, val limit: Int) {

    companion object {
        const val DIR_NAME = "recently_used"
        const val PREFERENCE_NAME = "picker_recently_used"
    }

    private val sharedPreferences = NonaApplication.getInstance().directBootAwareContext
        .getSharedPreferences(PREFERENCE_NAME, Context.MODE_PRIVATE)

    private val map = LinkedHashMap<String, Boolean>(limit).apply {
        (migrate() ?: load()).forEach { put(it, true) }
        trimToLimit(this)
    }

    val items: List<String> get() = map.keys.reversed()

    private fun trimToLimit(target: LinkedHashMap<String, Boolean>) {
        val cap = limit.coerceAtLeast(1)
        while (target.size > cap) {
            val it = target.entries.iterator()
            if (it.hasNext()) {
                it.next()
                it.remove()
            } else {
                break
            }
        }
    }

    private fun load(): List<String> {
        val rawValue = sharedPreferences.getString(type, "") ?: ""
        if (rawValue.isEmpty()) return emptyList()
        return try {
            Json.decodeFromString<List<String>>(rawValue)
        } catch (_: Exception) {
            sharedPreferences.edit { remove(type) }
            emptyList()
        }
    }

    private fun save() {
        sharedPreferences.edit {
            putString(type, Json.encodeToString<List<String>>(map.keys.toList()))
        }
    }

    fun insert(item: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            map.putLast(item, true)
        } else {
            if (map.containsKey(item)) map.remove(item)
            map.put(item, true)
        }
        trimToLimit(map)
        save()
    }

    private fun migrate(): List<String>? {
        val dir = NonaApplication.getInstance().directBootAwareContext.filesDir.resolve(DIR_NAME)
        val file = dir.resolve(type)
        if (!file.exists()) return null
        return try {
            val lines = file.readLines()
            sharedPreferences.edit {
                putString(type, Json.encodeToString<List<String>>(lines))
            }
            file.delete()
            if (dir.list()?.isEmpty() == true) dir.delete()
            lines
        } catch (e: Exception) {
            Timber.w(e, "Failed to migrate RecentlyUsed(type=%s)", type)
            null
        }
    }
}
