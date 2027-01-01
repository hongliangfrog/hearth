package com.hearth.feature.chat

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AssignmentTurnedIn
import androidx.compose.material.icons.rounded.Cottage
import androidx.compose.material.icons.rounded.LocalMall
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.RoomService
import androidx.compose.material.icons.rounded.Savings
import androidx.compose.material.icons.rounded.School
import androidx.compose.material.icons.rounded.Spa
import androidx.compose.material.icons.rounded.Work
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hearth.core.data.team.AgentDef
import com.hearth.core.data.team.SummaryMeta
import com.hearth.core.designsystem.component.Portraits
import com.hearth.core.designsystem.component.mixColor
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 头像的参数和图标表：和设计稿 scripts/design/agent_avatars.py（出 docs/design/agent_avatars.png）同一套，改了两边一起改。
 * 图标是 Material Icons 的 Round 风格；AGENT.md 里 icon 写它的名字。
 */
object AvatarArt {
    const val CORNER = 0.28f
    const val EMBLEM = 0.58f
    const val SHEEN = 0.20f
    const val SHEEN_END = 0.62f
    const val EDGE = 0.16f
    const val SHADOW = 0.28f
    const val SHADOW_DY = 0.03f

    /** AGENT.md 的 icon → 图标。新智能体要用别的图标，在这里加一行；认不出的退回头像上的字。 */
    fun emblem(name: String?): ImageVector? = when (name) {
        "room_service" -> Icons.Rounded.RoomService
        "assignment_turned_in" -> Icons.Rounded.AssignmentTurnedIn
        "savings" -> Icons.Rounded.Savings
        "spa" -> Icons.Rounded.Spa
        "cottage" -> Icons.Rounded.Cottage
        "school" -> Icons.Rounded.School
        "psychology" -> Icons.Rounded.Psychology
        "local_mall" -> Icons.Rounded.LocalMall
        "work" -> Icons.Rounded.Work
        else -> null
    }

    /** 按 sRGB 直接混色（和设计稿一致；Compose 的 lerp 在 Oklab 里混，颜色会和设计稿不一样）。 */
    fun mix(a: Color, b: Color, t: Float) = mixColor(a, b, t)

    /** 渐变两端：左上是 color 提亮，右下是 color2（没写就把 color 压暗）。 */
    fun gradient(def: AgentDef?): Pair<Color, Color> {
        val base = def?.let { Color(it.color) } ?: Color(0xFF5A6B8C)
        return mix(base, Color.White, 0.22f) to (def?.color2?.let { Color(it) } ?: mix(base, Color.Black, 0.22f))
    }

    /** 卡通头像的底色：它的颜色和白色混出来的浅色（同 portraits.json 的 tile_mix）。 */
    const val TILE_MIX = Portraits.TILE_MIX
    fun tile(def: AgentDef?): Color = Portraits.tile(def?.let { Color(it.color) } ?: Color(0xFF5A6B8C))

    /**
     * AGENT.md 的 portrait → 卡通头像。图和名字表在设计系统里（core/designsystem 的 Portraits，2026-11-01 搬过去，
     * Today、「我的」也要用）；新加一张头像改那边。
     */
    @DrawableRes
    fun portrait(name: String?): Int? = Portraits.res(name)
}

/**
 * 智能体头像：圆角方块。有卡通头像（简笔画的人）就画它，底色是它的浅色；
 * 没有就用渐变底加白色图标；图标也认不出，退回原来的一个字（「健」「财」）。
 */
@Composable
fun AgentAvatar(def: AgentDef?, size: Dp = 44.dp, modifier: Modifier = Modifier, corner: Float = AvatarArt.CORNER) {
    val shape = RoundedCornerShape(size * corner)
    val face = AvatarArt.portrait(def?.portrait)
    if (face != null) {
        Box(modifier.size(size).clip(shape).background(AvatarArt.tile(def))) {
            Image(painterResource(face), contentDescription = null, modifier = Modifier.fillMaxSize())
        }
        return
    }
    val (light, deep) = AvatarArt.gradient(def)
    val emblem = AvatarArt.emblem(def?.icon)
    Box(
        modifier.size(size).clip(shape)
            .background(Brush.linearGradient(listOf(light, deep)))
            .background(Brush.verticalGradient(0f to Color.White.copy(alpha = AvatarArt.SHEEN), AvatarArt.SHEEN_END to Color.Transparent))
            .border((size * 0.018f).coerceAtLeast(0.5.dp), Color.White.copy(alpha = AvatarArt.EDGE), shape),
        contentAlignment = Alignment.Center,
    ) {
        if (emblem != null) {
            val e = size * AvatarArt.EMBLEM
            Icon(emblem, contentDescription = null, tint = AvatarArt.mix(deep, Color.Black, 0.45f).copy(alpha = AvatarArt.SHADOW), modifier = Modifier.size(e).offset(y = size * AvatarArt.SHADOW_DY))
            Icon(emblem, contentDescription = null, tint = Color.White.copy(alpha = 0.97f), modifier = Modifier.size(e))
        } else {
            Text(def?.avatar ?: "我", color = Color.White, fontSize = (size.value * 0.42f).sp, fontWeight = FontWeight.Medium)
        }
    }
}

/** 群头像：成员头像拼成 2×2（微信群的样子）。 */
@Composable
fun GroupAvatar(members: List<AgentDef>, size: Dp = 44.dp, modifier: Modifier = Modifier) {
    val cell = (size - 6.dp) / 2
    Box(
        modifier.size(size).clip(RoundedCornerShape(size * AvatarArt.CORNER)).background(if (HearthTheme.glass.dark) Color(0xFF2A3346) else Color(0xFFD5DCE8)),
        contentAlignment = Alignment.Center,
    ) {
        val shown = members.take(4)
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            shown.chunked(2).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    row.forEach { m -> AgentAvatar(m, size = cell, corner = 0.22f) }
                }
            }
        }
    }
}

/** 「可以这样说」：新会话里介绍下面的几句示例，点了填进输入框（「…」结尾的是半句，主人接着写）。 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun StarterChips(def: AgentDef, onPick: (String) -> Unit, modifier: Modifier = Modifier) {
    val g = HearthTheme.glass
    val base = Color(def.color)
    val ink = if (g.dark) AvatarArt.mix(base, Color.White, 0.45f) else AvatarArt.mix(base, Color.Black, 0.35f)
    Column(modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("可以这样跟我说", style = MaterialTheme.typography.labelMedium, color = g.inkSoft)
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            def.starters.forEach { s ->
                Surface(onClick = { onPick(s) }, shape = RoundedCornerShape(50), color = base.copy(alpha = 0.14f)) {
                    Text(s, style = MaterialTheme.typography.bodyMedium, color = ink, modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp))
                }
            }
        }
    }
}

/**
 * 智能体私聊里一条消息也没有（左滑清空过）：大头像、名字、性格标签、自我介绍，下面是「可以这样跟我说」。
 * 和新会话一个意思：点了填进输入框，不直接发。以前这里是通用的几句建议（「交物业费」「芒果过敏」），点了就发，
 * 在认知伙伴这样的会话里既不对口，又会记下假数据（真机 20261101）。
 */
@Composable
fun AgentWelcome(def: AgentDef, onPick: (String) -> Unit, canStart: Boolean = true, modifier: Modifier = Modifier) {
    val g = HearthTheme.glass
    BoxWithConstraints(modifier.fillMaxSize()) {
        // 内容少时居中，字放大或屏幕矮时可以滚
        val min = if (constraints.hasBoundedHeight) maxHeight else 0.dp
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).heightIn(min = min).padding(horizontal = Spacing.page, vertical = Spacing.lg),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // 上岗的智能体建会话时都带一条自我介绍，会话里一条都没有就是清空过：写明白，免得以为没清掉
            Text("聊天记录已清空", style = MaterialTheme.typography.labelMedium, color = g.inkSoft)
            Spacer(Modifier.size(Spacing.md))
            AgentAvatar(def, size = 84.dp)
            Spacer(Modifier.size(Spacing.sm))
            Text(def.name, style = MaterialTheme.typography.titleLarge, color = g.ink)
            if (def.traits.isNotEmpty()) {
                Spacer(Modifier.size(Spacing.xs))
                TraitChips(def)
            }
            if (def.intro.isNotBlank()) {
                Spacer(Modifier.size(Spacing.lg))
                Surface(shape = RoundedCornerShape(16.dp), color = g.card, modifier = Modifier.fillMaxWidth()) {
                    Text(def.intro, style = MaterialTheme.typography.bodyMedium, color = g.ink, modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp))
                }
            }
            if (canStart && def.starters.isNotEmpty()) {
                Spacer(Modifier.size(Spacing.xs))
                StarterChips(def, onPick, Modifier.fillMaxWidth())
            }
        }
    }
}

/** 性格标签：浅浅一层它的颜色，字用它的颜色（深色主题提亮、浅色主题压暗）。 */
@Composable
fun TraitChips(def: AgentDef, modifier: Modifier = Modifier) {
    if (def.traits.isEmpty()) return
    val base = Color(def.color)
    val ink = if (HearthTheme.glass.dark) AvatarArt.mix(base, Color.White, 0.45f) else AvatarArt.mix(base, Color.Black, 0.35f)
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        def.traits.forEach { t ->
            Surface(shape = RoundedCornerShape(50), color = base.copy(alpha = 0.16f)) {
                Text(t, style = MaterialTheme.typography.labelMedium, color = ink, modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp))
            }
        }
    }
}

/** 未读：头像右上角的灰蓝色小圆标（主人不要扎眼的红色），白边压在头像上，数字居中；调用处再把它往角外挪一点。 */
@Composable
fun UnreadDot(count: Int, modifier: Modifier = Modifier) {
    if (count <= 0) return
    Surface(
        shape = CircleShape,
        color = Color(0xFF6F8FD8),
        border = androidx.compose.foundation.BorderStroke(1.5.dp, Color.White),
        modifier = modifier.defaultMinSize(minWidth = 18.dp, minHeight = 18.dp),
    ) {
        Box(Modifier.padding(horizontal = 4.dp), contentAlignment = Alignment.Center) {
            Text(
                if (count > 99) "99+" else count.toString(),
                color = Color.White, fontSize = 10.sp, lineHeight = 10.sp, fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}

/** 微信式的时间：今天 HH:mm，昨天，一周内 周X，再早 M/d。 */
fun chatTime(iso: String?, zone: ZoneId = ZoneId.systemDefault(), today: LocalDate = LocalDate.now(zone)): String {
    val at = iso?.let { runCatching { Instant.parse(it).atZone(zone) }.getOrNull() } ?: return ""
    val d = at.toLocalDate()
    return when {
        d == today -> at.format(DateTimeFormatter.ofPattern("HH:mm"))
        d == today.minusDays(1) -> "昨天"
        d.isAfter(today.minusDays(7)) -> "周" + "一二三四五六日"[d.dayOfWeek.value - 1]
        d.year == today.year -> "${d.monthValue}/${d.dayOfMonth}"
        else -> "${d.year}/${d.monthValue}/${d.dayOfMonth}"
    }
}

/** 工具 → 资料卡上「能做什么」的说法（只列注册表里真有的工具）。 */
val TOOL_LABELS: Map<String, String> = linkedMapOf(
    "meal_log" to "记一餐（说一句或拍照）", "day_nutrition" to "按成分表算营养", "food_lookup" to "查食物成分", "health_profile" to "看健康档案",
    "profile_set" to "记健康档案（你点确认才存）", "guide_search" to "查膳食和食养指南",
    "reading_log" to "记读书进度", "reading_list" to "统计读书进度", "card_add" to "做复习卡", "card_due" to "按遗忘规律安排复习", "card_grade" to "复习打分",
    "belief_note" to "记下你的观点", "belief_review" to "回看旧想法和日记原话",
    "shop_add" to "加购物清单", "shop_list" to "看购物清单", "shop_done" to "勾掉买到的",
    "reminder_create" to "设提醒", "reminder_list" to "看提醒", "reminder_delete" to "删提醒",
    "matter_upsert" to "记要办的事（截止前自动催）", "matter_list" to "看待办", "matter_update" to "标记办完、推迟",
    "txn_add" to "记账", "spending_summary" to "算花销（程序算）", "decision_memo" to "出决策备忘",
    "goal_create" to "建目标", "goal_list" to "看目标和计划", "plan_create" to "拆成带截止日的计划", "plan_progress" to "记计划进度",
    "fact_upsert" to "存进家庭档案", "fact_list" to "查档案",
    "calendar_read" to "看日程", "calendar_write" to "记日程（你点保存）",
    "knowledge_search" to "查日记、短信和笔记", "note_save" to "记笔记", "web_search" to "上网查（写出来源）",
    "device_draft" to "起草短信邮件（你来发）", "device_open" to "打开 App", "screen_read" to "读当前屏幕",
    "home_robot" to "看家里机器人", "home_robot_task" to "派机器人干活（你确认）",
    "spawn_task" to "后台慢慢办", "escalate" to "难题交给更强的模型", "device_notify" to "发通知",
)

/** 群聊里大总管的小结卡：几件要办的事 + 「确认」「改一下」。确认后每行写结果。 */
@Composable
fun SummaryCard(meta: SummaryMeta, busy: Boolean, onConfirm: () -> Unit, onRevise: () -> Unit, modifier: Modifier = Modifier) {
    val g = HearthTheme.glass
    Surface(shape = RoundedCornerShape(16.dp), color = g.cardStrong, border = androidx.compose.foundation.BorderStroke(1.dp, g.cardStroke), modifier = modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(meta.title, style = MaterialTheme.typography.titleSmall, color = g.ink)
            meta.items.forEachIndexed { i, it ->
                val mark = when (it.state) { "approved" -> "✓"; "failed" -> "✗"; "rejected" -> "–"; else -> "①②③④⑤⑥⑦⑧⑨⑩".getOrElse(i) { '·' }.toString() }
                Column {
                    Text("$mark ${it.line} · ${it.ownerName}", style = MaterialTheme.typography.bodyMedium, color = if (it.state == "rejected") g.inkSoft else g.ink)
                    it.result?.takeIf { r -> it.state == "failed" || it.state == "approved" }?.let { r ->
                        Text(r.lineSequence().first().take(60), style = MaterialTheme.typography.labelSmall, color = g.inkSoft)
                    }
                }
            }
            when (meta.state) {
                "open" -> Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    androidx.compose.material3.Button(onClick = onConfirm, enabled = !busy, modifier = Modifier.weight(1f)) { Text(if (busy) "正在办…" else "确认") }
                    androidx.compose.material3.OutlinedButton(onClick = onRevise, enabled = !busy, modifier = Modifier.weight(1f)) { Text("改一下") }
                }
                "confirmed" -> Text(
                    if (meta.items.all { it.state == "approved" }) "已确认，都办好了" else "已确认：${meta.items.count { it.state == "approved" }} 件办好了，${meta.items.count { it.state == "failed" }} 件没办成",
                    style = MaterialTheme.typography.labelMedium, color = g.inkSoft,
                )
                else -> Text("这些先不办了。说说要怎么改，大家重新安排。", style = MaterialTheme.typography.labelMedium, color = g.inkSoft)
            }
        }
    }
}

/** 系统提示行（谁加入了群聊）。 */
@Composable
fun SystemLine(text: String, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Surface(shape = RoundedCornerShape(10.dp), color = HearthTheme.glass.card) {
            Text(text, style = MaterialTheme.typography.labelSmall, color = HearthTheme.glass.inkSoft, modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
        }
    }
}

/** 群里每条消息上面的名字行：小头像 + 名字（主动发的标一下）。 */
@Composable
fun SenderLine(def: AgentDef?, proactive: Boolean, modifier: Modifier = Modifier) {
    Row(modifier.padding(start = 2.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        AgentAvatar(def, size = 22.dp)
        Text(def?.name ?: "管家", style = MaterialTheme.typography.labelMedium, color = HearthTheme.glass.inkSoft)
        if (proactive) Text("· 主动告诉你", style = MaterialTheme.typography.labelSmall, color = HearthTheme.glass.inkSoft)
    }
}

/** 「转给 XX」：大总管说某位同事更在行时，一点就把刚才那句话发给他。 */
@Composable
fun ForwardChip(def: AgentDef, onClick: () -> Unit) {
    TextButton(onClick = onClick, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
        AgentAvatar(def, size = 18.dp)
        Spacer(Modifier.size(6.dp))
        Text("转给${def.name}问问", style = MaterialTheme.typography.labelMedium)
    }
}
