package com.hearth.core.ui

import android.app.Activity
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext

/**
 * 语音输入（docs/STATUS.md 第 4 章“入口”）：调用系统语音识别（支持时离线识别），不需要麦克风权限——
 * 录音由系统识别界面完成，App 只拿到文字。手机没有语音识别服务时不显示按钮。
 */
@Composable
fun VoiceInputButton(
    onResult: (String) -> Unit,
    modifier: Modifier = Modifier,
    /** 递增时自动开始听一次（系统助手入口、连续语音对话） */
    listenTrigger: Int = 0,
) {
    val context = LocalContext.current
    val intent = remember {
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "说吧，我在听")
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
    }
    val available = remember { intent.resolveActivity(context.packageManager) != null }
    if (!available) return
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.takeIf { it.isNotBlank() }?.let(onResult)
    }
    androidx.compose.runtime.LaunchedEffect(listenTrigger) {
        if (listenTrigger > 0) runCatching { launcher.launch(intent) }
    }
    FilledTonalIconButton(onClick = { launcher.launch(intent) }, modifier = modifier) {
        Icon(Icons.Rounded.Mic, contentDescription = "语音输入")
    }
}
