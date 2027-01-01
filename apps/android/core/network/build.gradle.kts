plugins {
    alias(libs.plugins.hearth.android.library)
    alias(libs.plugins.hearth.android.hilt)
    alias(libs.plugins.kotlin.serialization)
}

android {
    buildFeatures { buildConfig = true }
}

dependencies {
    api(project(":core:model"))
    api(libs.okhttp)
    implementation(libs.okhttp.sse)
    implementation(libs.okhttp.logging)
    api(libs.retrofit)
    implementation(libs.retrofit.kotlinx.serialization)
    api(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
}
