plugins {
    id("com.android.dynamic-feature")
}

val stageNdiLibs = tasks.register<Sync>("stageFeatureNdiLibs") {
    from("../../out/android/jniLibs/arm64-v8a") {
        include("libndi.so")
    }
    into(layout.buildDirectory.dir("generated/featureJniLibs/arm64-v8a"))
}

android {
    namespace = "org.obsandroid.port.feature.ndi"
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

tasks.named("preBuild") { dependsOn(stageNdiLibs) }

dependencies {
    implementation(project(":app"))
}
