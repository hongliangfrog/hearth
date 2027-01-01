package com.hearth.core.signals.device

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Base64
import com.hearth.core.network.MediaImage
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * 端侧看图三道闸的完整管线（E2b-06~08）：解码 → 感知哈希去重 → OCR/标签初筛 → 涉敏打码 → 压缩。
 * 全过闸才编码；原图只在内存处理、不落盘。自动截图（DeviceSenses）和按需取图（media.analyze）共用。
 */
object ImagePipeline {
    private var store: PHashStore? = null

    private fun hashStore(context: Context): PHashStore =
        store ?: PHashStore(File(context.filesDir, "seen_hashes.txt")).also { store = it }

    /** 解码到长边 ≤1600（软件位图，打码要可写像素）。 */
    fun decode(context: Context, uri: Uri): Bitmap =
        if (Build.VERSION.SDK_INT >= 28) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { d, info, _ ->
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val scale = 1600f / maxOf(info.size.width, info.size.height)
                if (scale < 1f) d.setTargetSize((info.size.width * scale).toInt(), (info.size.height * scale).toInt())
            }
        } else {
            @Suppress("DEPRECATION")
            MediaStore.Images.Media.getBitmap(context.contentResolver, uri)
        }

    /** 压缩到 JPEG 80 + Base64：够视觉模型看清文字，流量也小。 */
    fun compress(bitmap: Bitmap): String {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 80, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    /** 一张图过三道闸；重复或初筛不过返回 null（不上传）。 */
    suspend fun gate(context: Context, uri: Uri): MediaImage? {
        val bmp = decode(context, uri)
        val h = PHash.of(bmp)
        if (hashStore(context).contains(h)) return null
        val ocr = runCatching { OnDeviceOcr.readDetailed(bmp) }.getOrNull()
        val labels = ImageGate.labels(bmp)
        hashStore(context).add(h) // 无论传不传都记哈希，下一轮不再重复判断
        if (!ImageGate.shouldUpload(ocr?.text?.length ?: 0, labels)) return null
        val regions = ImageMask.maskRegions(ocr?.blocks.orEmpty())
        if (regions.isNotEmpty()) ImageMask.applyMask(bmp, regions)
        return MediaImage(compress(bmp), "image/jpeg", ocr?.text)
    }
}
