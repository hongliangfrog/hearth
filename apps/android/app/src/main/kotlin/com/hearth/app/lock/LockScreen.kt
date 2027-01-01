package com.hearth.app.lock

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hearth.core.designsystem.component.HearthButton
import com.hearth.core.designsystem.component.HearthFlame
import com.hearth.core.designsystem.theme.Spacing

/** 应用锁遮罩：完全覆盖内容，出现时自动弹出验证。 */
@Composable
fun LockScreen(onUnlock: () -> Unit) {
    LaunchedEffect(Unit) { onUnlock() }
    Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().padding(Spacing.xl),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            HearthFlame(size = 80.dp)
            Spacer(Modifier.height(Spacing.lg))
            Text("Hearth 已锁定", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(Spacing.xl))
            HearthButton("解锁", onClick = onUnlock, icon = Icons.Rounded.Fingerprint)
        }
    }
}
