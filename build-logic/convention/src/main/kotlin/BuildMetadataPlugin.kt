/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import com.android.build.gradle.tasks.PackageAndroidArtifact
import kotlinx.serialization.Serializable
import org.gradle.api.DefaultTask
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.register

/**
 * Add task `generateBuildMetadata${Variant}` (configuration-cache safe).
 */
@Suppress("unused")
class BuildMetadataPlugin : Plugin<Project> {

    override fun apply(target: Project) {
        val verName = target.buildVersionName
        val commitHash = target.buildCommitHash
        val timestamp = target.buildTimestamp

        target.extensions.configure<ApplicationExtension> {
            buildFeatures {
                buildConfig = true
            }
            defaultConfig {
                buildConfigField("String", "BUILD_GIT_HASH", "\"$commitHash\"")
                buildConfigField("long", "BUILD_TIME", "${timestamp}L")
            }
        }
        target.extensions.configure<ApplicationAndroidComponentsExtension> {
            onVariants { variant ->
                val variantName = variant.name.capitalized()
                target.afterEvaluate {
                    target.tasks.register<BuildMetadataTask>("generateBuildMetadata${variantName}") {
                        val packageTask =
                            target.tasks.getByName("package${variantName}") as PackageAndroidArtifact
                        mustRunAfter(packageTask)
                        val fileName = target.path.let {
                            val suffix = if (it == ":app") "" else it.replace(':', '.')
                            "build-metadata${suffix}.json"
                        }
                        this.versionName.set(verName)
                        this.commitHash.set(commitHash)
                        this.timestamp.set(timestamp)
                        outputFile.set(packageTask.outputDirectory.file(fileName))
                    }.also {
                        target.tasks.getByName("assemble${variantName}").dependsOn(it)
                    }
                }
            }
        }
    }

    abstract class BuildMetadataTask : DefaultTask() {
        @Serializable
        data class BuildMetadata(
            val versionName: String,
            val commitHash: String,
            val timestamp: String
        )

        @get:Input
        abstract val versionName: Property<String>

        @get:Input
        abstract val commitHash: Property<String>

        @get:Input
        abstract val timestamp: Property<String>

        @get:OutputFile
        abstract val outputFile: RegularFileProperty

        @TaskAction
        fun execute() {
            val metadata = BuildMetadata(versionName.get(), commitHash.get(), timestamp.get())
            outputFile.get().asFile.writeText(json.encodeToString(metadata))
        }
    }
}
