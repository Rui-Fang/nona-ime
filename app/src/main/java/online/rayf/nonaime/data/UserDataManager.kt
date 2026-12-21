/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.data

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToStream
import online.rayf.nonaime.BuildConfig
import online.rayf.nonaime.R
import online.rayf.nonaime.data.clipboard.ClipboardManager
import online.rayf.nonaime.data.clipboard.CommonPhraseManager
import online.rayf.nonaime.data.theme.CustomThemeSerializer
import online.rayf.nonaime.data.theme.FontManager
import online.rayf.nonaime.data.theme.ThemeFilesManager
import online.rayf.nonaime.engine.NonaEngineManager
import online.rayf.nonaime.utils.Const
import online.rayf.nonaime.utils.appContext
import online.rayf.nonaime.utils.errorRuntime
import online.rayf.nonaime.utils.extract
import online.rayf.nonaime.utils.versionCodeCompat
import online.rayf.nonaime.utils.withTempDir
import timber.log.Timber
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

object UserDataManager {

    private val json = Json { prettyPrint = true }

    @Serializable
    data class Metadata(
        val packageName: String,
        val versionCode: Long,
        val versionName: String,
        val exportTime: Long
    )

    private fun writeFileTree(srcDir: File, destPrefix: String, dest: ZipOutputStream) {
        if (!srcDir.isDirectory) return
        dest.putNextEntry(ZipEntry("$destPrefix/"))
        dest.closeEntry()
        srcDir.walkTopDown().forEach { f ->
            val related = f.relativeTo(srcDir)
            if (related.path.isNotEmpty()) {
                val rel = related.path.replace(File.separatorChar, '/')
                if (f.isDirectory) {
                    dest.putNextEntry(ZipEntry("$destPrefix/$rel/"))
                    dest.closeEntry()
                } else if (f.isFile) {
                    dest.putNextEntry(ZipEntry("$destPrefix/$rel"))
                    f.inputStream().buffered().use { it.copyTo(dest) }
                    dest.closeEntry()
                }
            }
        }
    }

    private val sharedPrefsDir get() = File(appContext.applicationInfo.dataDir, "shared_prefs")
    private val dataBasesDir get() = File(appContext.applicationInfo.dataDir, "databases")
    private val externalDir: File? get() = appContext.getExternalFilesDir(null)
    private val recentlyUsedDir get() = appContext.filesDir.resolve(RecentlyUsed.DIR_NAME)
    private val commonPhrasesFile get() = File(appContext.filesDir, "common_phrases.json")
    private val customFontsDir get() = File(appContext.filesDir, "fonts")
    private val nonaUserDir get() = File(appContext.filesDir, "nona_user")
    private val nonaDictsDir get() = File(appContext.filesDir, "nona_dicts")

    private fun writeFileTreeFiltered(
        srcDir: File,
        destPrefix: String,
        zipStream: ZipOutputStream,
        excludeTopLevelDirs: Set<String> = emptySet()
    ) {
        if (!srcDir.exists()) return
        val basePath = srcDir.path
        srcDir.walkTopDown()
            .onEnter { dir ->
                if (dir == srcDir) true
                else dir.parentFile != srcDir || dir.name !in excludeTopLevelDirs
            }
            .filter { it.isFile }
            .forEach { file ->
                val relPath = file.path.removePrefix(basePath).trimStart(File.separatorChar)
                if (relPath.isNotEmpty()) {
                    zipStream.putNextEntry(ZipEntry("$destPrefix/${relPath.replace(File.separatorChar, '/')}"))
                    file.inputStream().buffered().use { it.copyTo(zipStream) }
                    zipStream.closeEntry()
                }
            }
    }

    @OptIn(ExperimentalSerializationApi::class)
    fun export(
        dest: OutputStream,
        timestamp: Long = System.currentTimeMillis(),
        includeClipboard: Boolean = true
    ) = runCatching {
        if (includeClipboard) {
            ClipboardManager.checkpoint()
        }
        ZipOutputStream(dest.buffered()).use { zipStream ->
            writeFileTree(sharedPrefsDir, "shared_prefs", zipStream)
            if (includeClipboard) {
                writeFileTree(dataBasesDir, "databases", zipStream)
            } else if (dataBasesDir.isDirectory) {
                val basePath = dataBasesDir.path
                dataBasesDir.walkTopDown()
                    .filter { it.isFile && !it.name.startsWith("clbdb") }
                    .forEach { file ->
                        val relPath = file.path.removePrefix(basePath).trimStart(File.separatorChar)
                        if (relPath.isNotEmpty()) {
                            zipStream.putNextEntry(ZipEntry("databases/${relPath.replace(File.separatorChar, '/')}"))
                            file.inputStream().buffered().use { it.copyTo(zipStream) }
                            zipStream.closeEntry()
                        }
                    }
            }
            externalDir?.let { ext ->
                writeFileTreeFiltered(ext, "external", zipStream, excludeTopLevelDirs = setOf("asr"))
            }
            if (commonPhrasesFile.isFile) {
                zipStream.putNextEntry(ZipEntry("files/common_phrases.json"))
                commonPhrasesFile.inputStream().buffered().use { it.copyTo(zipStream) }
                zipStream.closeEntry()
            }
            if (customFontsDir.isDirectory) {
                writeFileTree(customFontsDir, "files/fonts", zipStream)
            }
            NonaEngineManager.withFlushedUserStore {
                if (nonaUserDir.isDirectory) {
                    writeFileTree(nonaUserDir, "files/nona_user", zipStream)
                }
                if (nonaDictsDir.isDirectory) {
                    writeFileTree(nonaDictsDir, "files/nona_dicts", zipStream)
                }
            }
            if (recentlyUsedDir.isDirectory) {
                writeFileTree(recentlyUsedDir, "recently_used", zipStream)
            }
            zipStream.putNextEntry(ZipEntry("metadata.json"))
            val pkgInfo = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
            val metadata = Metadata(
                pkgInfo.packageName,
                pkgInfo.versionCodeCompat,
                Const.versionName,
                timestamp
            )
            json.encodeToStream(metadata, zipStream)
            zipStream.closeEntry()
        }
    }

    private fun isCompatiblePackageName(pkgName: String): Boolean {
        if (pkgName == BuildConfig.APPLICATION_ID) return true
        val baseCurrent = BuildConfig.APPLICATION_ID.removeSuffix(".debug")
        val baseBackup = pkgName.removeSuffix(".debug")
        return baseCurrent == baseBackup
    }

    private fun copyDir(source: File, target: File) {
        if (source.exists() && source.isDirectory) {
            source.copyRecursively(target, overwrite = true)
        } else {
            Timber.w("Cannot import user data: path='%s'", source.path)
        }
    }

    private fun remapImportedThemePaths(themeDir: File) {
        if (!themeDir.isDirectory) return
        themeDir.listFiles { f -> f.isFile && f.extension == "json" }?.forEach { file ->
            runCatching {
                val (theme, _) = Json.decodeFromString(
                    CustomThemeSerializer.WithMigrationStatus,
                    file.readText()
                )
                val bg = theme.backgroundImage ?: return@forEach
                val croppedName = File(bg.croppedFilePath).name
                val srcName = File(bg.srcFilePath).name
                if (ThemeFilesManager.isSafeFileName(croppedName) && ThemeFilesManager.isSafeFileName(srcName)) {
                    val fixed = theme.copy(
                        backgroundImage = bg.copy(
                            croppedFilePath = File(themeDir, croppedName).absolutePath,
                            srcFilePath = File(themeDir, srcName).absolutePath
                        )
                    )
                    file.writeText(Json.encodeToString(CustomThemeSerializer, fixed))
                }
            }.onFailure { Timber.w(it, "Failed to remap theme path in %s", file.name) }
        }
    }

    fun import(src: InputStream) = runCatching {
        ZipInputStream(src).use { zipStream ->
            withTempDir { tempDir ->
                val extracted = zipStream.extract(tempDir)
                val metadataFile = extracted.find { it.name == "metadata.json" }
                    ?: errorRuntime(R.string.exception_user_data_metadata)
                val metadata = json.decodeFromString<Metadata>(metadataFile.readText())
                if (!isCompatiblePackageName(metadata.packageName)) {
                    errorRuntime(R.string.exception_user_data_package_name_mismatch)
                }
                val importedPrefs = File(tempDir, "shared_prefs")
                if (importedPrefs.isDirectory) {
                    copyDir(importedPrefs, sharedPrefsDir)
                    // Cross-variant (.debug <-> release) shared_prefs filename remapping
                    if (metadata.packageName != appContext.packageName) {
                        val srcPrefFile = File(sharedPrefsDir, "${metadata.packageName}_preferences.xml")
                        val dstPrefFile = File(sharedPrefsDir, "${appContext.packageName}_preferences.xml")
                        if (srcPrefFile.isFile) {
                            srcPrefFile.copyTo(dstPrefFile, overwrite = true)
                            srcPrefFile.delete()
                        }
                    }
                }
                val importedDbs = File(tempDir, "databases")
                if (importedDbs.isDirectory) {
                    // Close Room and clear stale clbdb-wal/-shm files before replacing SQLite databases
                    ClipboardManager.closeForRestore()
                    dataBasesDir.listFiles()?.forEach { it.deleteRecursively() }
                    copyDir(importedDbs, dataBasesDir)
                }
                externalDir?.let { ext ->
                    copyDir(File(tempDir, "external"), ext)
                    remapImportedThemePaths(File(ext, "theme"))
                }
                val importedPhrases = File(tempDir, "files/common_phrases.json")
                if (importedPhrases.isFile) {
                    commonPhrasesFile.parentFile?.mkdirs()
                    importedPhrases.copyTo(commonPhrasesFile, overwrite = true)
                    CommonPhraseManager.init(appContext)
                }
                val importedFonts = File(tempDir, "files/fonts")
                if (importedFonts.isDirectory) {
                    copyDir(importedFonts, customFontsDir)
                    FontManager.reload()
                }
                val importedUser = File(tempDir, "files/nona_user")
                val importedDicts = File(tempDir, "files/nona_dicts")
                if (importedUser.isDirectory || importedDicts.isDirectory) {
                    if (importedUser.isDirectory) {
                        nonaUserDir.deleteRecursively()
                        copyDir(importedUser, nonaUserDir)
                    }
                    if (importedDicts.isDirectory) {
                        nonaDictsDir.deleteRecursively()
                        copyDir(importedDicts, nonaDictsDir)
                    }
                    NonaEngineManager.reloadFromDisk(appContext)
                }
                copyDir(File(tempDir, "recently_used"), recentlyUsedDir)
                metadata
            }
        }
    }
}
