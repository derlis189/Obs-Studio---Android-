plugins {
    id("com.android.dynamic-feature")
}

val stageQtLibs = tasks.register<Sync>("stageFeatureQtLibs") {
    from("../../out/android/jniLibs/arm64-v8a") {
        include(
            "libQt6*.so",
            "libplugins_*.so",
            "libobs-studio_arm64-v8a.so",
            "libfrontend-tools.so",
            "libdownstream-keyer.so",
        )
    }
    into(layout.buildDirectory.dir("generated/featureJniLibs/arm64-v8a"))
}

android {
    namespace = "org.obsandroid.port.feature.qt"
    compileSdk = 36
    ndkVersion = "29.0.14206865"
    defaultConfig {
        minSdk = 29
    }
    sourceSets.getByName("main").jniLibs.setSrcDirs(
        listOf(layout.buildDirectory.dir("generated/featureJniLibs"))
    )
    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

tasks.named("preBuild") { dependsOn(stageQtLibs) }

dependencies {
    implementation(project(":app"))
}
