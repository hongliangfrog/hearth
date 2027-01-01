package com.hearth.core.signals.device

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Base64
import androidx.core.content.ContextCompat
import com.hearth.core.data.brain.BrainClient
import com.hearth.core.data.brain.MediaProcessor
import com.hearth.core.data.brain.RawItem
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 多模态处理（ODA M4-3 / M4-4 / M4-5）：相册新图、PDF、批量图片。
 * 先做本机文字识别（ML Kit，离线、快）；识别不出多少字的图再交给本机视觉模型（约 20 秒一张，所以限量）。
 * 相册扫描只处理主人开启后新增的图，已看过的记下 id，不重复。
 */
@Singleton
class MediaIngest @Inject constructor(
    @ApplicationContext private val context: Context,
    private val brain: BrainClient,
) : MediaProcessor {
    private val seenFile get() = File(context.filesDir, "album_seen.txt")

    private fun seen(): MutableSet<String> = runCatching { seenFile.readLines().toMutableSet() }.getOrDefault(mutableSetOf())

    private fun canReadImages(): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE
        return ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
    }

    override suspend fun albumScan(days: Int): List<RawItem> {
        if (!canReadImages()) return emptyList()
        val since = System.currentTimeMillis() / 1000 - days * 86_400L
        val done = seen()
        val out = ArrayList<RawItem>()
        val newSeen = ArrayList<String>()
        context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.DATE_ADDED),
            "${MediaStore.Images.Media.DATE_ADDED} >= ?", arrayOf(since.toString()),
            "${MediaStore.Images.Media.DATE_ADDED} DESC",
        )?.use { c ->
            var budget = 25
            while (c.moveToNext() && budget > 0) {
                val id = c.getLong(0).toString()
                if (id in done) continue
                budget--
                newSeen += id
                val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0))
                val bmp = runCatching { ImagePipeline.decode(context, uri) }.getOrNull() ?: continue
                val text = runCatching { OnDeviceOcr.read(bmp) }.getOrNull().orEmpty()
                bmp.recycle()
                // 只留像"有事"的图：截图、单据、通知、课表；风景照、自拍没有文字，直接略过
                if (text.length >= 20 && ValueScorer.score(text) >= ValueScorer.THRESHOLD) {
                    out += RawItem("album", null, ValueScorer.mask(text).take(1500), c.getLong(2) * 1000, "相册 ${c.getString(1)}")
                }
            }
        }
        if (newSeen.isNotEmpty()) runCatching { seenFile.appendText(newSeen.joinToString("\n", postfix = "\n")) }
        return out
    }

    override suspend fun fileText(uri: String): String? {
        val u = Uri.parse(uri)
        val type = context.contentResolver.getType(u).orEmpty()
        return runCatching {
            when {
                type == "application/pdf" -> pdfText(u)
                type.startsWith("image/") -> ImagePipeline.decode(context, u).let { b -> OnDeviceOcr.read(b).also { b.recycle() } }
                else -> context.contentResolver.openInputStream(u)?.use { String(it.readBytes().take(400_000).toByteArray(), Charsets.UTF_8) }
            }
        }.getOrNull()
    }

    private suspend fun pdfText(u: Uri): String? {
        val pfd: ParcelFileDescriptor = context.contentResolver.openFileDescriptor(u, "r") ?: return null
        return pfd.use { fd ->
            PdfRenderer(fd).use { r ->
                val sb = StringBuilder()
                for (i in 0 until minOf(r.pageCount, 5)) {
                    r.openPage(i).use { page ->
                        val scale = 2
                        val bmp = Bitmap.createBitmap(page.width * scale, page.height * scale, Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(android.graphics.Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        OnDeviceOcr.read(bmp)?.let { sb.appendLine(it) }
                        bmp.recycle()
                    }
                }
                sb.toString().trim().takeIf { it.isNotEmpty() }
            }
        }
    }

    override suspend fun processImages(imagesBase64: List<String>, note: String?): Pair<List<String>, String> {
        val texts = ArrayList<String>()
        var visionLeft = 4
        for (b64 in imagesBase64.take(20)) {
            val bytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull() ?: continue
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: continue
            var t = runCatching { OnDeviceOcr.read(bmp) }.getOrNull().orEmpty()
            bmp.recycle()
            if (t.length < 30 && visionLeft > 0 && brain.available()) {
                visionLeft--
                t = runCatching {
                    brain.complete("用一两句话说清楚这张图里和主人生活事务有关的信息（是什么、金额、日期、要做什么）。没有就说“无”。", note ?: "看图", 160, listOf(b64))
                }.getOrDefault(t)
            }
            texts += ValueScorer.mask(t).take(800)
        }
        val joined = texts.filter { it.isNotBlank() && it != "无" }
        if (joined.isEmpty()) return texts to "这批图片里没有识别到有用的文字。"
        val summary = if (brain.available()) runCatching {
            brain.complete("把下面几张图的内容汇总成不超过 3 句话，突出需要主人做的事、金额和日期。不要编造。", joined.joinToString("\n---\n").take(2500), 200)
        }.getOrNull() else null
        return texts to (summary ?: joined.take(2).joinToString("；") { it.take(60) })
    }
}
