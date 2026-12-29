plugins {
    id("com.android.application")
}
val withOmt = providers.gradleProperty("withOmt").map(String::toBoolean).orElse(false)
val withVoice = providers.gradleProperty("withMobileVoice").map(String::toBoolean).orElse(false)
val withSceneSwitcher = providers.gradleProperty("withSceneSwitcher").map(String::toBoolean).orElse(false)
val obsCoreOnly = providers.gradleProperty("obsCoreOnly").map(String::toBoolean).orElse(false)
val obsDynamicFeatures = providers.gradleProperty("obsDynamicFeatures").map(String::toBoolean).orElse(false)
val obsLegacyJniPackaging = providers.gradleProperty("obsLegacyJniPackaging").map(String::toBoolean).orElse(false)
val isReleaseRequested = gradle.startParameter.taskNames.any { it.contains("Release", ignoreCase = true) }
val allowProprietaryRelease = providers.gradleProperty("allowProprietaryRelease").map(String::toBoolean).orElse(false)
val excludeProprietary = providers.gradleProperty("excludeProprietary").map(String::toBoolean)
    .orElse(isReleaseRequested && !allowProprietaryRelease.get())
val localNdiExists = file("../../out/android/jniLibs/arm64-v8a/libndi.so").isFile
val withNdi = providers.gradleProperty("withNdi").map(String::toBoolean).orElse(!excludeProprietary.get() && localNdiExists)
val isRegressionApp = providers.gradleProperty("egmRegressionApp").orNull == "true"
val qt6AndroidDir = providers.gradleProperty("qt6AndroidDir")
    .orElse(providers.environmentVariable("QT6_ANDROID_DIR"))
    .orElse("../../tools/qt6/6.9.3/android_arm64_v8a")
    .get()
val obsPgoMode = providers.gradleProperty("obsPgoMode").orElse("OFF").get()
require(obsPgoMode in listOf("OFF", "GENERATE", "USE")) { "Invalid obsPgoMode" }
val obsPgoProfile = providers.gradleProperty("obsPgoProfile").orElse("").get()
val distributableAssets = tasks.register<Sync>("stageDistributableAssets") {
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
    from("src/main/assets")
    if (withVoice.get()) from("../../out/mobile-plugins/stage/assets")
    val stagedAssets = file("../../out/android/staged-assets")
    if (stagedAssets.exists()) {
        from(stagedAssets)
    }
    if (withOmt.get()) {
        from("../../out/omt-arm64/notices") { into("licenses/omt") }
    }
    if (withSceneSwitcher.get()) {
        from("../../out/android-scene-switcher/assets") {
            // OCR and speech extensions are excluded from the Android prototype.
            exclude("obs-modules/core/advanced-scene-switcher/res/ocr/**")
            exclude("obs-modules/core/advanced-scene-switcher/res/speech/**")
        }
    }
    val keepObsLocales = setOf("en-US.ini", "en-GB.ini", "es-ES.ini", "pt-BR.ini", "pt-PT.ini")
    exclude { details ->
        val path = details.relativePath.pathString
        !details.isDirectory &&
            path.contains("/locale/") &&
            path.endsWith(".ini") &&
            details.name !in keepObsLocales
    }
    exclude(
        "web-remote/canvaskit/experimental_webparagraph/**",
        "web-remote/canvaskit/wimp.wasm",
        "web-remote/canvaskit/wimp.js",
        "web-remote/assets/NOTICES",
    )
    if (isReleaseRequested && !isRegressionApp) {
        exclude("libobs/android-test.png", "chat-test/**")
    }
    if (excludeProprietary.get() || obsCoreOnly.get()) {
        exclude("vtuber/live2dcubismcore.min.js", "**/live2dcubismcore.min.js")
    }
    if (obsCoreOnly.get()) {
        exclude("models/selfie_segmenter_landscape.tflite", "obs-modules/core/vlc-video/**")
    }
    if (obsDynamicFeatures.get()) {
        exclude(
            "models/hand_landmarker.task",
            "models/face_landmarker.task",
            "models/selfie_segmenter_landscape.tflite",
            "obs-modules/core/vlc-video/**",
        )
    }
    into(layout.buildDirectory.dir("generated/distributableAssets"))
}

android {
    namespace = "org.obsandroid.port"
    compileSdk = 36
    ndkVersion = "29.0.14206865"
    buildFeatures { buildConfig = true }
    androidResources {
        localeFilters += listOf("es", "en", "pt")
    }
    defaultConfig {
        applicationId = if (providers.gradleProperty("egmRegressionApp").orNull == "true")
            "org.obsandroid.port.egmtest" else "org.obsandroid.port"
        resValue("bool", "obs_regression_probes", if (providers.gradleProperty("egmRegressionApp").orNull == "true") "true" else "false")
        minSdk = 29
        targetSdk = 36
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = providers.gradleProperty("obsVersionCode").orElse("2026121501").get().toInt()
        versionName = providers.gradleProperty("obsVersionName").orElse("0.7.0").get() + "+" + providers.gradleProperty("obsBuildRevision").orElse("local").get().also {
            require(it.matches(Regex("[a-zA-Z0-9.-]{1,48}"))) { "Invalid build revision" }
        }
        buildConfigField("String", "OBS_PGO_MODE", "\"$obsPgoMode\"")
        buildConfigField("boolean", "OBS_DYNAMIC_FEATURES", obsDynamicFeatures.get().toString())
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild { cmake { arguments += "-DANDROID_STL=c++_shared" } }
        externalNativeBuild { cmake {
            arguments += "-DOBS_ALPHA_SCALAR=" + if (providers.gradleProperty("obsAlphaScalar").orNull == "true") "ON" else "OFF"
            val obsRustMediaProp = providers.gradleProperty("obsRustMedia").orNull
            arguments += "-DOBS_RUST_MEDIA=" + when (obsRustMediaProp) {
                "true", "ON" -> "ON"
                "false", "OFF" -> "OFF"
                else -> "AUTO"
            }
            arguments += "-DOBS_RUST_LEVELS=" + if (providers.gradleProperty("obsRustLevels").orNull == "true") "ON" else "OFF"
            arguments += listOf("-DOBS_ANDROID_PGO_MODE=$obsPgoMode", "-DOBS_ANDROID_PGO_PROFILE=$obsPgoProfile")
        } }
    }
    signingConfigs {
        val ksPath = providers.gradleProperty("releaseKeystorePath")
            .orElse(providers.environmentVariable("KEYSTORE_PATH")).orNull
        if (!ksPath.isNullOrBlank()) {
            create("release") {
                storeFile = file(ksPath)
                storePassword = providers.gradleProperty("releaseKeystorePassword")
                    .orElse(providers.environmentVariable("KEYSTORE_PASSWORD")).orNull
                keyAlias = providers.gradleProperty("releaseKeyAlias")
                    .orElse(providers.environmentVariable("KEY_ALIAS")).orNull
                keyPassword = providers.gradleProperty("releaseKeyPassword")
                    .orElse(providers.environmentVariable("KEY_PASSWORD")).orNull
            }
        }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            ndk {
                debugSymbolLevel = providers.gradleProperty("obsDebugSymbolLevel").orElse("NONE").get()
            }
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.30.8" } }
    sourceSets.getByName("main").jniLibs.srcDir("../../out/android/jniLibs")
    if (withVoice.get()) sourceSets.getByName("main").jniLibs.srcDir("../../out/mobile-plugins/stage/jniLibs")
    if (withOmt.get()) {
        sourceSets.getByName("main").jniLibs.srcDir("../../out/android-omt/jniLibs")
    }
    if (withSceneSwitcher.get()) {
        sourceSets.getByName("main").jniLibs.srcDir("../../out/android-scene-switcher/jniLibs")
    }
    sourceSets.getByName("main").java.srcDir("$qt6AndroidDir/src/android/java/src")
    sourceSets.getByName("main").assets.setSrcDirs(
        listOf(layout.buildDirectory.dir("generated/distributableAssets"))
    )
    if (obsDynamicFeatures.get()) {
        dynamicFeatures += setOf(":feature_qt", ":feature_vlc", ":feature_ai", ":feature_ndi")
    }
    packaging {
        dex {
            // Direct mmap from APK on minSdk >= 29 (eliminates DEX decompression RAM & cold-start overhead).
            useLegacyPackaging = false
        }
        jniLibs {
            // Direct 16 KB-aligned mmap from APK (saves ~160 MB on internal storage; opt into legacy via -PobsLegacyJniPackaging=true).
            useLegacyPackaging = obsLegacyJniPackaging.get()
            if (excludeProprietary.get() || !withNdi.get() || obsCoreOnly.get() || obsDynamicFeatures.get()) {
                excludes += "**/libndi.so"
            }
            if (obsCoreOnly.get() || obsDynamicFeatures.get()) {
                excludes += listOf(
                    "**/libvlc.so",
                    "**/libvlc-video.so",
                    "**/libQt6*.so",
                    "**/libplugins_*.so",
                    "**/libobs-qt*.so",
                )
            }
            if (obsDynamicFeatures.get()) {
                excludes += listOf(
                    "**/libobs-studio_arm64-v8a.so",
                    "**/libfrontend-tools.so",
                    "**/libdownstream-keyer.so",
                    "**/libmediapipe_tasks_jni.so",
                )
            }
            pickFirsts += "**/libc++_shared.so"
        }
        resources {
            excludes += listOf(
                "DebugProbesKt.bin",
                "META-INF/*.kotlin_module",
                "META-INF/*.version",
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
tasks.named("preBuild") { dependsOn(distributableAssets) }

dependencies {
    // Real Mozilla Firefox engine (GeckoView ARM64) for docks, sources and chats
    implementation("org.mozilla.geckoview:geckoview-arm64-v8a:148.0.20260309125808")
    implementation(files(
        "$qt6AndroidDir/jar/Qt6Android.jar",
        "$qt6AndroidDir/jar/Qt6AndroidNetwork.jar"
    ))
    // Apache-2.0 MediaPipe Tasks runtime. The TFLite/task models are bundled in assets (or :feature_ai on Play Feature Delivery builds).
    implementation("com.google.mediapipe:tasks-vision:0.10.35")
    // Play Feature Delivery runtime for on-demand heavy modules (Qt, VLC, MediaPipe AI, NDI)
    implementation("com.google.android.play:feature-delivery:2.1.0")
    // Flutter Add-to-App Studio UI (AOT release ARM64 for smooth 60 FPS UI & low RAM)
    implementation("org.obsandroid.obs_flutter_ui:flutter_release:1.0")
    androidTestImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
}
