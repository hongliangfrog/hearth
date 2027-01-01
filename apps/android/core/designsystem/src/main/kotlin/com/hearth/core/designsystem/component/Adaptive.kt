package com.hearth.core.designsystem.component

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 窗口大小分级（docs/UI_REDESIGN.md 第 4 章）。只看宽度，所以折叠屏展开 / 折叠、分屏、
 * 横竖屏切换都会自动重排，不依赖设备型号。
 */
enum class WindowClass {
    /** < 600dp：手机竖屏 */
    Compact,

    /** 600–839dp：手机横屏、小折叠屏展开 */
    Medium,

    /** ≥ 840dp：平板、大折叠屏、桌面模式 */
    Expanded;

    /** 使用左侧竖条导航 */
    val useRail: Boolean get() = this != Compact

    /** 网格列数（记忆文件夹等） */
    val gridColumns: Int get() = when (this) { Compact -> 2; Medium -> 3; Expanded -> 4 }

    /** 内容区最大宽度 */
    val contentMaxWidth: Dp get() = when (this) { Compact -> Dp.Unspecified; Medium -> 720.dp; Expanded -> 820.dp }

    companion object {
        fun of(width: Dp): WindowClass = when {
            width < 600.dp -> Compact
            width < 840.dp -> Medium
            else -> Expanded
        }
    }
}

val LocalWindowClass = staticCompositionLocalOf { WindowClass.Compact }

/** 在最外层提供窗口分级，之后任何位置用 `LocalWindowClass.current` 读取。 */
@Composable
fun ProvideWindowClass(content: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalWindowClass provides WindowClass.of(maxWidth)) { content() }
    }
}

/** 内容限宽并居中：平板上避免一行文字拉得太长。 */
@Composable
fun ContentWidth(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val max = LocalWindowClass.current.contentMaxWidth
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Box(if (max == Dp.Unspecified) Modifier.fillMaxSize() else Modifier.widthIn(max = max).fillMaxSize()) { content() }
    }
}
