package com.hearth.core.designsystem.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.hearth.core.designsystem.theme.HearthShape
import com.hearth.core.designsystem.theme.HearthTheme

/** 小标签：图标 + 文字，用于引擎、重复规则、信任区等。 */
@Composable
fun Tag(
    text: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    container: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    content: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    Surface(modifier = modifier, shape = HearthShape.Chip, color = container, contentColor = content) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (icon != null) Icon(icon, contentDescription = null, modifier = Modifier.size(14.dp))
            // 小标签永远一行：放不下由外面换行，不在标签里折成「1 条依 / 据」（真机 20261101）
            Text(text, style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
        }
    }
}

/** 信任区标签：家里（安全绿）/ 云端（靛蓝）。状态同时用图标和文字表达，不只靠颜色。 */
@Composable
fun ZoneTag(local: Boolean, modifier: Modifier = Modifier) {
    val s = HearthTheme.semantic
    if (local) {
        Tag("在家里处理", modifier, Icons.Rounded.Home, s.safeContainer, s.safe)
    } else {
        Tag("使用了云端", modifier, Icons.Rounded.Cloud, s.cloudContainer, s.cloud)
    }
}
