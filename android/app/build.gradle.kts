plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
val withOmt = providers.gradleProperty("withOmt").map(String::toBoolean).orElse(false)
val withSceneSwitcher = providers.gradleProperty("withSceneSwitcher").map(String::toBoolean).orElse(false)
val withNdi = providers.gradleProperty("withNdi").map(String::toBoolean).orElse(false)
val obsPgoMode = providers.gradleProperty("obsPgoMode").orElse("OFF").get()
require(obsPgoMode in listOf("OFF", "GENERATE", "USE")) { "Invalid obsPgoMode" }
val obsPgoProfile = providers.gradleProperty("obsPgoProfile").orElse("").get()
val distributableAssets = tasks.register<Sync>("stageDistributableAssets") {
    from("src/main/assets")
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
    exclude("vtuber/live2dcubismcore.min.js", "**/live2dcubismcore.min.js")
    into(layout.buildDirectory.dir("generated/distributableAssets"))
}

android {
    namespace = "org.obsandroid.port"
    compileSdk = 36
    ndkVersion = "29.0.14206865"
    buildFeatures { buildConfig = true }
    defaultConfig {
        applicationId = if (providers.gradleProperty("egmRegressionApp").orNull == "true")
            "org.obsandroid.port.egmtest" else "org.obsandroid.port"
        resValue("bool", "obs_regression_probes", if (providers.gradleProperty("egmRegressionApp").orNull == "true") "true" else "false")
        minSdk = 29
        targetSdk = 36
        versionCode = 2026121001
        versionName = "0.6.0+" + providers.gradleProperty("obsBuildRevision").orElse("local").get().also {
            require(it.matches(Regex("[a-zA-Z0-9.-]{1,48}"))) { "Invalid build revision" }
        }
        buildConfigField("String", "OBS_PGO_MODE", "\"$obsPgoMode\"")
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild { cmake { arguments += "-DANDROID_STL=c++_shared" } }
        externalNativeBuild { cmake {
            arguments += listOf("-DOBS_ANDROID_PGO_MODE=$obsPgoMode", "-DOBS_ANDROID_PGO_PROFILE=$obsPgoProfile")
        } }
    }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.30.8" } }
    sourceSets.getByName("main").jniLibs.srcDir("../../out/android/jniLibs")
    if (withOmt.get()) {
        sourceSets.getByName("main").jniLibs.srcDir("../../out/android-omt/jniLibs")
    }
    if (withSceneSwitcher.get()) {
        sourceSets.getByName("main").jniLibs.srcDir("../../out/android-scene-switcher/jniLibs")
    }
    sourceSets.getByName("main").java.srcDir("../../tools/qt6/6.9.3/android_arm64_v8a/src/android/java/src")
    sourceSets.getByName("main").assets.setSrcDirs(
        listOf(layout.buildDirectory.dir("generated/distributableAssets"))
    )
    packaging {
        jniLibs {
            useLegacyPackaging = true
            if (!withNdi.get()) {
                excludes += "**/libndi.so"
            }
            pickFirsts += "**/libc++_shared.so"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
tasks.named("preBuild") { dependsOn(distributableAssets) }

dependencies {
    implementation("androidx.webkit:webkit:1.14.0")
    // Real Mozilla Firefox engine (GeckoView ARM64) for Custom Browser Docks (YouTube/Google login)
    implementation("org.mozilla.geckoview:geckoview-arm64-v8a:148.0.20260309125808")
    implementation(files(
        "../../tools/qt6/6.9.3/android_arm64_v8a/jar/Qt6Android.jar",
        "../../tools/qt6/6.9.3/android_arm64_v8a/jar/Qt6AndroidNetwork.jar"
    ))
    // Apache-2.0 MediaPipe Tasks runtime. The TFLite model is bundled in assets.
    implementation("com.google.mediapipe:tasks-vision:0.10.35")
    // Flutter Add-to-App Studio UI (AOT release ARM64 for smooth 60 FPS UI & low RAM)
    implementation("org.obsandroid.obs_flutter_ui:flutter_release:1.0")
    // Compose Multiplatform (KMP) Studio UI prototype
    implementation(project(":compose-studio"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}
