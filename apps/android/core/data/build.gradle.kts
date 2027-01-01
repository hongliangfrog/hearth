plugins {
    alias(libs.plugins.hearth.android.library)
    alias(libs.plugins.hearth.android.hilt)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.room)
}

room {
    schemaDirectory("$projectDir/schemas")
}

dependencies {
    api(project(":core:model"))
    api(project(":core:network"))
    // 偏好接口的返回类型（store.edit 的结果）用到 Preferences，调用方需要可见
    api(libs.androidx.datastore.preferences)
    implementation(libs.androidx.room.runtime)
    // 本机库加密（ODA M7-1）：会话、知识、记录三个库用 SQLCipher，密钥由 Keystore 包裹
    implementation(libs.sqlcipher.android)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    // 手机上的 DeepSeek Harness 桥（SSE）
    implementation(libs.okhttp.sse)
}
