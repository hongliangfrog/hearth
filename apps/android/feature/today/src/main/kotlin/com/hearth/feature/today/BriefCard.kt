package com.hearth.feature.today

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hearth.core.data.team.AgentDef
import com.hearth.core.designsystem.component.NumberedStepRow
import com.hearth.core.designsystem.component.PortraitTile
import com.hearth.core.designsystem.component.PrimaryPillButton
import com.hearth.core.designsystem.component.SecondaryPillButton
import com.hearth.core.designsystem.component.TimelineList
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.designsystem.theme.Tone
import com.hearth.core.ui.BriefCard

/** 日期行 + 时段标签（"10月1日 · 星期四" / "晨间简报"）；时段被关掉时只显日期。 */
@Composable
fun BriefDateHeader(date: String, period: String?, modifier: Modifier = Modifier) {
    val g = HearthTheme.glass
    Column(modifier.fillMaxWidth().padding(horizontal = Spacing.page, vertical = Spacing.xs), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(date, style = MaterialTheme.typography.labelMedium, color = g.inkSoft)
        if (period != null) Text(period, style = MaterialTheme.typography.titleSmall, color = g.ink)
    }
}

/** 卡片顶上「谁在说」：卡通头像 + 名字 + 说的是什么（「大总管 · 今天的安排」）。 */
@Composable
fun HostLine(def: AgentDef, about: String, modifier: Modifier = Modifier) {
    val g = HearthTheme.glass
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        PortraitTile(def.portrait, Color(def.color), size = 34.dp, fallback = def.avatar)
        Text(def.name, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold), color = g.ink, maxLines = 1)
        Text("· $about", style = MaterialTheme.typography.labelLarge, color = g.inkSoft, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** 今日时间线简报卡。有 [host] 时由这位智能体来说（大总管），没有就用分类标签。 */
@Composable
fun TimelineBriefCard(
    brief: TimelineBrief,
    onAction: (BriefAction) -> Unit,
    modifier: Modifier = Modifier,
    host: AgentDef? = null,
) {
    BriefCard(
        tag = "时间骨架 · 今天",
        tagIcon = Icons.Outlined.CalendarMonth,
        tone = Tone.Blue,
        headline = brief.headline,
        detail = brief.detail,
        modifier = modifier,
        host = host?.let { h -> { HostLine(h, "今天的安排") } },
        body = if (brief.nodes.isEmpty()) null else {
            { TimelineList(brief.nodes) }
        },
        actions = brief.action?.let { a -> { PrimaryPillButton(a.label, onClick = { onAction(a) }) } },
    )
}

/** “待开启”清单卡：编号步骤，做完一步少一步。 */
@Composable
fun SetupChecklistCard(
    steps: List<SetupStep>,
    onStep: (SetupStep) -> Unit,
    onLater: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val todo = steps.count { !it.done }
    BriefCard(
        tag = "待开启 · 让管家更懂你",
        tagIcon = Icons.Outlined.Checklist,
        tone = Tone.Teal,
        headline = if (todo == 1) "只差最后一步，管家就能全力工作" else "还差 $todo 步，管家就能全力工作",
        modifier = modifier,
        body = {
            steps.forEachIndexed { i, s ->
                NumberedStepRow(
                    number = i + 1,
                    title = s.title,
                    detail = s.detail,
                    done = s.done,
                    onClick = if (s.done) null else ({ onStep(s) }),
                )
            }
        },
        actions = {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                val next = steps.firstOrNull { !it.done }
                if (next != null) PrimaryPillButton(stepButtonLabel(next.id), onClick = { onStep(next) }, alt = true)
                SecondaryPillButton("先不用", onClick = onLater)
            }
        },
    )
}

private fun stepButtonLabel(id: String) = when (id) {
    "permissions" -> "帮我授权"
    "duty" -> "打开值班"
    "alarms" -> "去开启"
    else -> "马上开始"
}
