/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2024-2026 Nona IME Contributors
 */

import com.android.build.api.dsl.ApkSigningConfig
import org.gradle.accessors.dm.LibrariesForLibs
import org.gradle.api.NamedDomainObjectContainer
import org.gradle.api.Project
import org.gradle.kotlin.dsl.the
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

fun Project.runCmd(cmd: String, defaultValue: String = ""): String {
    val output = providers.exec {
        commandLine = cmd.split(" ")
        isIgnoreExitValue = true
    }
    return if (output.result.get().exitValue == 0) {
        output.standardOutput.asText.get().trim().ifEmpty { defaultValue }
    } else {
        defaultValue
    }
}

val Project.libs get() = the<LibrariesForLibs>()

val Project.buildToolsVersion
    get() = ep("BUILD_TOOLS_VERSION", "buildTools") { Versions.defaultBuildTools }

val Project.buildVersionName
    get() = ep("BUILD_VERSION_NAME", "buildVersionName") {
        runCmd("git describe --tags --match v* --long --always", Versions.baseVersionName)
    }

val Project.buildCommitHash
    get() = ep("BUILD_COMMIT_HASH", "buildCommitHash") {
        runCmd("git rev-parse HEAD", "N/A")
    }

val Project.buildTimestamp
    get() = ep("BUILD_TIMESTAMP", "buildTimestamp") {
        val gitSec = runCmd("git show -s --format=%ct HEAD", "").toLongOrNull()
        if (gitSec != null && gitSec > 0L) (gitSec * 1000L).toString() else "0"
    }

val Project.buildAbiOverride: String?
    get() = epn("BUILD_ABI", "buildABI")

val Project.signKeyBase64: String?
    get() = epn("SIGN_KEY_BASE64", "signKeyBase64")

val Project.signKeyFile: String?
    get() = epn("SIGN_KEY_FILE", "signKeyFile")

val Project.signKey: File?
    get() {
        signKeyFile?.let {
            val file = File(it)
            if (file.exists()) return file
        }
        @OptIn(ExperimentalEncodingApi::class)
        signKeyBase64?.let { raw ->
            val cleaned = raw.filterNot(Char::isWhitespace)
            val decoded = runCatching { Base64.decode(cleaned) }.getOrElse { e ->
                println(e.localizedMessage ?: e.stackTraceToString())
                return null
            }
            val expectedDigest = MessageDigest.getInstance("SHA-256").digest(decoded)
            val shaPrefix = expectedDigest
                .take(8)
                .joinToString("") { "%02x".format(it) }
            // Keep decoded keystore in Gradle's user-private cache (outside app/build and world-writable /tmp)
            val dir = File(gradle.gradleUserHomeDir, "caches/nona-ime-signing")
            if (Files.isSymbolicLink(dir.toPath())) {
                throw IllegalStateException("Refusing to use symlinked signing directory: ${dir.absolutePath}")
            }
            if (!dir.exists() && !dir.mkdirs()) {
                throw IllegalStateException("Failed to create private signing directory: ${dir.absolutePath}")
            }
            runCatching {
                Files.setPosixFilePermissions(dir.toPath(), PosixFilePermissions.fromString("rwx------"))
            }.onFailure {
                dir.setReadable(false, false)
                dir.setReadable(true, true)
                dir.setWritable(false, false)
                dir.setWritable(true, true)
                dir.setExecutable(false, false)
                dir.setExecutable(true, true)
            }
            val file = File(dir, "sign-$shaPrefix.ks")
            if (Files.isSymbolicLink(file.toPath())) {
                throw IllegalStateException("Refusing to write to symlinked signing keystore: ${file.absolutePath}")
            }
            val matchesExisting = file.isFile && runCatching {
                MessageDigest.getInstance("SHA-256").digest(file.readBytes()).contentEquals(expectedDigest)
            }.getOrDefault(false)
            if (!matchesExisting) {
                val tmp = File(dir, "sign-$shaPrefix.ks.tmp")
                if (Files.isSymbolicLink(tmp.toPath())) {
                    throw IllegalStateException("Refusing to write to symlinked temp keystore: ${tmp.absolutePath}")
                }
                tmp.writeBytes(decoded)
                runCatching {
                    Files.setPosixFilePermissions(tmp.toPath(), PosixFilePermissions.fromString("rw-------"))
                }.onFailure {
                    tmp.setReadable(false, false)
                    tmp.setReadable(true, true)
                    tmp.setWritable(false, false)
                    tmp.setWritable(true, true)
                }
                if (!tmp.renameTo(file)) {
                    file.writeBytes(decoded)
                    tmp.delete()
                }
            }
            runCatching {
                Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-------"))
            }.onFailure {
                file.setReadable(false, false)
                file.setReadable(true, true)
                file.setWritable(false, false)
                file.setWritable(true, true)
            }
            return file
        }
        return null
    }

val Project.signKeyPwd: String?
    get() = epn("SIGN_KEY_PWD", "signKeyPwd")

val Project.signKeyAlias: String?
    get() = epn("SIGN_KEY_ALIAS", "signKeyAlias")

fun NamedDomainObjectContainer<out ApkSigningConfig>.fromProjectEnv(project: Project): ApkSigningConfig? {
    val keyFile = project.signKey ?: return null
    val name = "release"
    return findByName(name) ?: create(name) {
        storeFile = keyFile
        storePassword = project.signKeyPwd
        keyAlias = project.signKeyAlias
        keyPassword = project.signKeyPwd
        enableV1Signing = true
        enableV2Signing = true
        enableV3Signing = true
    }
}
