package com.hearth.feature.butler

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ImageSearch
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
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
import com.hearth.core.data.repository.ButlerRepository
import com.hearth.core.designsystem.component.HearthButton
import com.hearth.core.designsystem.theme.HearthShape
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.model.CaptureResult
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import javax.inject.Inject

data class ImageCaptureUiState(val sending: Boolean = false, val result: CaptureResult? = null, val error: String? = null)

@HiltViewModel
class ImageCaptureViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val butler: ButlerRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(ImageCaptureUiState())
    val state: StateFlow<ImageCaptureUiState> = _state.asStateFlow()

    fun send(uri: Uri, note: String) {
        _state.update { it.copy(sending = true, error = null) }
        viewModelScope.launch {
            val encoded = withContext(Dispatchers.Default) { runCatching { encode(context, uri) }.getOrNull() }
            if (encoded == null) {
                _state.update { it.copy(sending = false, error = "读不了这张图片") }
                return@launch
            }
            butler.captureImage(encoded, "image/jpeg", note)
                .onSuccess { r -> _state.update { it.copy(sending = false, result = r) } }
                .onFailure { e -> _state.update { it.copy(sending = false, error = e.message ?: "识别失败") } }
        }
    }

    companion object {
        /** 长边缩到 1600 像素、JPEG 85%：票据和作业上的字仍清晰，单张通常在 500KB 以内。 */
        fun encode(context: Context, uri: Uri, maxSide: Int = 1600): String {
            val bitmap = decode(context, uri)
            val scale = maxSide.toFloat() / maxOf(bitmap.width, bitmap.height)
            val scaled = if (scale < 1f) {
                Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt(), (bitmap.height * scale).toInt(), true)
            } else {
                bitmap
            }
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
            return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }

        fun decode(context: Context, uri: Uri): Bitmap =
            if (Build.VERSION.SDK_INT >= 28) {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { d, _, _ ->
                    d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
            } else {
                @Suppress("DEPRECATION")
                MediaStore.Images.Media.getBitmap(context.contentResolver, uri)
            }
    }
}

/**
 * 图片交给管家（docs/STATUS.md 第 4 章“多模态”）：票据、通知截图、体检报告、作业和试卷。
 * 图片在家里的视觉模型上识别（按私有数据处理），识别出的文字再按“随手交给管家”处理。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ImageCaptureSheet(uri: Uri, onDismiss: () -> Unit, viewModel: ImageCaptureViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var note by rememberSaveable { mutableStateOf("") }
    val preview by produceState<Bitmap?>(null, uri) {
        value = withContext(Dispatchers.IO) { runCatching { ImageCaptureViewModel.decode(context, uri) }.getOrNull() }
    }
    val result = state.result

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), shape = HearthShape.Sheet, containerColor = com.hearth.core.designsystem.component.sheetContainerColor()) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = Spacing.page).padding(bottom = Spacing.lg).navigationBarsPadding().imePadding(),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            Text("图片交给管家", style = MaterialTheme.typography.titleLarge)
            preview?.let {
                Image(
                    it.asImageBitmap(),
                    contentDescription = "要交给管家的图片",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 220.dp).clip(HearthShape.Card),
                )
            }
            if (result != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    Icon(Icons.Rounded.CheckCircle, null, tint = HearthTheme.semantic.safe)
                    Text(captureMessage(result), style = MaterialTheme.typography.bodyLarge)
                }
                result.transcript?.let {
                    Text("识别出的内容", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    Text(it.take(600), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                HearthButton("好的", onDismiss, modifier = Modifier.fillMaxWidth())
                return@Column
            }
            Text(
                "在家里的模型上识别，不会发到云端。能认出来的（账单、缴费通知、预约）会直接跟进，其余放进待办。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = note,
                onValueChange = { note = it.take(500) },
                placeholder = { Text("说明一下（可选），例如“孩子这次的数学卷子”") },
                modifier = Modifier.fillMaxWidth(),
                maxLines = 3,
                isError = state.error != null,
                supportingText = state.error?.let { e -> @Composable { Text(e) } },
            )
            HearthButton(
                "交给管家",
                onClick = { viewModel.send(uri, note) },
                icon = Icons.Rounded.ImageSearch,
                loading = state.sending,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
