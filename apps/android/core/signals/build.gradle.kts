plugins {
    alias(libs.plugins.hearth.android.library)
    alias(libs.plugins.hearth.android.hilt)
}

// 信息采集（docs/BUTLER_VISION.md 第 7 章）：通知监听、短信、到家离家。
// 只负责“采集 + 过滤 + 入队 + 上传”，不做理解；理解在家里的 Hearth 服务端完成。
dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:data"))
    implementation(libs.androidx.core.ktx)
    // 与 core:data 共用同一个 DataStore 实例（由 DataModule 提供）
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.hilt.work)
    ksp(libs.androidx.hilt.compiler)
    implementation(libs.kotlinx.coroutines.android)
    // 自主管家的手机能力（docs/STEWARD.md）：笔记文件夹、能力清单与动作参数
    implementation(libs.androidx.documentfile)
    implementation(libs.kotlinx.serialization.json)
    // 多图识别的端上文字识别（需求 24.2）：视觉模型不可用时家里仍能拿到图中的文字
    implementation(libs.mlkit.text.recognition.chinese)
    implementation(libs.mlkit.image.labeling)
}
