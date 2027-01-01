package com.hearth.core.designsystem.component

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hearth.core.designsystem.R
import com.hearth.core.designsystem.theme.GlassShape
import com.hearth.core.designsystem.theme.GlassTheme
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Tone

/*
 * 线描风格的部件（2026-11-01 精装修，docs/UI_REDESIGN.md 第 8 章）：
 * 跟智能体的卡通头像一个路子——墨色线条 + 浅色圆角方块底，颜色只出现在底色上。
 * 图标方块（IconTile）、卡通头像方块（PortraitTile）、数字格（StatTile）都在这里。
 */

/** 头像和图标方块共用的圆角比例（和 feature/chat 的 AvatarArt.CORNER 一样）。 */
const val TILE_CORNER = 0.28f

/** 按 sRGB 直接混色（和设计稿一致；Compose 的 lerp 在 Oklab 里混，颜色会和设计稿不一样）。 */
fun mixColor(a: Color, b: Color, t: Float) = Color(a.red + (b.red - a.red) * t, a.green + (b.green - a.green) * t, a.blue + (b.blue - a.blue) * t, a.alpha)

/**
 * 智能体的卡通头像（Notionists by Zoish，CC0 1.0；scripts/design/agent_avatars.py 生成的 VectorDrawable）。
 * 名字是 AGENT.md 的 portrait。新加一张头像：portraits.json 里写长相、跑一遍脚本，再在这里加一行。
 */
object Portraits {
    /** 卡通头像的底色：它的颜色和白色混出来的浅色（同 portraits.json 的 tile_mix）。 */
    const val TILE_MIX = 0.66f

    @DrawableRes
    fun res(name: String?): Int? = when (name) {
        "chief" -> R.drawable.agent_portrait_chief
        "affairs" -> R.drawable.agent_portrait_affairs
        "finance" -> R.drawable.agent_portrait_finance
        "nutrition" -> R.drawable.agent_portrait_nutrition
        "family" -> R.drawable.agent_portrait_family
        "study" -> R.drawable.agent_portrait_study
        "insight" -> R.drawable.agent_portrait_insight
        "life" -> R.drawable.agent_portrait_life
        "work" -> R.drawable.agent_portrait_work
        else -> null
    }

    fun tile(color: Color): Color = mixColor(color, Color.White, TILE_MIX)
}

/**
 * 卡通头像方块：浅色底 + 简笔画的人。认不出名字时画一个字（[fallback]）。
 * [color] 是这位智能体的颜色（AGENT.md 的 color）。
 */
@Composable
fun PortraitTile(name: String?, color: Color, modifier: Modifier = Modifier, size: Dp = 44.dp, fallback: String = "", corner: Float = TILE_CORNER) {
    val shape = RoundedCornerShape(size * corner)
    val res = Portraits.res(name)
    Box(modifier.size(size).clip(shape).background(Portraits.tile(color)), contentAlignment = Alignment.Center) {
        if (res != null) {
            Image(painterResource(res), contentDescription = null, modifier = Modifier.fillMaxSize())
        } else if (fallback.isNotBlank()) {
            Text(fallback.take(1), color = mixColor(color, Color.Black, 0.35f), fontSize = (size.value * 0.42f).sp, fontWeight = FontWeight.Medium)
        }
    }
}

/**
 * 图标方块：浅色底 + 线条图标（调用方尽量传 Icons.Outlined 的图标，看起来像线描）。
 * 浅色主题下图标色往墨色压一点，和头像的黑色线条放在一起不跳。
 */
@Composable
fun IconTile(icon: ImageVector, tone: Tone, modifier: Modifier = Modifier, size: Dp = 40.dp) {
    val c = GlassTheme.tone(tone)
    val g = HearthTheme.glass
    val tint = if (g.dark) c.content else mixColor(c.content, g.ink, 0.22f)
    Box(modifier.size(size).clip(RoundedCornerShape(size * TILE_CORNER)).background(c.container), contentAlignment = Alignment.Center) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(size * 0.54f))
    }
}

/**
 * 数字格：图标方块 + 大号数值 + 一行说明。数值和说明都是一行，放不下就省略，不会把格子撑高。
 * （真机 20261101：「我的」页健康卡里四格挤在右边 60% 的宽度里，「开机后共走 12345 步」折成三行。）
 */
@Composable
fun StatTile(
    icon: ImageVector,
    tone: Tone,
    value: String,
    label: String,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val g = HearthTheme.glass
    val body: @Composable () -> Unit = {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp).clearAndSetSemantics { contentDescription = "$label：$value" },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            IconTile(icon, tone, size = 34.dp)
            Column(Modifier.weight(1f)) {
                Text(value, style = MaterialTheme.typography.titleMedium.copy(fontSize = 16.sp), color = g.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(label, style = MaterialTheme.typography.labelMedium, color = g.inkSoft, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    if (onClick != null) {
        Surface(onClick = onClick, shape = GlassShape.Tile, color = g.inset, modifier = modifier.heightIn(min = 64.dp)) { body() }
    } else {
        Surface(shape = GlassShape.Tile, color = g.inset, modifier = modifier.heightIn(min = 64.dp)) { body() }
    }
}
