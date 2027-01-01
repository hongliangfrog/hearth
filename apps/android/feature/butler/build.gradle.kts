plugins {
    alias(libs.plugins.hearth.android.feature)
}

// 管家（docs/BUTLER_VISION.md）：今天页的简报区块、家庭目标、支出概况、管家入职。
dependencies {
    implementation(project(":core:signals"))
}
