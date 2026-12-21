/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Nona IME Contributors
 */
package online.rayf.nonaime.input.voice

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import online.rayf.nonaime.R
import online.rayf.nonaime.utils.extract
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import timber.log.Timber
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

data class DetectedVoiceModelDirs(
    val streamingDir: File?,
    val refineDir: File?
) {
    val hasAny: Boolean
        get() = streamingDir != null || refineDir != null
}

data class VoiceModelImportResult(
    val importedStreaming: Boolean,
    val importedRefine: Boolean,
    val inventory: VoiceModelInventory
)

/**
 * Offline SAF archive importer (`.zip`, `.tar.bz2`, `.tar.gz`, `.tar`) for local `sherpa-onnx`
 * streaming (Pass 1) and refine (Pass 2) voice models. Serialized via [Mutex], stages inside
 * `primaryRoot` (same quota partition for O(1) atomic `renameTo`), and enforces path-traversal
 * and total-byte caps on every archive format.
 */
object VoiceModelImporter {

    private const val MAX_VOICE_ARCHIVE_BYTES = 1024L * 1024L * 1024L // 1 GB cap
    private const val STAGING_PREFIX = ".asr_import_"
    private val importMutex = Mutex()

    fun isBusy(): Boolean = importMutex.isLocked

    /**
     * Detect streaming and/or refine model directories inside an extracted archive root.
     * Supports:
     * 1. `<root>/streaming` and/or `<root>/refine`
     * 2. `<root>/<single-wrapper>/streaming` and/or `<root>/<single-wrapper>/refine`
     * 3. `<root>` (or `<root>/<single-wrapper>`) directly containing a streaming or refine model
     */
    fun detectModelDirs(root: File): DetectedVoiceModelDirs {
        if (!root.isDirectory) return DetectedVoiceModelDirs(null, null)

        val directStreaming = File(root, "streaming").takeIf {
            VoiceModelLocator.inspectStreamingDir(it) != null
        }
        val directRefine = File(root, "refine").takeIf {
            VoiceModelLocator.inspectRefineDir(it) != null
        }
        if (directStreaming != null || directRefine != null) {
            return DetectedVoiceModelDirs(directStreaming, directRefine)
        }

        val visibleChildren = root.listFiles()
            ?.filter { it.name != "__MACOSX" && !it.name.startsWith(".") }
            .orEmpty()
        if (visibleChildren.size == 1 && visibleChildren[0].isDirectory) {
            val nested = detectModelDirs(visibleChildren[0])
            if (nested.hasAny) {
                return nested
            }
        }

        if (VoiceModelLocator.inspectStreamingDir(root) != null) {
            return DetectedVoiceModelDirs(streamingDir = root, refineDir = null)
        }
        if (VoiceModelLocator.inspectRefineDir(root) != null) {
            return DetectedVoiceModelDirs(streamingDir = null, refineDir = root)
        }
        return DetectedVoiceModelDirs(null, null)
    }

    /**
     * Auto-detect `.zip`, `.tar.bz2` (`BZh`), `.tar.gz` (`0x1F 0x8B`), or plain `.tar` by magic bytes
     * and extract strictly inside [destDir] with canonical path traversal checks and [maxTotalBytes] cap.
     */
    internal fun extractArchiveTo(
        inputStream: InputStream,
        destDir: File,
        maxTotalBytes: Long = MAX_VOICE_ARCHIVE_BYTES
    ) {
        val bis = BufferedInputStream(inputStream, 64 * 1024)
        bis.mark(16)
        val header = ByteArray(4)
        val read = bis.read(header)
        bis.reset()

        val isZip = read >= 4 &&
            header[0] == 0x50.toByte() &&
            header[1] == 0x4B.toByte() &&
            (header[2] == 0x03.toByte() || header[2] == 0x05.toByte() || header[2] == 0x07.toByte())
        val isBzip2 = read >= 3 &&
            header[0] == 0x42.toByte() &&
            header[1] == 0x5A.toByte() &&
            header[2] == 0x68.toByte()
        val isGzip = read >= 2 &&
            header[0] == 0x1F.toByte() &&
            header[1] == 0x8B.toByte()

        when {
            isZip -> {
                ZipInputStream(bis).use { zis ->
                    zis.extract(destDir, maxTotalBytes = maxTotalBytes)
                }
            }
            isBzip2 -> {
                BZip2CompressorInputStream(bis, true).use { bzis ->
                    TarArchiveInputStream(bzis).use { tis ->
                        extractTarSafely(tis, destDir, maxTotalBytes)
                    }
                }
            }
            isGzip -> {
                GZIPInputStream(bis).use { gzis ->
                    TarArchiveInputStream(gzis).use { tis ->
                        extractTarSafely(tis, destDir, maxTotalBytes)
                    }
                }
            }
            else -> {
                TarArchiveInputStream(bis).use { tis ->
                    extractTarSafely(tis, destDir, maxTotalBytes)
                }
            }
        }
    }

    private fun extractTarSafely(
        tis: TarArchiveInputStream,
        destDir: File,
        maxTotalBytes: Long
    ) {
        val canonicalDest = destDir.canonicalPath
        val prefix = if (canonicalDest.endsWith(File.separator)) canonicalDest else canonicalDest + File.separator
        val buf = ByteArray(16 * 1024)
        var totalWritten = 0L
        var entry = tis.nextEntry
        while (entry != null) {
            val name = entry.name
            if (name.isNotEmpty()) {
                val target = File(destDir, name)
                val canonicalTarget = target.canonicalPath
                if (canonicalTarget != canonicalDest && !canonicalTarget.startsWith(prefix)) {
                    throw SecurityException("Tar entry outside target directory: $name")
                }
                when {
                    entry.isDirectory -> {
                        target.mkdirs()
                    }
                    entry.isSymbolicLink || entry.isLink || entry.isFIFO || entry.isBlockDevice || entry.isCharacterDevice -> {
                        // Ignore symlinks, hardlinks, FIFOs, and device nodes for security
                    }
                    entry.isFile -> {
                        if (canonicalTarget == canonicalDest) {
                            throw SecurityException("Tar file entry resolves to root directory: $name")
                        }
                        target.parentFile?.mkdirs()
                        target.outputStream().use { out ->
                            while (true) {
                                val n = tis.read(buf)
                                if (n <= 0) break
                                totalWritten += n
                                if (totalWritten > maxTotalBytes) {
                                    throw SecurityException("Archive uncompressed size exceeds limit ($maxTotalBytes bytes)")
                                }
                                out.write(buf, 0, n)
                            }
                        }
                    }
                    // Ignore symlinks, hardlinks, FIFOs, and device nodes for security
                }
            }
            entry = tis.nextEntry
        }
    }

    private fun replaceDirectory(source: File, target: File) {
        val parent = target.parentFile ?: throw IllegalStateException("Missing parent for $target")
        parent.mkdirs()
        val staged = File(parent, "${target.name}.new_${System.currentTimeMillis()}")
        val backup = File(parent, "${target.name}.bak_${System.currentTimeMillis()}")
        try {
            if (staged.exists()) staged.deleteRecursively()
            if (!source.renameTo(staged)) {
                source.copyRecursively(staged, overwrite = true)
            }
            if (target.exists()) {
                if (!target.renameTo(backup)) {
                    target.deleteRecursively()
                }
            }
            if (!staged.renameTo(target)) {
                staged.copyRecursively(target, overwrite = true)
                staged.deleteRecursively()
            }
            if (backup.exists()) backup.deleteRecursively()
        } catch (t: Throwable) {
            staged.deleteRecursively()
            if (!target.exists() && backup.exists()) {
                backup.renameTo(target)
            }
            throw t
        }
    }

    suspend fun importZip(context: Context, inputStream: InputStream): VoiceModelImportResult =
        importArchive(context, inputStream)

    suspend fun importArchive(context: Context, inputStream: InputStream): VoiceModelImportResult =
        importMutex.withLock {
            val appCtx = context.applicationContext
            val primaryRoot = VoiceModelLocator.primaryAsrDir(appCtx)
            val stagingRoot = File(primaryRoot, "$STAGING_PREFIX${System.currentTimeMillis()}")
            try {
                val detected = withContext(Dispatchers.IO) {
                    primaryRoot.mkdirs()
                    // Sweep stale staging dirs from previously interrupted imports safely under importMutex
                    primaryRoot.listFiles()
                        ?.filter { it.isDirectory && it.name.startsWith(STAGING_PREFIX) }
                        ?.forEach { it.deleteRecursively() }
                    appCtx.cacheDir.listFiles()
                        ?.filter { it.isDirectory && it.name.startsWith("asr_import_") }
                        ?.forEach { it.deleteRecursively() }
                    stagingRoot.mkdirs()
                    extractArchiveTo(inputStream, stagingRoot, maxTotalBytes = MAX_VOICE_ARCHIVE_BYTES)
                    detectModelDirs(stagingRoot)
                }
                if (!detected.hasAny) {
                    throw IllegalArgumentException(appCtx.getString(R.string.voice_import_invalid_archive))
                }

                // Unload recognizers before touching model files on disk
                LocalVoiceEngine.unloadAllNow("saf_import")

                val inventory = withContext(Dispatchers.IO) {
                    primaryRoot.mkdirs()
                    detected.streamingDir?.let { src ->
                        replaceDirectory(src, File(primaryRoot, "streaming"))
                    }
                    detected.refineDir?.let { src ->
                        replaceDirectory(src, File(primaryRoot, "refine"))
                    }
                    LocalVoiceEngine.invalidateModelCache()
                    LocalVoiceEngine.inspectModels(appCtx)
                }
                Timber.i(
                    "Imported offline voice model archive: streaming=${detected.streamingDir != null}, " +
                        "refine=${detected.refineDir != null}"
                )
                VoiceModelImportResult(
                    importedStreaming = detected.streamingDir != null,
                    importedRefine = detected.refineDir != null,
                    inventory = inventory
                )
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    stagingRoot.deleteRecursively()
                }
            }
        }

    suspend fun clearAllModels(context: Context) = importMutex.withLock {
        val appCtx = context.applicationContext
        LocalVoiceEngine.unloadAllNow("user_clear_models")
        withContext(Dispatchers.IO) {
            val roots = buildList {
                appCtx.getExternalFilesDir("asr")?.let { add(it) }
                add(File(appCtx.filesDir, "asr"))
            }.distinctBy { it.absolutePath }
            roots.forEach { root ->
                File(root, "streaming").deleteRecursively()
                File(root, "refine").deleteRecursively()
            }
            File(appCtx.cacheDir, "asr_hotwords.txt").delete()
            LocalVoiceEngine.invalidateModelCache()
        }
    }
}
