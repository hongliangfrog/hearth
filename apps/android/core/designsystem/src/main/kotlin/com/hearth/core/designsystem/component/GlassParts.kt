package com.hearth.core.designsystem.component

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hearth.core.designsystem.theme.GlassShape
import com.hearth.core.designsystem.theme.GlassTheme
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.designsystem.theme.Tone

/*
 * Today 风格的通用部件（docs/UI_REDESIGN.md 阶段 A）：
 * 大标题栏、圆形图标钮、分类标签、胶囊分段控件、胶囊按钮、时间线、编号步骤、芯片行、指标块。
 */

// ===========================================================================
// 标题与按钮
// ===========================================================================

/**
 * 一级页面的大标题：左侧标题，右侧放圆形图标钮；[subtitle] 是标题下面一行灰字（日期、一句说明）。
 * 2026-11-01 精装修：34sp 细体 → 30sp 半粗，和卡片里的粗体结论是一个家族；[light] 只让字重轻一档。
 */
@Composable
fun LargeTitleHeader(
    title: String,
    modifier: Modifier = Modifier,
    light: Boolean = false,
    subtitle: String? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val g = HearthTheme.glass
    Row(
        modifier.fillMaxWidth().padding(start = Spacing.page, end = Spacing.page, top = Spacing.md, bottom = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.displaySmall.copy(
                    fontWeight = if (light) FontWeight.Medium else FontWeight.SemiBold,
                    fontSize = 30.sp,
                    lineHeight = 38.sp,
                ),
                color = g.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
            if (!subtitle.isNullOrBlank()) {
                Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = g.inkSoft, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs), verticalAlignment = Alignment.CenterVertically, content = actions)
    }
}

/**
 * 底部抽屉的实色底：抽屉盖在内容上面，不能透明。五处 ModalBottomSheet 共用：
 * `ModalBottomSheet(..., containerColor = sheetContainerColor())`。
 */
@Composable
fun sheetContainerColor(): Color = HearthTheme.glass.sheet

/** 右上角的圆形图标钮（白色半透明底，48dp 触控区域）。 */
@Composable
fun RoundIconButton(icon: ImageVector, description: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val g = HearthTheme.glass
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = g.cardStrong,
        border = BorderStroke(1.dp, g.cardStroke),
        modifier = modifier.size(48.dp).semantics {
            this.contentDescription = description
            this.role = Role.Button
        },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, tint = g.ink, modifier = Modifier.size(22.dp))
        }
    }
}

/** 蓝色（或青绿）实心胶囊主按钮。 */
@Composable
fun PrimaryPillButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, alt: Boolean = false, enabled: Boolean = true) {
    val g = HearthTheme.glass
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = GlassShape.Pill,
        color = if (alt) g.accentAlt else g.accent,
        contentColor = g.accentOn,
        modifier = modifier.heightIn(min = 48.dp),
    ) {
        Box(Modifier.padding(horizontal = 22.dp, vertical = 12.dp), contentAlignment = Alignment.Center) {
            Text(text, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold), color = Color.White, maxLines = 1)
        }
    }
}

/** 灰色胶囊次按钮。 */
@Composable
fun SecondaryPillButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val g = HearthTheme.glass
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = GlassShape.Pill,
        color = g.neutralButton,
        modifier = modifier.heightIn(min = 48.dp),
    ) {
        Box(Modifier.padding(horizontal = 22.dp, vertical = 12.dp), contentAlignment = Alignment.Center) {
            Text(text, style = MaterialTheme.typography.labelLarge, color = g.ink, maxLines = 1)
        }
    }
}

// ===========================================================================
// 分类标签
// ===========================================================================

/** 卡片顶部的分类标签：浅色图标方块 + 文字，颜色按 [Tone]（和智能体头像一个路子：颜色只在底色上）。 */
@Composable
fun CategoryTag(text: String, icon: ImageVector? = null, tone: Tone = Tone.Blue, modifier: Modifier = Modifier) {
    val c = GlassTheme.tone(tone)
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (icon != null) IconTile(icon, tone, size = 26.dp)
        Text(text, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold), color = c.content, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** 小型状态标签（“未完成”“已完成”），实心淡底。 */
@Composable
fun StatusChip(text: String, tone: Tone = Tone.Gray, modifier: Modifier = Modifier) {
    val c = GlassTheme.tone(tone)
    Surface(shape = GlassShape.Pill, color = c.container, contentColor = c.content, modifier = modifier) {
        Text(text, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp))
    }
}

/**
 * 一排分类芯片（需要回复 / 需要行动 / 等待别人 / 仅供了解）。
 * 给了 [onSelect] 就是可点选过滤：[selected] 传 null 表示没选中，再点选中项等于取消。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun InfoChipRow(
    labels: List<String>,
    tone: Tone = Tone.Teal,
    modifier: Modifier = Modifier,
    selected: Int? = null,
    onSelect: (Int) -> Unit = {},
) {
    val c = GlassTheme.tone(tone)
    val haptics = rememberHaptics()
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        labels.forEachIndexed { i, l ->
            val on = i == selected
            // 选中：实心类别色 + 白字；未选中：淡底 + 类别色字（和 StatusChip 一套语言）
            val container = if (on) c.content else c.container
            val content = if (on) Color.White else c.content
            Surface(
                onClick = {
                    haptics.tick()
                    onSelect(i)
                },
                shape = GlassShape.Pill,
                color = container,
                contentColor = content,
                border = if (on) BorderStroke(1.dp, c.content) else null,
                modifier = Modifier.semantics {
                    this.selected = on
                    this.role = Role.Tab
                },
            ) {
                Text(l, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp))
            }
        }
    }
}

// ===========================================================================
// 分段控件
// ===========================================================================

/** 胶囊分段控件（任务 | 定时）：选中项白底，未选中项灰底。 */
@Composable
fun PillSegmented(
    options: List<Pair<String, ImageVector?>>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val g = HearthTheme.glass
    // 卡片改成近乎不透明的白之后，未选中项用半透明白，选中项实心白 + 细线，才分得出来
    val idle = if (g.dark) g.card else Color.White.copy(alpha = 0.45f)
    Row(modifier.fillMaxWidth().padding(horizontal = Spacing.page), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        options.forEachIndexed { i, (label, icon) ->
            val isSel = i == selected
            val bg by animateColorAsState(if (isSel) g.cardStrong else idle, label = "seg")
            Surface(
                onClick = { onSelect(i) },
                shape = GlassShape.Pill,
                color = bg,
                border = if (isSel) BorderStroke(1.dp, g.cardStroke) else null,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics {
                    this.selected = isSel
                    this.role = Role.Tab
                },
            ) {
                Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                    if (icon != null) {
                        Icon(icon, contentDescription = null, tint = g.ink, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(
                        label,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Medium),
                        color = if (isSel) g.ink else g.inkSoft,
                    )
                }
            }
        }
    }
}

// ===========================================================================
// 简报卡的内容块
// ===========================================================================

/** 时间线上的一个节点。 */
data class TimelineNode(
    val title: String,
    val subtitle: String? = null,
    /** 当前节点：蓝色高亮 */
    val current: Boolean = false,
    /** 已经过去：灰色 */
    val past: Boolean = false,
)

/** 竖向时间线：圆点 + 竖线，当前节点蓝色，已过节点灰色。 */
@Composable
fun TimelineList(nodes: List<TimelineNode>, modifier: Modifier = Modifier) {
    val g = HearthTheme.glass
    val lineColor = GlassTheme.tone(Tone.Blue).container
    Column(modifier) {
        nodes.forEachIndexed { i, n ->
            Row(
                Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
                    this.contentDescription = buildString {
                        append("第 ${i + 1} 项，共 ${nodes.size} 项：").append(n.title)
                        n.subtitle?.let { append("，").append(it) }
                        if (n.current) append("，当前")
                    }
                },
            ) {
                // 圆点 + 竖线
                Column(Modifier.width(22.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Spacer(Modifier.height(6.dp))
                    Box(
                        Modifier.size(if (n.current) 12.dp else 10.dp).clip(CircleShape)
                            .background(if (n.current) g.accent else lineColor),
                    )
                    if (i < nodes.lastIndex) {
                        Box(Modifier.width(2.dp).height(34.dp).background(lineColor))
                    }
                }
                Column(Modifier.weight(1f).padding(start = 8.dp, bottom = if (i < nodes.lastIndex) 10.dp else 0.dp)) {
                    Text(
                        n.title,
                        style = MaterialTheme.typography.titleSmall.copy(fontSize = 17.sp),
                        color = if (n.past) g.inkSoft else g.ink,
                    )
                    n.subtitle?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 14.sp),
                            color = if (n.current) g.accent else g.inkSoft,
                            fontWeight = if (n.current) FontWeight.SemiBold else FontWeight.Normal,
                        )
                    }
                }
            }
        }
    }
}

/** 编号步骤行：圆形序号 + 标题 + 状态标签 + 说明。 */
@Composable
fun NumberedStepRow(
    number: Int,
    title: String,
    detail: String?,
    done: Boolean,
    tone: Tone = Tone.Teal,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val g = HearthTheme.glass
    val c = GlassTheme.tone(tone)
    val body: @Composable () -> Unit = {
        Row(Modifier.padding(14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
            Box(Modifier.size(28.dp).clip(CircleShape).background(c.container), contentAlignment = Alignment.Center) {
                Text("$number", style = MaterialTheme.typography.labelMedium, color = c.content)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(title, style = MaterialTheme.typography.titleSmall.copy(fontSize = 16.sp), color = g.ink, modifier = Modifier.weight(1f, fill = false))
                    StatusChip(if (done) "已完成" else "未完成", if (done) Tone.Green else Tone.Gray)
                }
                detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = g.inkSoft) }
            }
        }
    }
    // 编号步骤放在卡里：用 inset 灰底（卡片是白的，再叠一层半透明白就看不出来了）
    if (onClick != null) {
        Surface(onClick = onClick, shape = GlassShape.Tile, color = g.inset, modifier = modifier.fillMaxWidth()) { body() }
    } else {
        Surface(shape = GlassShape.Tile, color = g.inset, modifier = modifier.fillMaxWidth()) { body() }
    }
}

/** 指标小块：图标 + 数值（缺数据显示 “--”）。数值只占一行。新页面请用 [StatTile]（多一行说明）。 */
@Composable
fun MetricTile(icon: ImageVector, iconTint: Color, value: String, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    val g = HearthTheme.glass
    val body: @Composable () -> Unit = {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(18.dp))
            Text(value, style = MaterialTheme.typography.bodyMedium, color = g.inkSoft, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    if (onClick != null) {
        Surface(onClick = onClick, shape = GlassShape.Tile, color = g.inset, modifier = modifier) { body() }
    } else {
        Surface(shape = GlassShape.Tile, color = g.inset, modifier = modifier) { body() }
    }
}

/** 文件夹方块：浅色图标方块 + 名称 + “N 项”。[tone] 决定方块底色。 */
@Composable
fun FolderTile(icon: ImageVector, title: String, count: Int, modifier: Modifier = Modifier, tone: Tone = Tone.Blue, onClick: () -> Unit) {
    val g = HearthTheme.glass
    Surface(
        onClick = onClick,
        shape = GlassShape.Tile,
        color = g.card,
        border = BorderStroke(1.dp, g.cardStroke),
        modifier = modifier.heightIn(min = 112.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            IconTile(icon, tone, size = 40.dp)
            Column {
                Text(title, style = MaterialTheme.typography.titleSmall.copy(fontSize = 16.sp), color = g.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("$count 项", style = MaterialTheme.typography.bodySmall, color = g.inkSoft, maxLines = 1)
            }
        }
    }
}

/** 一个带点击的无背景行容器，用于卡内的可点击条目。 */
@Composable
fun ClickableRow(onClick: () -> Unit, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(modifier.fillMaxWidth().clip(GlassShape.Tile).clickable(role = Role.Button, onClick = onClick)) { content() }
}
