plugins {
    id("com.android.dynamic-feature")
}

val mediapipeAar: Configuration by configurations.creating {
    isTransitive = true
}

val stageAiLibs = tasks.register<Sync>("stageFeatureAiLibs") {
    from(mediapipeAar.elements.map { files ->
        files.map { it.asFile }.filter { it.name.endsWith(".aar") }.map { zipTree(it) }
    }) {
        include("jni/arm64-v8a/libmediapipe_tasks_jni.so")
        eachFile { path = "arm64-v8a/$name" }
        includeEmptyDirs = false
    }
    into(layout.buildDirectory.dir("generated/featureJniLibs"))
}

val stageAiAssets = tasks.register<Sync>("stageFeatureAiAssets") {
    from("../app/src/main/assets") {
        include(
            "models/hand_landmarker.task",
            "models/face_landmarker.task",
            "models/selfie_segmenter_landscape.tflite",
        )
    }
    into(layout.buildDirectory.dir("generated/featureAssets"))
}

android {
    namespace = "org.obsandroid.port.feature.ai"
    compileSdk = 36
    ndkVersion = "29.0.14206865"
    defaultConfig {
        minSdk = 29
    }
    sourceSets.getByName("main").jniLibs.setSrcDirs(
        listOf(layout.buildDirectory.dir("generated/featureJniLibs"))
    )
    sourceSets.getByName("main").assets.setSrcDirs(
        listOf(layout.buildDirectory.dir("generated/featureAssets"))
    )
    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

tasks.named("preBuild") { dependsOn(stageAiLibs, stageAiAssets) }

dependencies {
    implementation(project(":app"))
    mediapipeAar("com.google.mediapipe:tasks-vision:0.10.35")
}
