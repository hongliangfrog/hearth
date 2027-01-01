package com.hearth.core.designsystem.component

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp

enum class ButtonStyle { Filled, Tonal, Outlined, Text }

/**
 * 统一按钮：最小高度 48dp（无障碍），支持加载态（加载中不可点击，宽度不跳动）。
 */
@Composable
fun HearthButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: ButtonStyle = ButtonStyle.Filled,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    loading: Boolean = false,
) {
    val content: @Composable () -> Unit = {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (loading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = LocalContentColor.current,
                )
                Spacer(Modifier.width(8.dp))
            } else if (icon != null) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
            }
            Text(text)
        }
    }
    val m = modifier.heightIn(min = 48.dp)
    val isEnabled = enabled && !loading
    when (style) {
        ButtonStyle.Filled -> Button(onClick, m, isEnabled) { content() }
        ButtonStyle.Tonal -> FilledTonalButton(onClick, m, isEnabled) { content() }
        ButtonStyle.Outlined -> OutlinedButton(onClick, m, isEnabled) { content() }
        ButtonStyle.Text -> TextButton(onClick, m, isEnabled) { content() }
    }
}
