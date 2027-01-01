package com.hearth.app.brain

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.hearth.core.data.brain.CsvImport
import com.hearth.core.data.brain.Ingestor
import com.hearth.core.data.brain.LocalRecords
import com.hearth.core.data.brain.MediaProcessor
import com.hearth.core.data.brain.RawItem
import com.hearth.core.data.brain.Rec
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID
import javax.inject.Inject

/**
 * 分享文件给管家（ODA M4-4 / M4-16）：
 *  - 账单 CSV → 解析成收支流水（重复的自动跳过）；
 *  - PDF / 其他文本 → 本机识别文字 → 抽取待办与金额，进时间线可检索。
 * 全程在本机，不上传。无界面，处理完弹一句结果就关。
 */
@AndroidEntryPoint
class ShareFileActivity : androidx.activity.ComponentActivity() {
    @Inject lateinit var media: MediaProcessor
    @Inject lateinit var ingestor: Ingestor
    @Inject lateinit var records: LocalRecords
    @Inject lateinit var backend: com.hearth.core.data.local.LocalBackend
    @Inject lateinit var reminders: com.hearth.core.data.repository.ReminderRepository

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri: Uri? = if (android.os.Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
        if (uri == null) { finish(); return }
        lifecycleScope.launch {
            val msg = withContext(Dispatchers.IO) { handle(uri) }
            Toast.makeText(this@ShareFileActivity, msg, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private suspend fun handle(uri: Uri): String = runCatching {
        val type = contentResolver.getType(uri).orEmpty()
        val name = uri.lastPathSegment.orEmpty()
        // 换机恢复（V3 6.1）：「导出我的数据」得到的文件分享过来，就按备份恢复
        if (type.contains("json") || name.endsWith(".json", true)) {
            val root = runCatching {
                contentResolver.openInputStream(uri)?.use { kotlinx.serialization.json.Json.parseToJsonElement(it.readBytes().decodeToString()) } as? JsonObject
            }.getOrNull()
            if (!com.hearth.core.data.local.LocalBackup.isBackup(root)) return "这个文件不是 Hearth 导出的备份"
            val r = backend.restore(root!!)
            reminders.sync() // 刷新提醒缓存，本机闹钟随之重排
            return "已恢复：记录 ${r.records} 条、提醒 ${r.reminders} 条、资料 ${r.chunks} 段" + if (r.skipped > 0) "（已有的 ${r.skipped} 条跳过）" else ""
        }
        if (type.contains("csv") || type.contains("excel") || name.endsWith(".csv", true)) {
            val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return "读不到这个文件"
            val rows = CsvImport.parseBytes(bytes)
            if (rows.isEmpty()) return "没有识别出账单（支持支付宝、微信、常见银行 CSV）"
            var added = 0
            for (r in rows) {
                val rec = Rec(
                    UUID.randomUUID().toString(), "txn", "done", r.merchant, "", r.atMillis, r.amountCents, "import", name, "txn:imp:${r.dedupe}",
                    JsonObject(mapOf("dir" to JsonPrimitive(r.dir), "category" to JsonPrimitive(r.category), "merchant" to JsonPrimitive(r.merchant))),
                )
                if (records.put(rec)) added++
            }
            "导入账单：识别 ${rows.size} 笔，新增 $added 笔"
        } else {
            val text = media.fileText(uri.toString()) ?: return "没有识别出文字"
            val r = ingestor.ingest(RawItem("file", null, text.take(6000), ref = name.ifBlank { "分享的文件" }))
            "已读取文件：新增事项 ${r.matters}、收支 ${r.txns}" + if (r.queued > 0) "，另有 ${r.queued} 段交给大脑慢慢看" else ""
        }
    }.getOrElse { "处理失败：${it.message}" }

    @Suppress("unused")
    private val keep: Activity? = null
}
