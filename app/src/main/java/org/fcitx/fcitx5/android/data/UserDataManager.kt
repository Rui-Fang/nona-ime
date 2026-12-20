/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2025 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToStream
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.data.clipboard.CommonPhraseManager
import org.fcitx.fcitx5.android.data.theme.FontManager
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.utils.Const
import org.fcitx.fcitx5.android.utils.appContext
import org.fcitx.fcitx5.android.utils.errorRuntime
import org.fcitx.fcitx5.android.utils.extract
import org.fcitx.fcitx5.android.utils.versionCodeCompat
import org.fcitx.fcitx5.android.utils.withTempDir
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
            if (related.path != "") {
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

    private val sharedPrefsDir = File(appContext.applicationInfo.dataDir, "shared_prefs")
    private val dataBasesDir = File(appContext.applicationInfo.dataDir, "databases")
    private val externalDir: File? get() = appContext.getExternalFilesDir(null)
    private val recentlyUsedDir = appContext.filesDir.resolve(RecentlyUsed.DIR_NAME)
    private val commonPhrasesFile = File(appContext.filesDir, "common_phrases.json")
    private val customFontsDir = File(appContext.filesDir, "fonts")
    private val nonaUserDir = File(appContext.filesDir, "nona_user")
    private val nonaDictsDir = File(appContext.filesDir, "nona_dicts")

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
        ZipOutputStream(dest.buffered()).use { zipStream ->
            // shared_prefs
            writeFileTree(sharedPrefsDir, "shared_prefs", zipStream)
            // databases (optionally exclude clipboard history database `clbdb*`)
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
            // external (exclude bulky static offline ASR models under external/asr/)
            externalDir?.let { ext ->
                writeFileTreeFiltered(ext, "external", zipStream, excludeTopLevelDirs = setOf("asr"))
            }
            // internal common phrases & custom fonts
            if (commonPhrasesFile.isFile) {
                zipStream.putNextEntry(ZipEntry("files/common_phrases.json"))
                commonPhrasesFile.inputStream().buffered().use { it.copyTo(zipStream) }
                zipStream.closeEntry()
            }
            if (customFontsDir.isDirectory) {
                writeFileTree(customFontsDir, "files/fonts", zipStream)
            }
            if (nonaUserDir.isDirectory) {
                writeFileTree(nonaUserDir, "files/nona_user", zipStream)
            }
            if (nonaDictsDir.isDirectory) {
                writeFileTree(nonaDictsDir, "files/nona_dicts", zipStream)
            }
            if (recentlyUsedDir.isDirectory) {
                writeFileTree(recentlyUsedDir, "recently_used", zipStream)
            }
            // metadata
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
        val exists = source.exists()
        val isDir = source.isDirectory
        if (exists && isDir) {
            source.copyRecursively(target, overwrite = true)
        } else {
            Timber.w("Cannot import user data: path='${source.path}', exists=$exists, isDir=$isDir")
        }
    }

    fun import(src: InputStream) = runCatching {
        ZipInputStream(src).use { zipStream ->
            withTempDir { tempDir ->
                val extracted = zipStream.extract(tempDir)
                val metadataFile = extracted.find { it.name == "metadata.json" }
                    ?: errorRuntime(R.string.exception_user_data_metadata)
                val metadata = json.decodeFromString<Metadata>(metadataFile.readText())
                if (!isCompatiblePackageName(metadata.packageName))
                    errorRuntime(R.string.exception_user_data_package_name_mismatch)
                copyDir(File(tempDir, "shared_prefs"), sharedPrefsDir)
                copyDir(File(tempDir, "databases"), dataBasesDir)
                externalDir?.let { ext -> copyDir(File(tempDir, "external"), ext) }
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
                if (importedUser.isDirectory) {
                    nonaUserDir.deleteRecursively()
                    copyDir(importedUser, nonaUserDir)
                }
                val importedDicts = File(tempDir, "files/nona_dicts")
                if (importedDicts.isDirectory) {
                    nonaDictsDir.deleteRecursively()
                    copyDir(importedDicts, nonaDictsDir)
                }
                // keep importing recently_used for backwords compatibility
                copyDir(File(tempDir, "recently_used"), recentlyUsedDir)
                metadata
            }
        }
    }
}