package com.hearth.core.signals.device

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * 端上文字识别（需求 24.2）：ML Kit 中文识别（捆绑模型，离线、不依赖 Google Play 服务）。
 *
 * 用途：没有配视觉模型时，家里的多图管线靠这里给的文字继续工作；配了视觉模型时作为兜底，
 * 视觉模型失败也不至于整张图丢掉。识别结果最多 8000 字，家里收到后还会再做一次脱敏。
 */
object OnDeviceOcr {
    private val recognizer by lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }

    /** 识别失败或没有文字返回 null，不抛异常（OCR 只是锦上添花）。 */
    suspend fun read(bitmap: Bitmap): String? = readDetailed(bitmap)?.text

    /** E2b-07 打码需要文字块坐标：带包围盒的完整结果（失败同样返回 null）。 */
    data class OcrResult(val text: String, val blocks: List<OcrBlock>)

    suspend fun readDetailed(bitmap: Bitmap): OcrResult? = suspendCancellableCoroutine { cont ->
        runCatching {
            recognizer.process(InputImage.fromBitmap(bitmap, 0))
                .addOnSuccessListener { r ->
                    val text = r.text.trim().takeIf { it.length >= 4 }?.take(8000)
                    if (text == null) {
                        cont.resume(null)
                    } else {
                        val blocks = r.textBlocks.mapNotNull { b ->
                            val box = b.boundingBox ?: return@mapNotNull null
                            OcrBlock(b.text, box.left, box.top, box.right, box.bottom)
                        }
                        cont.resume(OcrResult(text, blocks))
                    }
                }
                .addOnFailureListener { cont.resume(null) }
        }.onFailure { if (cont.isActive) cont.resume(null) }
    }
}
