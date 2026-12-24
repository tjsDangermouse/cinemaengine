import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// The version lives in version.properties at the repo root (see the comment there).
val appVersionName: String = Properties().apply {
    rootProject.file("version.properties").inputStream().use { load(it) }
}.getProperty("versionName")
val appVersionCode: Int = run {
    val parts = appVersionName.split('.').map { it.toInt() }
    require(parts.size == 3 && parts.all { it in 0..99 }) { "versionName must be MAJOR.MINOR.PATCH, each 0-99: $appVersionName" }
    parts[0] * 10000 + parts[1] * 100 + parts[2]
}

// FFmpeg is built separately by native/ffmpeg/build_ffmpeg.sh into native/ffmpeg/out/<abi>.
val ffmpegRoot = rootProject.file("native/ffmpeg/out")
// The Fire TV target is armeabi-v7a only. -PcinemaEngineAbis=arm64-v8a exists solely for
// smoke tests on 64-bit-only emulators.
val targetAbis: List<String> = (findProperty("cinemaEngineAbis") as String? ?: "armeabi-v7a")
    .split(',').map { it.trim() }.filter { it.isNotEmpty() }

// The licence texts (LICENSES/ and the app's own LICENSE) go into the APK, for Settings > About > Licences.
val licenceAssets by tasks.registering(Sync::class) {
    from(rootProject.file("LICENSES"))
    from(rootProject.file("LICENSE")) { rename { "CinemaEngine-MIT.txt" } }
    into(layout.buildDirectory.dir("generated/licenceAssets/licences"))
}

android {
    namespace = "dev.cinemaengine"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "dev.cinemaengine"
        // Fire OS 8 is Android 11 (API 30). Nothing older is supported.
        minSdk = 30
        targetSdk = 30
        versionCode = appVersionCode
        versionName = appVersionName

        ndk {
            abiFilters += targetAbis
        }
        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DFFMPEG_ROOT=${ffmpegRoot.absolutePath}",
                )
                cppFlags += listOf("-std=c++17", "-Wall", "-Wextra")
            }
        }
    }

    signingConfigs {
        // Release builds are signed with a key you keep outside the repo.
        // Provide it through ~/.gradle/gradle.properties or environment variables:
        //   CINEMAENGINE_KEYSTORE, CINEMAENGINE_KEYSTORE_PASSWORD,
        //   CINEMAENGINE_KEY_ALIAS, CINEMAENGINE_KEY_PASSWORD
        create("release") {
            val ks = providers.gradleProperty("CINEMAENGINE_KEYSTORE")
                .orElse(providers.environmentVariable("CINEMAENGINE_KEYSTORE")).orNull
            if (ks != null) {
                storeFile = file(ks)
                storePassword = providers.gradleProperty("CINEMAENGINE_KEYSTORE_PASSWORD")
                    .orElse(providers.environmentVariable("CINEMAENGINE_KEYSTORE_PASSWORD")).orNull
                keyAlias = providers.gradleProperty("CINEMAENGINE_KEY_ALIAS")
                    .orElse(providers.environmentVariable("CINEMAENGINE_KEY_ALIAS")).orNull
                keyPassword = providers.gradleProperty("CINEMAENGINE_KEY_PASSWORD")
                    .orElse(providers.environmentVariable("CINEMAENGINE_KEY_PASSWORD")).orNull
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            isJniDebuggable = true
        }
        // The build for daily use on the Fire TV: shrunk and optimised by R8, and Compose's baseline
        // profiles installed (profileinstaller), so the UI's code is compiled ahead. The debug build
        // runs Compose several times slower: flying down the library stalled for 200-340 ms a frame
        // in it, against one frame over 50 ms optimised (23 Dec). The debug build is for the emulator.
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            val release = signingConfigs.getByName("release")
            signingConfig = if (release.storeFile != null) release else signingConfigs.getByName("debug")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }

    // Package the prebuilt FFmpeg shared libraries next to libcinemaengine.so.
    sourceSets {
        getByName("main") {
            jniLibs.srcDirs(targetAbis.map { "${ffmpegRoot.absolutePath}/$it/jniLibs" })
            assets.srcDir(layout.buildDirectory.dir("generated/licenceAssets"))
        }
    }

    lint {
        // Sideloaded APK for Fire OS 8 (API 30); Google Play's target-SDK policy does not apply,
        // and targeting 30 keeps Android 11 storage and audio behaviour on the target device.
        disable += "ExpiredTargetSdkVersion"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    testOptions {
        // Engine classes log through android.util.Log; return defaults instead of throwing in JVM tests.
        unitTests.isReturnDefaultValues = true
        // The SSDP loopback round-trip test pins the loopback interface, which macOS's dual-stack
        // Java sockets do not honour for IPv4 multicast. The app itself never pins an interface.
        unitTests.all { it.systemProperty("java.net.preferIPv4Stack", "true") }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        jniLibs {
            // Keep native libraries uncompressed and page-aligned in the APK.
            useLegacyPackaging = false
        }
    }
}

tasks.named("preBuild") { dependsOn(licenceAssets) }

val checkFfmpeg by tasks.registering {
    doLast {
        targetAbis.forEach { abi ->
            if (!ffmpegRoot.resolve("$abi/include/libavformat/avformat.h").exists()) {
                throw GradleException(
                    "FFmpeg not built for $abi. Run ./native/ffmpeg/build_ffmpeg.sh $abi first (see README.md)."
                )
            }
        }
    }
}
tasks.matching { it.name.startsWith("configureCMake") || it.name.startsWith("buildCMake") }
    .configureEach { dependsOn(checkFfmpeg) }

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.tv.material)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.security.crypto)
    implementation(libs.media3.exoplayer)
    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit)
    // Real org.json for JVM tests (android.jar only has stubs).
    testImplementation(libs.org.json)
}
