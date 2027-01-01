package com.hearth.core.designsystem.component

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.hearth.core.designsystem.theme.HearthTheme

/**
 * 整屏渐变背景（蓝 → 奶油 → 桃，深色下为深蓝 → 深紫）。
 * 放在应用最外层一次，所有页面的 Scaffold 容器色是透明的，因此共用这一张背景，切换页面时背景不动。
 */
@Composable
fun HearthBackdrop(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(modifier.fillMaxSize().background(HearthTheme.glass.backdrop)) { content() }
}
