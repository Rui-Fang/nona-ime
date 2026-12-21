/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package online.rayf.nonaime.input.voice

import android.content.Context
import timber.log.Timber
import java.io.File
import java.io.IOException

sealed interface StreamingModelSpec {
    val tokensPath: String
    val displayName: String

    data class Transducer(
        val encoderPath: String,
        val decoderPath: String,
        val joinerPath: String,
        override val tokensPath: String,
        override val displayName: String
    ) : StreamingModelSpec

    data class Paraformer(
        val encoderPath: String,
        val decoderPath: String,
        override val tokensPath: String,
        override val displayName: String
    ) : StreamingModelSpec
}

sealed interface RefineModelSpec {
    val tokensPath: String
    val displayName: String

    data class SenseVoice(
        val modelPath: String,
        override val tokensPath: String,
        override val displayName: String
    ) : RefineModelSpec

    data class FireRedCtc(
        val modelPath: String,
        override val tokensPath: String,
        override val displayName: String
    ) : RefineModelSpec
}

data class VoiceModelInventory(
    val primaryRoot: File,
    val streaming: StreamingModelSpec?,
    val refine: RefineModelSpec?
) {
    val hasAnyModel: Boolean
        get() = streaming != null || refine != null
}

object VoiceModelLocator {

    private const val DIR_ASR = "asr"
    private const val SUBDIR_STREAMING = "streaming"
    private const val SUBDIR_REFINE = "refine"

    fun primaryAsrDir(context: Context): File {
        // Store imported offline ASR models in app-private internal filesDir so ownership
        // always matches the app UID (avoids Android 15-17 FUSE EACCES on external filesDir).
        return File(context.filesDir, DIR_ASR)
    }

    private fun candidateRoots(context: Context): List<File> {
        val roots = mutableListOf<File>()
        roots.add(File(context.filesDir, DIR_ASR))
        context.getExternalFilesDir(DIR_ASR)?.let { roots.add(it) }
        return roots.distinctBy { it.absolutePath }
    }

    fun inspect(context: Context): VoiceModelInventory {
        val primary = primaryAsrDir(context)
        var streaming: StreamingModelSpec? = null
        var refine: RefineModelSpec? = null
        for (root in candidateRoots(context)) {
            if (streaming == null) {
                streaming = findStreamingModel(File(root, SUBDIR_STREAMING))
            }
            if (refine == null) {
                refine = findRefineModel(File(root, SUBDIR_REFINE))
            }
        }
        return VoiceModelInventory(primary, streaming, refine)
    }

    internal fun inspectStreamingDir(base: File): StreamingModelSpec? = findStreamingModel(base)

    internal fun inspectRefineDir(base: File): RefineModelSpec? = findRefineModel(base)

    private fun isReadableFile(file: File): Boolean {
        if (!file.isFile || file.length() <= 0L) return false
        return try {
            file.inputStream().use { true }
        } catch (e: IOException) {
            Timber.w(e, "Voice model file is not readable: %s", file.absolutePath)
            false
        }
    }

    private fun resolveModelDir(base: File): File? {
        if (!base.isDirectory) return null
        if (isReadableFile(File(base, "tokens.txt"))) return base
        // Allow one nested directory (e.g. extracted tarball directory inside streaming/ or refine/)
        val subdirs = base.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name } ?: return null
        return subdirs.firstOrNull { isReadableFile(File(it, "tokens.txt")) }
    }

    private fun pickOnnx(files: List<File>, keyword: String): File? {
        val matches = files.filter {
            val n = it.name.lowercase()
            n.endsWith(".onnx") && n.contains(keyword)
        }
        if (matches.isEmpty()) return null
        // Prefer quantized int8 model when multiple variants exist
        return matches.firstOrNull { it.name.lowercase().contains("int8") }
            ?: matches.firstOrNull()
    }

    private fun findStreamingModel(base: File): StreamingModelSpec? {
        val dir = resolveModelDir(base) ?: return null
        val files = dir.listFiles()?.filter { it.isFile } ?: return null
        val tokens = File(dir, "tokens.txt")

        val encoder = pickOnnx(files, "encoder")?.takeIf { isReadableFile(it) } ?: return null
        val decoder = pickOnnx(files, "decoder")?.takeIf { isReadableFile(it) } ?: return null
        val joiner = pickOnnx(files, "joiner")?.takeIf { isReadableFile(it) }
        val label = if (dir == base) "streaming/${encoder.name}" else dir.name

        return if (joiner != null) {
            StreamingModelSpec.Transducer(
                encoderPath = encoder.absolutePath,
                decoderPath = decoder.absolutePath,
                joinerPath = joiner.absolutePath,
                tokensPath = tokens.absolutePath,
                displayName = label
            )
        } else {
            StreamingModelSpec.Paraformer(
                encoderPath = encoder.absolutePath,
                decoderPath = decoder.absolutePath,
                tokensPath = tokens.absolutePath,
                displayName = label
            )
        }
    }

    private fun findRefineModel(base: File): RefineModelSpec? {
        val dir = resolveModelDir(base) ?: return null
        val files = dir.listFiles()?.filter { it.isFile } ?: return null
        val tokens = File(dir, "tokens.txt")

        val model = (pickOnnx(files, "model")
            ?: files.firstOrNull { it.name.lowercase().endsWith(".onnx") })
            ?.takeIf { isReadableFile(it) }
            ?: return null
        val label = if (dir == base) "refine/${model.name}" else dir.name
        val hint = (dir.name + "/" + model.name).lowercase()

        return if (hint.contains("fire-red") || hint.contains("firered")) {
            RefineModelSpec.FireRedCtc(
                modelPath = model.absolutePath,
                tokensPath = tokens.absolutePath,
                displayName = label
            )
        } else {
            RefineModelSpec.SenseVoice(
                modelPath = model.absolutePath,
                tokensPath = tokens.absolutePath,
                displayName = label
            )
        }
    }
}
