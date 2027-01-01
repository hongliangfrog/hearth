package com.hearth.feature.onboarding

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hearth.core.designsystem.component.HearthButton
import com.hearth.core.designsystem.component.HearthFlame
import com.hearth.core.designsystem.component.rememberHaptics
import com.hearth.core.designsystem.theme.HearthShape
import com.hearth.core.designsystem.theme.Spacing
import kotlinx.coroutines.delay

@Composable
fun PairingRoute(
    deepLinkUrl: String?,
    deepLinkToken: String?,
    onPaired: () -> Unit,
    /** 跳过配对，先用手机云端（访客模式） */
    onSkipToGuest: () -> Unit = {},
    viewModel: PairingViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(deepLinkUrl, deepLinkToken) { viewModel.prefill(deepLinkUrl, deepLinkToken) }
    val haptics = rememberHaptics()
    LaunchedEffect(state.step) {
        if (state.step == PairingUiState.Step.Done) {
            haptics.confirm()
            delay(1200) // 让“已连接”状态停留片刻
            onPaired()
        }
    }
    BackHandler(enabled = state.step == PairingUiState.Step.Connect) { viewModel.back() }
    PairingScreen(
        state = state,
        onStart = viewModel::start,
        onUrl = viewModel::onUrl,
        onToken = viewModel::onToken,
        onSubmit = viewModel::submit,
        onSkip = onSkipToGuest,
    )
}

@Composable
fun PairingScreen(
    state: PairingUiState,
    onStart: () -> Unit,
    onUrl: (String) -> Unit,
    onToken: (String) -> Unit,
    onSubmit: () -> Unit,
    onSkip: () -> Unit = {},
) {
    Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxSize()) {
        AnimatedContent(
            targetState = state.step,
            transitionSpec = {
                (slideInHorizontally { it / 4 } + fadeIn()) togetherWith (slideOutHorizontally { -it / 4 } + fadeOut())
            },
            label = "pairingStep",
        ) { step ->
            when (step) {
                PairingUiState.Step.Welcome -> Welcome(onStart, onSkip)
                PairingUiState.Step.Connect -> Connect(state, onUrl, onToken, onSubmit)
                PairingUiState.Step.Done -> Connected(state.connectedTo.orEmpty())
            }
        }
    }
}

@Composable
private fun Welcome(onStart: () -> Unit, onSkip: () -> Unit) {
    Column(
        Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(horizontal = Spacing.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.weight(1f))
        HearthFlame(size = 112.dp, animated = true)
        Spacer(Modifier.height(Spacing.xl))
        Text("Hearth", style = MaterialTheme.typography.displaySmall)
        Spacer(Modifier.height(Spacing.xs))
        Text(
            "你的家庭管家",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(Spacing.xxl))
        Promise(Icons.Rounded.Home, "数据留在家里", "所有记录只保存在你家的主机上")
        Promise(Icons.Rounded.Lock, "个人信息不出门", "涉及家人和隐私的问题只交给家里的模型")
        Promise(Icons.Rounded.CheckCircle, "重要的事你说了算", "删除、对外、涉及钱的操作都先问你")
        Spacer(Modifier.weight(1.2f))
        HearthButton("连接我的家", onClick = onStart, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(Spacing.sm))
        TextButton(onClick = onSkip, modifier = Modifier.fillMaxWidth()) {
            Text("先不连接，用手机云端聊聊（内置千问）")
        }
        Spacer(Modifier.height(Spacing.lg))
    }
}

@Composable
private fun Promise(icon: ImageVector, title: String, body: String) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.md),
    ) {
        Surface(shape = HearthShape.Chip, color = MaterialTheme.colorScheme.primaryContainer) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.padding(10.dp).size(20.dp))
        }
        Column {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(body, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun Connect(state: PairingUiState, onUrl: (String) -> Unit, onToken: (String) -> Unit, onSubmit: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    var showToken by rememberSaveable { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (state.url.isEmpty()) focus.requestFocus() }

    Column(
        Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.xl),
    ) {
        Spacer(Modifier.height(Spacing.xxl))
        HearthFlame(size = 48.dp)
        Spacer(Modifier.height(Spacing.lg))
        Text("连接到家里的 Hearth", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(Spacing.xs))
        Text(
            "在家里的主机上运行 hearthd token issue-device --label 我的手机，把地址和令牌填在这里。家人配对时，填管理员在“家庭成员”里生成的邀请码即可。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(Spacing.xl))

        OutlinedTextField(
            value = state.url,
            onValueChange = onUrl,
            label = { Text("服务器地址") },
            placeholder = { Text("https://hearth.xxx.ts.net") },
            leadingIcon = { Icon(Icons.Rounded.Dns, null) },
            singleLine = true,
            shape = HearthShape.Chip,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
            modifier = Modifier.fillMaxWidth().focusRequester(focus),
        )
        Spacer(Modifier.height(Spacing.md))
        OutlinedTextField(
            value = state.token,
            onValueChange = onToken,
            label = { Text("设备令牌或邀请码") },
            placeholder = { Text("hth_… 或 123-456-abcdef") },
            leadingIcon = { Icon(Icons.Rounded.Key, null) },
            trailingIcon = {
                Row {
                    IconButton(onClick = { clipboard.getText()?.text?.let(onToken) }) {
                        Icon(Icons.Rounded.ContentPaste, contentDescription = "粘贴令牌")
                    }
                    IconButton(onClick = { showToken = !showToken }) {
                        Icon(
                            if (showToken) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                            contentDescription = if (showToken) "隐藏令牌" else "显示令牌",
                        )
                    }
                }
            },
            singleLine = true,
            shape = HearthShape.Chip,
            visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { onSubmit() }),
            modifier = Modifier.fillMaxWidth(),
        )

        if (state.error != null) {
            Spacer(Modifier.height(Spacing.md))
            Surface(shape = HearthShape.Chip, color = MaterialTheme.colorScheme.errorContainer) {
                Text(
                    state.error,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.fillMaxWidth().padding(Spacing.md),
                )
            }
        }

        Spacer(Modifier.height(Spacing.xl))
        HearthButton(
            text = if (state.loading) "正在连接…" else "连接",
            onClick = onSubmit,
            enabled = state.canSubmit,
            loading = state.loading,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(Spacing.md))
        Text(
            "令牌会用手机的安全芯片加密保存，不会上传到任何第三方。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(Spacing.xl))
    }
}

@Composable
private fun Connected(householdName: String) {
    Column(
        Modifier.fillMaxSize().padding(Spacing.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        // 从不可见过渡到可见，才能真正播放进入动画
        val visible = remember { MutableTransitionState(false).apply { targetState = true } }
        AnimatedVisibility(visibleState = visible, enter = scaleIn() + fadeIn()) {
            Surface(shape = HearthShape.Card, color = MaterialTheme.colorScheme.primaryContainer) {
                Icon(
                    Icons.Rounded.CheckCircle,
                    null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(Spacing.lg).size(48.dp),
                )
            }
        }
        Spacer(Modifier.height(Spacing.lg))
        Text("已连接到「$householdName」", style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
    }
}
