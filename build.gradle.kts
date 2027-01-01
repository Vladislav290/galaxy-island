plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}

// Android build outputs have very long paths. On Windows, point this at a short folder if the project
// itself lives deep in the tree: gradlew -Pisland.buildRoot=C:\island-build assembleRelease
providers.gradleProperty("island.buildRoot").orNull?.let { root ->
    allprojects { layout.buildDirectory.set(file("$root/$name")) }
}