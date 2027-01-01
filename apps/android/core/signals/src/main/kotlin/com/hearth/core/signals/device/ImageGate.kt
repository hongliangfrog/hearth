package com.hearth.core.signals.device

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * E2b-06 看图初筛（EVOLUTION_DESIGN §10）：上传前先过闸门。
 * 规则（[shouldUpload]，纯函数可单测）：OCR 字数 ≥ 20，或标签命中
 * Document / Paper / Receipt / Screenshot 才允许上传；主体是人像/自拍
 * 且文字少的（私照），一律不上传。拿不准就不传（宁缺不漏隐私）。
 */
object ImageGate {
    const val MIN_OCR_CHARS = 20
    val DOCUMENT_LABELS = setOf("Document", "Paper", "Receipt", "Screenshot")
    val PERSON_LABELS = setOf("Person", "Selfie", "Face")

    fun shouldUpload(ocrChars: Int, labels: Set<String>): Boolean {
        if (ocrChars >= MIN_OCR_CHARS) return true
        return labels.any { it in DOCUMENT_LABELS }
    }

    private val labeler by lazy { ImageLabeling.getClient(ImageLabelerOptions.DEFAULT_OPTIONS) }

    /** 识别失败返回空集（空集 + 文字不足 → 不上传，失败方向安全）。 */
    suspend fun labels(bitmap: Bitmap): Set<String> = suspendCancellableCoroutine { cont ->
        runCatching {
            labeler.process(InputImage.fromBitmap(bitmap, 0))
                .addOnSuccessListener { list -> cont.resume(list.map { it.text }.toSet()) }
                .addOnFailureListener { cont.resume(emptySet()) }
        }.onFailure { if (cont.isActive) cont.resume(emptySet()) }
    }
}
