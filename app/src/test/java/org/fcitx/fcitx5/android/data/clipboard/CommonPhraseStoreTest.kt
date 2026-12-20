/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 T9 Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class CommonPhraseStoreTest {

    @Test
    fun addPersistAndReloadRoundTrip() = runBlocking {
        val dir = createTempDirectory("common_phrase_test").toFile()
        try {
            val file = File(dir, "common_phrases.json")
            val store = CommonPhraseStore(file)
            store.load()
            assertTrue(store.phrases.value.isEmpty())

            assertNull(store.add("   "))
            val p1 = store.add("北京市海淀区")!!
            val p2 = store.add("test@example.com", pinned = true)!!
            // Pinned entry appears first.
            assertEquals(listOf(p2.id, p1.id), store.phrases.value.map { it.id })

            // Reload into a fresh store from disk.
            val reloaded = CommonPhraseStore(file)
            reloaded.load()
            assertEquals(2, reloaded.phrases.value.size)
            assertEquals("test@example.com", reloaded.phrases.value[0].text)
            assertTrue(reloaded.phrases.value[0].pinned)
            assertEquals("北京市海淀区", reloaded.phrases.value[1].text)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun deduplicateUpdateDeleteAndRestore() = runBlocking {
        val dir = createTempDirectory("common_phrase_ops").toFile()
        try {
            val file = File(dir, "common_phrases.json")
            val store = CommonPhraseStore(file)
            val first = store.add("谢谢！")!!
            val duplicate = store.add("  谢谢！ ")!!
            assertEquals(first.id, duplicate.id)
            assertEquals(1, store.phrases.value.size)

            assertTrue(store.update(first.id, "非常感谢！"))
            assertEquals("非常感谢！", store.get(first.id)?.text)

            val removed = store.delete(first.id)
            assertNotNull(removed)
            assertTrue(store.phrases.value.isEmpty())

            store.restore(removed!!)
            assertEquals(1, store.phrases.value.size)
            assertEquals("非常感谢！", store.phrases.value[0].text)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun addBeforeLoadPreservesExistingDiskEntries() = runBlocking {
        val dir = createTempDirectory("common_phrase_race").toFile()
        try {
            val file = File(dir, "common_phrases.json")
            val seed = CommonPhraseStore(file)
            seed.add("已有短语")

            // Fresh store writes without calling load() first
            val fresh = CommonPhraseStore(file)
            assertNotNull(fresh.add("新增短语"))
            assertEquals(2, fresh.phrases.value.size)

            val verify = CommonPhraseStore(file)
            verify.load()
            assertEquals(setOf("已有短语", "新增短语"), verify.phrases.value.map { it.text }.toSet())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun corruptedFileIsNotOverwrittenOnWrite() = runBlocking {
        val dir = createTempDirectory("common_phrase_corrupt").toFile()
        try {
            val file = File(dir, "common_phrases.json")
            file.writeText("{not valid json")
            val store = CommonPhraseStore(file)
            store.load()
            assertNull(store.add("不应覆盖"))
            assertEquals("{not valid json", file.readText())
        } finally {
            dir.deleteRecursively()
        }
    }
}
