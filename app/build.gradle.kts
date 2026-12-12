import java.net.URI
import java.util.zip.ZipInputStream

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// ncnn (AI inference, Vulkan) prebuilt for Android, downloaded once into app/ncnn/ (not in git).
val ncnnVersion = "20261020"
val ncnnDir = file("ncnn/ncnn-$ncnnVersion-android-vulkan")

val fetchNcnn by tasks.registering {
    outputs.dir(ncnnDir)
    onlyIf { !ncnnDir.resolve("arm64-v8a/lib/libncnn.a").exists() }
    doLast {
        val url = "https://github.com/Tencent/ncnn/releases/download/$ncnnVersion/ncnn-$ncnnVersion-android-vulkan.zip"
        logger.lifecycle("Downloading $url")
        val target = file("ncnn")
        target.mkdirs()
        ZipInputStream(URI(url).toURL().openStream().buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val out = target.resolve(entry.name)
                if (entry.isDirectory) out.mkdirs() else { out.parentFile.mkdirs(); out.outputStream().use { zip.copyTo(it) } }
            }
        }
    }
}
tasks.named("preBuild") { dependsOn(fetchNcnn) }

android {
    namespace = "com.memcplay.app"
    compileSdk = 36
    // Matches the compiler ncnn was built with.
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "com.memcplay.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 10
        versionName = "1.9"

        externalNativeBuild {
            cmake {
                arguments += listOf("-DNCNN_ROOT=${ncnnDir.absolutePath}", "-DANDROID_STL=c++_static")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // Release builds are signed with a Play Store key from GitHub secrets when one is set up
    // (see README); otherwise with app/sideload.keystore. That key is not secret (its password
    // is "android"): it only keeps every sideloaded build signed the same, so updates install
    // over the old app and the library is kept.
    signingConfigs {
        create("release") {
            val path = System.getenv("MEMC_KEYSTORE")
            if (path != null && file(path).exists()) {
                storeFile = file(path)
                storePassword = System.getenv("MEMC_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("MEMC_KEY_ALIAS")
                keyPassword = System.getenv("MEMC_KEY_PASSWORD")
            } else {
                storeFile = file("sideload.keystore")
                storePassword = "android"
                keyAlias = "sideload"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    // One APK per chip type keeps the download small (VLC is large).
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all { it.systemProperty("roborazzi.test.record", "true") }
    }
    packaging {
        // Compressed native libraries: a much smaller APK to download and install.
        jniLibs { useLegacyPackaging = true }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.core:core-ktx:1.17.0")
    // VLC brings an old Fragment library; the file pickers need 1.3 or newer.
    implementation("androidx.fragment:fragment-ktx:1.8.9")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // Plays every format (MKV, AVI, WebM, HLS…), subtitles and audio tracks.
    implementation("org.videolan.android:libvlc-all:3.7.8")

    testImplementation("junit:junit:4.13.2")
    // Screenshots of the real screens on a PC (Robolectric + Roborazzi); not part of the app.
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.81.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.81.0")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
