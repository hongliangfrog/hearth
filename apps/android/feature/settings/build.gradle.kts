plugins {
    alias(libs.plugins.hearth.android.feature)
}

dependencies {
    // 导出数据（SAF CreateDocument）：rememberLauncherForActivityResult
    implementation(libs.androidx.activity.compose)
}
