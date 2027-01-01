package com.hearth.core.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hearth.core.designsystem.component.CategoryTag
import com.hearth.core.designsystem.theme.GlassShape
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Tone

/**
 * 简报卡外壳（R06 B-8）：分类标签 → 粗体结论 → 灰色说明 → 内容块 → 按钮行。
 *
 * 原来在 feature/today，因 core/ui 的卡片渲染器（CardRenderer）要复用它、而 core/ui 不能反向依赖
 * feature 模块，故把它整体上移到 core/ui；feature/today 改为从这里引用。结构不变。
 * 内容块由调用方放进 [body]，按钮由 [actions] 放进。
 */
@Composable
fun BriefCard(
    tag: String,
    tagIcon: ImageVector,
    tone: Tone,
    headline: String,
    modifier: Modifier = Modifier,
    detail: String? = null,
    body: (@Composable ColumnScope.() -> Unit)? = null,
    actions: (@Composable () -> Unit)? = null,
    /** D4 紧凑样式（Today 卡）：一屏多看一张，结论仍是最醒目的一行。其他地方保持大号。 */
    compact: Boolean = false,
    /**
     * 「谁在说」：非空时代替顶部的分类标签，放一位智能体的卡通头像和名字
     * （Today 的时间骨架卡由大总管来说，2026-11-01 精装修）。
     */
    host: (@Composable () -> Unit)? = null,
) {
    val g = HearthTheme.glass
    Surface(
        shape = GlassShape.Card,
        color = g.card,
        border = BorderStroke(1.dp, g.cardStroke),
        modifier = modifier.fillMaxWidth().animateContentSize(),
    ) {
        val pad = if (compact) 18.dp else 20.dp
        Column(Modifier.padding(horizontal = pad, vertical = pad), verticalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 12.dp)) {
            if (host != null) host() else CategoryTag(tag, tagIcon, tone)
            Text(
                headline,
                style = MaterialTheme.typography.titleLarge.copy(
                    fontSize = if (compact) 18.sp else 21.sp, lineHeight = if (compact) 26.sp else 29.sp, fontWeight = FontWeight.SemiBold,
                ),
                color = g.ink,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (detail != null) {
                Text(detail, style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 23.sp), color = g.inkSoft)
            }
            if (body != null) Column(verticalArrangement = Arrangement.spacedBy(10.dp), content = body)
            if (actions != null) {
                Spacer(Modifier.height(2.dp))
                actions()
            }
        }
    }
}
