import groovy.json.JsonSlurper
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.chaquo.python")
}

android {
    namespace = "dev.localbridge.launcher"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.localbridge.launcher"
        minSdk = 24
        targetSdk = 35
        versionCode = 10
        versionName = "0.5.5-dev.5"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    val releaseStoreFile = project.findProperty("releaseStoreFile") as String?
    signingConfigs {
        if (!releaseStoreFile.isNullOrBlank()) {
            create("release") {
                storeFile = file(releaseStoreFile)
                storePassword = project.findProperty("releaseStorePassword") as String?
                keyAlias = project.findProperty("releaseKeyAlias") as String?
                keyPassword = project.findProperty("releaseKeyPassword") as String?
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfigs.findByName("release")?.let {
                signingConfig = it
            }
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        aidl = true
    }

    androidResources {
        noCompress += listOf("unity3d", "zip")
    }

    sourceSets {
        getByName("main").java.srcDir(layout.buildDirectory.dir("generated/source/gameTargets"))
    }
}

val gameTargetsJsonFile = layout.projectDirectory.file("src/main/python/game_targets.json")
val generatedGameTargetsDir = layout.buildDirectory.dir("generated/source/gameTargets")

@Suppress("UNCHECKED_CAST")
fun loadGameTargetsManifest(jsonFile: java.io.File): Map<String, Any?> {
    if (!jsonFile.isFile) {
        throw GradleException("Missing game targets manifest: ${jsonFile.absolutePath}")
    }
    return JsonSlurper().parse(jsonFile) as Map<String, Any?>
}

val generateGameTargets by tasks.registering {
    inputs.file(gameTargetsJsonFile)
    outputs.dir(generatedGameTargetsDir)
    doLast {
        @Suppress("UNCHECKED_CAST")
        val manifest = loadGameTargetsManifest(gameTargetsJsonFile.asFile)
        @Suppress("UNCHECKED_CAST")
        val orig = manifest["logic_original"] as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val patched = manifest["logic_patched"] as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val regions = manifest["regions"] as Map<String, Map<String, Any?>>
        val asia = regions["as"] ?: throw GradleException("Missing 'as' region in game_targets.json")
        val us = regions["us"] ?: throw GradleException("Missing 'us' region in game_targets.json")
        val defaultRegion = manifest["default_region"].toString()

        val origSize = (orig["size_bytes"] as Number).toLong()
        val origSha = orig["sha256"].toString().lowercase()
        val patchedSize = (patched["size_bytes"] as Number).toLong()
        val patchedSha = patched["sha256"].toString().lowercase()

        fun q(v: Any?): String =
            "\"" + v.toString().replace("\\", "\\\\").replace("\"", "\\\"") + "\""

        val outFile = generatedGameTargetsDir.get()
            .file("dev/localbridge/launcher/game/GeneratedGameTargets.kt")
            .asFile
        outFile.parentFile.mkdirs()
        outFile.writeText(
            """
            package dev.localbridge.launcher.game

            // Auto-generated from app/src/main/python/game_targets.json. Do not edit manually.
            object GeneratedGameTargets {
                const val DEFAULT_REGION_KEY: String = ${q(defaultRegion)}

                const val LOGIC_ORIGINAL_SIZE_BYTES: Long = ${origSize}L
                const val LOGIC_ORIGINAL_SHA256: String = ${q(origSha)}

                const val LOGIC_PATCHED_SIZE_BYTES: Long = ${patchedSize}L
                const val LOGIC_PATCHED_SHA256: String = ${q(patchedSha)}

                const val ASIA_ID: String = ${q(asia["id"])}
                const val ASIA_REGION_KEY: String = "as"
                const val ASIA_LABEL: String = ${q(asia["label"])}
                const val ASIA_PACKAGE_NAME: String = ${q(asia["package_name"])}
                const val ASIA_BACKUP_DIR_NAME: String = ${q(asia["backup_dir_name"])}

                const val US_ID: String = ${q(us["id"])}
                const val US_REGION_KEY: String = "us"
                const val US_LABEL: String = ${q(us["label"])}
                const val US_PACKAGE_NAME: String = ${q(us["package_name"])}
                const val US_BACKUP_DIR_NAME: String = ${q(us["backup_dir_name"])}
            }
            """.trimIndent() + "\n",
            Charsets.UTF_8,
        )
    }
}

val verifyOfflinePatchAsset by tasks.registering {
    val patchFileProvider = layout.projectDirectory.file("src/main/assets/patches/logic_offline.unity3d")
    inputs.file(gameTargetsJsonFile)
    inputs.file(patchFileProvider).optional()
    doLast {
        @Suppress("UNCHECKED_CAST")
        val manifest = loadGameTargetsManifest(gameTargetsJsonFile.asFile)
        @Suppress("UNCHECKED_CAST")
        val patched = manifest["logic_patched"] as Map<String, Any?>
        val expectedSize = (patched["size_bytes"] as Number).toLong()
        val expectedSha256 = patched["sha256"].toString().lowercase()
        val patchFile = patchFileProvider.asFile
        if (!patchFile.isFile) {
            throw GradleException(
                "Missing required offline patch asset: ${patchFile.absolutePath}"
            )
        }
        val actualSize = patchFile.length()
        if (actualSize != expectedSize) {
            throw GradleException(
                "Invalid offline patch asset size for ${patchFile.name}: expected $expectedSize bytes, got $actualSize bytes"
            )
        }
        val digest = MessageDigest.getInstance("SHA-256")
        patchFile.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
        if (actualSha256 != expectedSha256) {
            throw GradleException(
                "Invalid offline patch asset SHA-256 for ${patchFile.name}: expected $expectedSha256, got $actualSha256"
            )
        }
    }
}

tasks.withType<KotlinCompile>().configureEach {
    dependsOn(generateGameTargets)
}

tasks.configureEach {
    if (name == "preBuild") {
        dependsOn(generateGameTargets)
    }
    if (name in setOf("mergeDebugAssets", "mergeReleaseAssets", "packageDebug", "packageRelease")) {
        dependsOn(verifyOfflinePatchAsset)
    }
}

chaquopy {
    defaultConfig {
        version = "3.11"
        pip {
            install("zstandard")
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")

    val shizukuVersion = "13.1.5"
    implementation("dev.rikka.shizuku:api:$shizukuVersion")
    implementation("dev.rikka.shizuku:provider:$shizukuVersion")

    testImplementation("junit:junit:4.13.2")
}
