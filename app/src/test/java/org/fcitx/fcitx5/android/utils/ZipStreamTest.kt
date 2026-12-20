/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 T9 Contributors
 */
package org.fcitx.fcitx5.android.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory

class ZipStreamTest {

    private fun buildZip(entries: List<Pair<String, String>>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                if (!name.endsWith("/")) {
                    zos.write(content.toByteArray())
                }
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    @Test
    fun rejectsSiblingPrefixZipSlipAttack() {
        val parent = createTempDirectory("zip_slip_test").toFile()
        try {
            val dest = File(parent, "dest").apply { mkdirs() }
            val evilZip = buildZip(listOf("../dest_evil/pwn.txt" to "bad"))
            try {
                ZipInputStream(ByteArrayInputStream(evilZip)).use { it.extract(dest) }
                fail("Expected SecurityException for sibling prefix traversal")
            } catch (e: SecurityException) {
                assertTrue(e.message.orEmpty().contains("traversal"))
            }
            assertTrue(!File(parent, "dest_evil/pwn.txt").exists())
        } finally {
            parent.deleteRecursively()
        }
    }

    @Test
    fun extractsNestedFilesSafely() {
        val parent = createTempDirectory("zip_valid_test").toFile()
        try {
            val dest = File(parent, "dest").apply { mkdirs() }
            val zip = buildZip(
                listOf(
                    "sub/" to "",
                    "sub/hello.txt" to "world"
                )
            )
            val extracted = ZipInputStream(ByteArrayInputStream(zip)).use { it.extract(dest) }
            assertEquals(1, extracted.size)
            assertEquals("world", File(dest, "sub/hello.txt").readText())
        } finally {
            parent.deleteRecursively()
        }
    }
}
