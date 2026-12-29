pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://maven.mozilla.org/maven2/") }
        maven { url = uri("../flutter_ui/build/host/outputs/repo") }
        maven { url = uri("https://storage.googleapis.com/download.flutter.io") }
    }
}
rootProject.name = "ObsAndroidPort"
include(":app")
val obsDynamicFeatures = providers.gradleProperty("obsDynamicFeatures").map(String::toBoolean).orElse(false).get()
if (obsDynamicFeatures) {
    include(":feature_qt", ":feature_vlc", ":feature_ai", ":feature_ndi")
}
