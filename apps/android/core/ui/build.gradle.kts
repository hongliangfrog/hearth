plugins {
    alias(libs.plugins.hearth.android.library)
    alias(libs.plugins.hearth.android.compose)
}

dependencies {
    api(project(":core:model"))
    implementation(project(":core:designsystem"))
    // 语音输入：rememberLauncherForActivityResult
    implementation(libs.androidx.activity.compose)
    // 助手气泡富文本：GFM markdown + 代码语法高亮
    implementation(libs.markdown.renderer.m3)
    implementation(libs.markdown.renderer.code)
}
