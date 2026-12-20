/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 T9 Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.utils.extract
import timber.log.Timber
import java.io.File
import java.io.InputStream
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
 * Offline SAF `.zip` importer for local `sherpa-onnx` streaming (Pass 1) and
 * refine (Pass 2) voice models. Uses hardened Zip-Slip extraction and atomic
 * staging so partial/corrupt archives never break existing installed models.
 */
object VoiceModelImporter {

    private const val MAX_VOICE_ZIP_BYTES = 1024L * 1024L * 1024L // 1 GB cap

    /**
     * Detect streaming and/or refine model directories inside an extracted zip root.
     * Supports:
     * 1. `<root>/streaming` and/or `<root>/refine`
     * 2. `<root>/<single-wrapper>/streaming` and/or `<root>/<single-wrapper>/refine`
     * 3. `<root>` (or `<root>/<single-wrapper>`) directly containing a streaming or refine model
     */
    fun detectModelDirs(root: File): DetectedVoiceModelDirs {
        if (!root.isDirectory) return DetectedVoiceModelDirs(null, null)

        // Check direct streaming/ & refine/ layout first
        val directStreaming = File(root, "streaming").takeIf {
            VoiceModelLocator.inspectStreamingDir(it) != null
        }
        val directRefine = File(root, "refine").takeIf {
            VoiceModelLocator.inspectRefineDir(it) != null
        }
        if (directStreaming != null || directRefine != null) {
            return DetectedVoiceModelDirs(directStreaming, directRefine)
        }

        // Ignore macOS metadata folder when unwrapping a single container directory
        val visibleChildren = root.listFiles()
            ?.filter { it.name != "__MACOSX" && !it.name.startsWith(".") }
            .orEmpty()
        if (visibleChildren.size == 1 && visibleChildren[0].isDirectory) {
            val nested = detectModelDirs(visibleChildren[0])
            if (nested.hasAny) {
                return nested
            }
        }

        // Direct single-model archive (streaming has encoder+decoder; refine has model*.onnx)
        if (VoiceModelLocator.inspectStreamingDir(root) != null) {
            return DetectedVoiceModelDirs(streamingDir = root, refineDir = null)
        }
        if (VoiceModelLocator.inspectRefineDir(root) != null) {
            return DetectedVoiceModelDirs(streamingDir = null, refineDir = root)
        }
        return DetectedVoiceModelDirs(null, null)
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

    suspend fun importZip(context: Context, inputStream: InputStream): VoiceModelImportResult {
        val appCtx = context.applicationContext
        val stagingRoot = File(appCtx.cacheDir, "asr_import_${System.currentTimeMillis()}")
        return try {
            val detected = withContext(Dispatchers.IO) {
                // Sweep any leftover staging dirs from previously cancelled imports
                appCtx.cacheDir.listFiles()
                    ?.filter { it.isDirectory && it.name.startsWith("asr_import_") }
                    ?.forEach { it.deleteRecursively() }
                stagingRoot.mkdirs()
                ZipInputStream(inputStream.buffered()).use { zis ->
                    zis.extract(stagingRoot, maxTotalBytes = MAX_VOICE_ZIP_BYTES)
                }
                detectModelDirs(stagingRoot)
            }
            if (!detected.hasAny) {
                throw IllegalArgumentException(appCtx.getString(R.string.voice_import_invalid_archive))
            }

            // Unload recognizers before touching model files on disk
            LocalVoiceEngine.unloadAllNow("saf_import")

            val inventory = withContext(Dispatchers.IO) {
                val primaryRoot = VoiceModelLocator.primaryAsrDir(appCtx)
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

    suspend fun clearAllModels(context: Context) {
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
