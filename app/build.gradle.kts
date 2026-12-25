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
        versionCode = 3
        versionName = "0.5.2"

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
        noCompress += "unity3d"
    }
}

val verifyOfflinePatchAsset by tasks.registering {
    val patchFileProvider = layout.projectDirectory.file("src/main/assets/patches/logic_offline.unity3d")
    inputs.file(patchFileProvider).optional()
    doLast {
        val expectedSize = 13_095_904L
        val expectedSha256 = "ba9f4c1530bd109ae1394717b77cf9a1142a5c2085fec4af8bea48a4fb997eb4"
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

tasks.configureEach {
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
