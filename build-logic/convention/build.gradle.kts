import org.gradle.accessors.dm.LibrariesForLibs

plugins {
    `kotlin-dsl`
    kotlin("plugin.serialization") version embeddedKotlinVersion
    `java-gradle-plugin`
}

group = "online.rayf.nonaime.build_logic"
version = "0.3.0"

java {
    withSourcesJar()
}

dependencies {
    compileOnly(libs.android.gradlePlugin)
    compileOnly(libs.kotlin.gradlePlugin)
    compileOnly(libs.aboutlibraries.plugin)
    implementation(libs.kotlinx.serialization.json)
    implementation(files(LibrariesForLibs::class.java.protectionDomain.codeSource.location))
}

gradlePlugin {
    plugins {
        register("androidAppConvention") {
            id = "online.rayf.nonaime.app-convention"
            implementationClass = "AndroidAppConventionPlugin"
        }
        register("buildMetadata") {
            id = "online.rayf.nonaime.build-metadata"
            implementationClass = "BuildMetadataPlugin"
        }
    }
}
