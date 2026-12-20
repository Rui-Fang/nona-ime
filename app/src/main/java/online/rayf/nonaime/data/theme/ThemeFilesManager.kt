/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.data.theme

import kotlinx.serialization.json.Json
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

    private val dir: File
        get() = File(appContext.getExternalFilesDir(null), "theme").also { it.mkdirs() }

    private fun themeFile(theme: Theme.Custom) = File(dir, "${theme.name}.json")

    fun newCustomBackgroundImages(): Triple<String, File, File> {
        val themeName = UUID.randomUUID().toString()
        val croppedImageFile = File(dir, "$themeName-cropped.png")
        val srcImageFile = File(dir, "$themeName-src")
        return Triple(themeName, croppedImageFile, srcImageFile)
    }

    fun saveThemeFiles(theme: Theme.Custom) {
        themeFile(theme).writeText(Json.encodeToString(CustomThemeSerializer, theme))
    }

    fun deleteThemeFiles(theme: Theme.Custom) {
        themeFile(theme).delete()
        theme.backgroundImage?.let {
            File(it.croppedFilePath).delete()
            File(it.srcFilePath).delete()
        }
    }

    fun listThemes(): MutableList<Theme.Custom> {
        val files = dir.listFiles(FileFilter { it.extension == "json" }) ?: return mutableListOf()
        return files
            .sortedByDescending { it.lastModified() }
            .mapNotNull decode@{
                val (theme, migrated) = runCatching {
                    Json.decodeFromString(CustomThemeSerializer.WithMigrationStatus, it.readText())
                }.getOrElse { e ->
                    Timber.w("Failed to decode theme file %s: %s", it.absolutePath, e.message)
                    return@decode null
                }
                if (theme.backgroundImage != null) {
                    if (!File(theme.backgroundImage.croppedFilePath).exists() ||
                        !File(theme.backgroundImage.srcFilePath).exists()
                    ) {
                        Timber.w("Cannot find background image file for theme %s", theme.name)
                        return@decode null
                    }
                }
                if (migrated) saveThemeFiles(theme)
                theme
            }.toMutableList()
    }

    fun exportTheme(theme: Theme.Custom, dest: OutputStream) = runCatching {
        ZipOutputStream(dest.buffered()).use { zipStream ->
            val tweakedTheme = theme.backgroundImage?.let { bg ->
                theme.copy(
                    backgroundImage = bg.copy(
                        croppedFilePath = bg.croppedFilePath.substringAfterLast('/'),
                        srcFilePath = bg.srcFilePath.substringAfterLast('/')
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
        ZipInputStream(src).use { zipStream ->
            withTempDir { tempDir ->
                val extracted = zipStream.extract(tempDir)
                val jsonFile = extracted.find { it.extension == "json" }
                    ?: errorRuntime(R.string.exception_theme_json)
                val (decoded, migrated) = Json.decodeFromString(
                    CustomThemeSerializer.WithMigrationStatus,
                    jsonFile.readText()
                )
                if (ThemeManager.BuiltinThemes.any { it.name == decoded.name }) {
                    errorRuntime(R.string.exception_theme_name_clash)
                }
                val oldTheme = ThemeManager.getTheme(decoded.name) as? Theme.Custom
                val newCreated = oldTheme == null
                val newTheme = if (decoded.backgroundImage != null) {
                    val srcFile = File(dir, decoded.backgroundImage.srcFilePath)
                    val oldSrcFile = oldTheme?.backgroundImage?.srcFilePath?.let { File(it) }
                    val srcMatches = oldSrcFile?.name == srcFile.name
                    extracted.find { it.name == srcFile.name }
                        ?.copyTo(srcFile, overwrite = srcMatches)
                        ?: errorRuntime(R.string.exception_theme_src_image)
                    val croppedFile = File(dir, decoded.backgroundImage.croppedFilePath)
                    val oldCroppedFile = oldTheme?.backgroundImage?.croppedFilePath?.let { File(it) }
                    val croppedMatches = oldCroppedFile?.name == croppedFile.name
                    extracted.find { it.name == croppedFile.name }
                        ?.copyTo(croppedFile, overwrite = croppedMatches)
                        ?: errorRuntime(R.string.exception_theme_cropped_image)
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
