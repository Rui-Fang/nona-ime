/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.utils

import java.io.File
import java.util.zip.ZipInputStream

private const val MAX_ZIP_ENTRIES = 10_000
private const val MAX_ZIP_TOTAL_BYTES = 512L * 1024L * 1024L

fun ZipInputStream.extract(
    destDir: File,
    maxTotalBytes: Long = MAX_ZIP_TOTAL_BYTES
): List<File> {
    var entry = nextEntry
    val canonicalDest = destDir.canonicalPath
    val canonicalPrefix =
        if (canonicalDest.endsWith(File.separator)) canonicalDest else canonicalDest + File.separator
    var entryCount = 0
    var totalBytes = 0L
    val buf = ByteArray(8192)
    while (entry != null) {
        entryCount += 1
        if (entryCount > MAX_ZIP_ENTRIES) {
            throw SecurityException("Zip archive exceeds maximum entry count")
        }
        val target = File(destDir, entry.name)
        val canonicalTarget = target.canonicalPath
        if (canonicalTarget != canonicalDest && !canonicalTarget.startsWith(canonicalPrefix)) {
            throw SecurityException("Zip path traversal blocked: ${entry.name}")
        }
        if (!entry.isDirectory) {
            if (canonicalTarget == canonicalDest) {
                throw SecurityException("Zip file entry resolves to target directory: ${entry.name}")
            }
            target.parentFile?.mkdirs()
            target.outputStream().buffered().use { out ->
                while (true) {
                    val n = read(buf)
                    if (n < 0) break
                    totalBytes += n
                    if (totalBytes > maxTotalBytes) {
                        throw SecurityException("Zip archive exceeds maximum uncompressed size")
                    }
                    out.write(buf, 0, n)
                }
            }
        } else {
            target.mkdirs()
        }
        closeEntry()
        entry = nextEntry
    }
    return destDir.listFiles()?.toList() ?: emptyList()
}
