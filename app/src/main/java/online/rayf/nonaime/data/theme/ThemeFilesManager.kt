/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.data.theme

import kotlinx.serialization.json.Json
import online.rayf.nonaime.NonaApplication
import online.rayf.nonaime.R
import online.rayf.nonaime.utils.appContext
import online.rayf.nonaime.utils.errorRuntime
import online.rayf.nonaime.utils.extract
import online.rayf.nonaime.utils.withTempDir
import timber.log.Timber
import java.io.File
import java.io.FileFilter
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

object ThemeFilesManager {

    private val dir: File?
        get() {
            val app = runCatching { NonaApplication.getInstance() }.getOrNull()
            if (app != null && app.isDirectBootMode) return null
            val external = appContext.getExternalFilesDir(null) ?: return null
            return File(external, "theme").also { it.mkdirs() }
        }

    private fun requireDir(): File =
        dir ?: throw IllegalStateException("External theme storage unavailable")

    /**
     * Rejects path separators, relative segments (`.` / `..`), control chars, and overly long names.
     */
    internal fun isSafeFileName(name: String): Boolean {
        if (name.isBlank() || name.length > 128) return false
        if (name == "." || name == "..") return false
        if (name.contains('/') || name.contains('\\') || name.contains("..")) return false
        if (name.any { it.isISOControl() || it == '\u0000' }) return false
        return true
    }

    /**
     * Resolves [fileName] strictly inside [baseDir] using canonical paths (prevents path traversal).
     */
    internal fun resolveInside(baseDir: File, fileName: String): File {
        if (!isSafeFileName(fileName)) {
            throw SecurityException("Unsafe theme file name: $fileName")
        }
        val canonicalBase = baseDir.canonicalPath
        val prefix = if (canonicalBase.endsWith(File.separator)) canonicalBase else canonicalBase + File.separator
        val candidate = File(baseDir, fileName)
        val canonicalCandidate = candidate.canonicalPath
        if (!canonicalCandidate.startsWith(prefix)) {
            throw SecurityException("Theme path escapes storage directory: $fileName")
        }
        return candidate
    }

    internal fun isPathInsideDir(baseDir: File, path: String): Boolean {
        if (path.isBlank()) return false
        return runCatching {
            val canonicalBase = baseDir.canonicalPath
            val prefix = if (canonicalBase.endsWith(File.separator)) canonicalBase else canonicalBase + File.separator
            File(path).canonicalPath.startsWith(prefix)
        }.getOrDefault(false)
    }

    private fun themeFile(baseDir: File, theme: Theme.Custom): File =
        resolveInside(baseDir, "${theme.name}.json")

    fun newCustomBackgroundImages(): Triple<String, File, File> {
        val baseDir = requireDir()
        val themeName = UUID.randomUUID().toString()
        val croppedImageFile = resolveInside(baseDir, "$themeName-cropped.png")
        val srcImageFile = resolveInside(baseDir, "$themeName-src")
        return Triple(themeName, croppedImageFile, srcImageFile)
    }

    fun saveThemeFiles(theme: Theme.Custom) {
        val baseDir = requireDir()
        themeFile(baseDir, theme).writeText(Json.encodeToString(CustomThemeSerializer, theme))
    }

    fun deleteThemeFiles(theme: Theme.Custom) {
        val baseDir = dir ?: return
        runCatching { themeFile(baseDir, theme).delete() }
        theme.backgroundImage?.let { bg ->
            if (isPathInsideDir(baseDir, bg.croppedFilePath)) {
                File(bg.croppedFilePath).delete()
            }
            if (isPathInsideDir(baseDir, bg.srcFilePath)) {
                File(bg.srcFilePath).delete()
            }
        }
    }

    fun listThemes(): MutableList<Theme.Custom> {
        val baseDir = dir ?: return mutableListOf()
        val files = baseDir.listFiles(FileFilter { it.extension == "json" }) ?: return mutableListOf()
        return files
            .sortedByDescending { it.lastModified() }
            .mapNotNull decode@{
                val (theme, migrated) = runCatching {
                    Json.decodeFromString(CustomThemeSerializer.WithMigrationStatus, it.readText())
                }.getOrElse { e ->
                    Timber.w("Failed to decode theme file %s: %s", it.absolutePath, e.message)
                    return@decode null
                }
                if (!isSafeFileName(theme.name)) {
                    Timber.w("Skipping theme with unsafe name: %s", theme.name)
                    return@decode null
                }
                if (theme.backgroundImage != null) {
                    val bg = theme.backgroundImage
                    if (!isPathInsideDir(baseDir, bg.croppedFilePath) ||
                        !isPathInsideDir(baseDir, bg.srcFilePath) ||
                        !File(bg.croppedFilePath).exists() ||
                        !File(bg.srcFilePath).exists()
                    ) {
                        Timber.w("Cannot find valid background image file for theme %s", theme.name)
                        return@decode null
                    }
                }
                if (migrated) saveThemeFiles(theme)
                theme
            }.toMutableList()
    }

    fun exportTheme(theme: Theme.Custom, dest: OutputStream) = runCatching {
        if (!isSafeFileName(theme.name)) {
            throw SecurityException("Unsafe theme name: ${theme.name}")
        }
        ZipOutputStream(dest.buffered()).use { zipStream ->
            val tweakedTheme = theme.backgroundImage?.let { bg ->
                val croppedName = File(bg.croppedFilePath).name
                val srcName = File(bg.srcFilePath).name
                if (!isSafeFileName(croppedName) || !isSafeFileName(srcName)) {
                    throw SecurityException("Unsafe theme background file name")
                }
                theme.copy(
                    backgroundImage = bg.copy(
                        croppedFilePath = croppedName,
                        srcFilePath = srcName
                    )
                )
            } ?: theme
            if (tweakedTheme.backgroundImage != null) {
                val origBg = requireNotNull(theme.backgroundImage)
                zipStream.putNextEntry(ZipEntry(tweakedTheme.backgroundImage.croppedFilePath))
                File(origBg.croppedFilePath).inputStream().use { it.copyTo(zipStream) }
                zipStream.putNextEntry(ZipEntry(tweakedTheme.backgroundImage.srcFilePath))
                File(origBg.srcFilePath).inputStream().use { it.copyTo(zipStream) }
            }
            zipStream.putNextEntry(ZipEntry("${tweakedTheme.name}.json"))
            zipStream.write(Json.encodeToString(CustomThemeSerializer, tweakedTheme).encodeToByteArray())
            zipStream.closeEntry()
        }
    }

    fun importTheme(src: InputStream): Result<Triple<Boolean, Theme.Custom, Boolean>> = runCatching {
        val baseDir = requireDir()
        ZipInputStream(src).use { zipStream ->
            withTempDir { tempDir ->
                val extracted = zipStream.extract(tempDir)
                val jsonFile = extracted.find { it.isFile && it.extension == "json" }
                    ?: errorRuntime(R.string.exception_theme_json)
                val (decoded, migrated) = Json.decodeFromString(
                    CustomThemeSerializer.WithMigrationStatus,
                    jsonFile.readText()
                )
                if (!isSafeFileName(decoded.name)) {
                    throw SecurityException("Unsafe theme name in archive: ${decoded.name}")
                }
                if (ThemeManager.BuiltinThemes.any { it.name == decoded.name }) {
                    errorRuntime(R.string.exception_theme_name_clash)
                }
                val oldTheme = ThemeManager.getTheme(decoded.name) as? Theme.Custom
                val newCreated = oldTheme == null
                val newTheme = if (decoded.backgroundImage != null) {
                    val rawSrcName = decoded.backgroundImage.srcFilePath
                    val rawCroppedName = decoded.backgroundImage.croppedFilePath
                    val srcFile = resolveInside(baseDir, rawSrcName)
                    val croppedFile = resolveInside(baseDir, rawCroppedName)
                    val oldSrcFile = oldTheme?.backgroundImage?.srcFilePath
                        ?.takeIf { isPathInsideDir(baseDir, it) }
                        ?.let { File(it) }
                    val oldCroppedFile = oldTheme?.backgroundImage?.croppedFilePath
                        ?.takeIf { isPathInsideDir(baseDir, it) }
                        ?.let { File(it) }
                    val srcMatches = oldSrcFile?.name == srcFile.name
                    val croppedMatches = oldCroppedFile?.name == croppedFile.name
                    val extractedSrc = extracted.find { it.isFile && it.name == srcFile.name }
                        ?: errorRuntime(R.string.exception_theme_src_image)
                    val extractedCropped = extracted.find { it.isFile && it.name == croppedFile.name }
                        ?: errorRuntime(R.string.exception_theme_cropped_image)
                    extractedSrc.copyTo(srcFile, overwrite = srcMatches || !srcFile.exists())
                    extractedCropped.copyTo(croppedFile, overwrite = croppedMatches || !croppedFile.exists())
                    if (!srcMatches) oldSrcFile?.delete()
                    if (!croppedMatches) oldCroppedFile?.delete()
                    decoded.copy(
                        backgroundImage = decoded.backgroundImage.copy(
                            croppedFilePath = croppedFile.path,
                            srcFilePath = srcFile.path
                        )
                    )
                } else {
                    decoded
                }
                saveThemeFiles(newTheme)
                Triple(newCreated, newTheme, migrated)
            }
        }
    }
}
