plugins {
    id("com.android.dynamic-feature")
}

val stageVlcLibs = tasks.register<Sync>("stageFeatureVlcLibs") {
    from("../../out/android/jniLibs/arm64-v8a") {
        include("libvlc.so", "libvlc-video.so")
    }
    into(layout.buildDirectory.dir("generated/featureJniLibs/arm64-v8a"))
}

val stageVlcAssets = tasks.register<Sync>("stageFeatureVlcAssets") {
    from("../../out/android/staged-assets") {
        include("obs-modules/core/vlc-video/**")
    }
    into(layout.buildDirectory.dir("generated/featureAssets"))
}

android {
    namespace = "org.obsandroid.port.feature.vlc"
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

tasks.named("preBuild") { dependsOn(stageVlcLibs, stageVlcAssets) }

dependencies {
    implementation(project(":app"))
}
