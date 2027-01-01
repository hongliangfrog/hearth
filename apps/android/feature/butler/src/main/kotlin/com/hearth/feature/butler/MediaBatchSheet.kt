package com.hearth.feature.butler

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ImageSearch
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.repository.MindRepository
import com.hearth.core.designsystem.component.HearthButton
import com.hearth.core.designsystem.theme.HearthShape
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.network.MediaBatchView
import com.hearth.core.network.MediaImage
import com.hearth.core.signals.device.OnDeviceOcr
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class MediaBatchUiState(
    /** 本地压缩进度（第几张，0 表示没有在压缩） */
    val encoding: Int = 0,
    val uploading: Boolean = false,
    val batch: MediaBatchView? = null,
    val error: String? = null,
) {
    val busy: Boolean get() = encoding > 0 || uploading || (batch != null && !batch.finished)
}

@HiltViewModel
class MediaBatchViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val mind: MindRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(MediaBatchUiState())
    val state: StateFlow<MediaBatchUiState> = _state.asStateFlow()
    private var poll: Job? = null

    /**
     * 压缩 → 一次上传（最多 20 张）→ 每 2 秒查一次进度，直到识别和分析完成（最长约 5 分钟）。
     * 单张解码失败跳过，不影响其余。
     */
    fun send(uris: List<Uri>, note: String, source: String) {
        if (_state.value.busy) return
        _state.value = MediaBatchUiState(encoding = 1)
        viewModelScope.launch {
            val images = mutableListOf<MediaImage>()
            uris.take(MAX).forEachIndexed { i, uri ->
                _state.update { it.copy(encoding = i + 1) }
                withContext(Dispatchers.Default) {
                    runCatching {
                        val data = ImageCaptureViewModel.encode(context, uri)
                        // 端上文字识别随图一起交给家里：视觉模型没配或失败时，家里靠它继续
                        val ocr = runCatching { OnDeviceOcr.read(ImageCaptureViewModel.decode(context, uri)) }.getOrNull()
                        MediaImage(data, "image/jpeg", ocr)
                    }.getOrNull()
                }?.let { images += it }
            }
            if (images.isEmpty()) {
                _state.update { it.copy(encoding = 0, error = "这些图片都读不了") }
                return@launch
            }
            _state.update { it.copy(encoding = 0, uploading = true) }
            mind.submitMedia(source, note, images)
                .onSuccess { b ->
                    _state.update { it.copy(uploading = false, batch = b) }
                    if (!b.finished) watch(b.id)
                }
                .onFailure { e -> _state.update { it.copy(uploading = false, error = e.message ?: "上传失败") } }
        }
    }

    private fun watch(id: String) {
        poll?.cancel()
        poll = viewModelScope.launch {
            repeat(150) {
                delay(2_000)
                val b = mind.mediaBatch(id).getOrNull() ?: return@repeat
                _state.update { it.copy(batch = b) }
                if (b.finished) return@launch
            }
        }
    }

    companion object {
        const val MAX = 20
    }
}

/**
 * 多张图片交给管家（需求 24）：聊天截图、订单、票据、成绩单一起识别，
 * 管家逐张转文字，再整体分析出待办、要记住的事和发现。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MediaBatchSheet(
    uris: List<Uri>,
    onDismiss: () -> Unit,
    source: String = "share",
    viewModel: MediaBatchViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var note by rememberSaveable { mutableStateOf("") }
    val batch = state.batch
    val shown = uris.take(MediaBatchViewModel.MAX)

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), shape = HearthShape.Sheet, containerColor = com.hearth.core.designsystem.component.sheetContainerColor()) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.page)
                .padding(bottom = Spacing.lg)
                .navigationBarsPadding()
                .imePadding(),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            Text("${shown.size} 张图片交给管家", style = MaterialTheme.typography.titleLarge)
            if (uris.size > shown.size) {
                Text("一次最多 ${MediaBatchViewModel.MAX} 张，其余的请再分享一次", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
            }
            Thumbnails(shown)
            when {
                batch != null && batch.finished -> BatchResult(batch, onDismiss)
                state.busy -> Progress(state, shown.size)
                else -> {
                    Text(
                        "逐张识别成文字，再整体分析：要办的事放进待办，要记住的记下来，发现的问题告诉你。图片按私有数据处理，30 天后自动删除。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = note,
                        onValueChange = { note = it.take(500) },
                        placeholder = { Text("想让管家做什么（可选），例如“整理这几笔报销”“这是孩子的课表”") },
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 3,
                        isError = state.error != null,
                        supportingText = state.error?.let { e -> @Composable { Text(e) } },
                    )
                    HearthButton(
                        "交给管家",
                        onClick = { viewModel.send(shown, note, source) },
                        icon = Icons.Rounded.ImageSearch,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
private fun Thumbnails(uris: List<Uri>) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        uris.forEach { uri -> Thumb(uri) }
    }
}

@Composable
private fun Thumb(uri: Uri) {
    val context = LocalContext.current
    val bmp by produceState<Bitmap?>(null, uri) {
        value = withContext(Dispatchers.IO) { runCatching { thumbnail(context, uri) }.getOrNull() }
    }
    bmp?.let {
        Image(
            it.asImageBitmap(),
            contentDescription = "要交给管家的图片",
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(72.dp).clip(HearthShape.Chip),
        )
    }
}

private fun thumbnail(context: Context, uri: Uri): Bitmap {
    val full = ImageCaptureViewModel.decode(context, uri)
    val scale = 216f / maxOf(full.width, full.height)
    return if (scale < 1f) Bitmap.createScaledBitmap(full, (full.width * scale).toInt(), (full.height * scale).toInt(), true) else full
}

@Composable
private fun Progress(state: MediaBatchUiState, total: Int) {
    val b = state.batch
    val (label, fraction) = when {
        state.encoding > 0 -> "正在压缩第 ${state.encoding}/$total 张" to state.encoding.toFloat() / total / 3f
        state.uploading -> "正在上传" to 0.33f
        b != null -> {
            val done = b.processed
            (if (done < b.count) "正在识别第 ${done + 1}/${b.count} 张" else "识别完了，正在整体分析") to (0.4f + 0.6f * done / b.count.coerceAtLeast(1))
        }
        else -> "准备中" to 0f
    }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        LinearProgressIndicator(progress = { fraction.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("可以先关掉，管家会在后台继续，结果会出现在今天页和管家日志里", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun BatchResult(b: MediaBatchView, onDismiss: () -> Unit) {
    val failed = b.items.count { it.status == "failed" }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        Icon(Icons.Rounded.CheckCircle, null, tint = HearthTheme.semantic.safe)
        Text(
            when (b.status) {
                "failed" -> "这批图片没能识别"
                "partial" -> "识别了 ${b.count - failed}/${b.count} 张"
                else -> "${b.count} 张都看完了"
            },
            style = MaterialTheme.typography.bodyLarge,
        )
    }
    val a = b.analysis
    (a?.summary?.takeIf { it.isNotBlank() } ?: b.summary)?.let {
        Text(it, style = MaterialTheme.typography.bodyMedium)
    }
    if (a != null) {
        ResultList("要办的事", a.todos.map { t -> listOfNotNull(t.title, t.due, t.amount?.let { m -> money(m) }).joinToString(" · ") })
        ResultList("记下来的", a.memories)
        ResultList("管家发现", a.insights.map { "${it.title}：${it.why}" })
        ResultList("需要你补充", a.questions)
    }
    if (failed > 0) {
        Text("有 $failed 张没认出来（太模糊或不支持的格式），可以重新截一张再发", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    HearthButton("好的", onDismiss, modifier = Modifier.fillMaxWidth())
}

@Composable
private fun ResultList(title: String, lines: List<String>) {
    if (lines.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        lines.take(10).forEach { Text("· $it", style = MaterialTheme.typography.bodySmall) }
    }
}
