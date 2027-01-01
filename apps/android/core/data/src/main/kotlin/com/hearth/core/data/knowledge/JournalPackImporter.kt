package com.hearth.core.data.knowledge

import android.content.Context
import com.hearth.core.data.ondevice.EMBED_FILE
import com.hearth.core.model.HearthException
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.inject.Inject
import javax.inject.Singleton

/*
 * 日记包导入（ONDEVICE §4.4、TODO P3-6）。
 *
 * 电脑上 ai_app/scripts/ondevice/export_journal_pack.py（P3 起由 ai_faminy_llm 夜间链路发布，清单格式见契约 I3 hearth.pack/1） 导出三件：
 *   manifest.json   版本、嵌入模型文件名、维度、段数
 *   chunks.jsonl    每行 {id,date,title,sensitivity,text}
 *   vectors.f32     段数 × 维度 的 float32 小端（已归一化）
 * adb push 到 /sdcard/Android/data/<包名>/files/journal-pack/，在「端侧管家」页点导入。
 * 嵌入模型与手机上的不一致就拒绝：向量来自不同模型时余弦没有意义。
 */
@Serializable
data class JournalPackManifest(
    val version: String = "", val embedder: String = "", val dim: Int = 0, val count: Int = 0, val builtAt: String = "",
    /** 契约 I3/X2（hearth.pack/1）：有这个字段就逐项校验；没有就是旧版清单，照旧导入 */
    val schema: String? = null,
    val kind: String? = null,
    val gate: PackGate? = null,
    val files: List<PackFile> = emptyList(),
)

@Serializable
data class PackGate(val status: String = "", val report: String? = null)

@Serializable
data class PackFile(val role: String, val name: String, val bytes: Long, val sha256: String)

/** 清单校验（纯函数，JournalPackManifestContractTest 用契约示例测）。返回 null 表示可以导入。 */
object JournalPackCheck {
    data class Problem(val code: String, val message: String)

    fun check(m: JournalPackManifest, files: Map<String, ByteArray>, embedder: String, dim: Int): Problem? {
        if (m.schema != null) {
            if (m.schema.substringBefore('/') != "hearth.pack") return Problem("journal_pack_version", "这不是 Hearth 的数据包（${m.schema}）")
            if (m.schema != "hearth.pack/1") return Problem("journal_pack_version", "日记包版本太新（${m.schema}），请先升级 Hearth")
            if (m.kind != "journal-pack") return Problem("journal_pack_version", "这个包不是日记包（${m.kind}）")
            if (m.gate?.status != "passed") return Problem("journal_pack_gate", "这个日记包没通过质量检查，不导入" + (m.gate?.report?.let { "（$it）" } ?: ""))
        }
        if (m.embedder != embedder || m.dim != dim) {
            return Problem("journal_pack_embedder", "日记包的嵌入模型（${m.embedder}，${m.dim} 维）与手机上的不一致，请在电脑上用 $embedder 重新导出")
        }
        for (f in m.files) {
            val bytes = files[f.name] ?: return Problem("journal_pack_corrupt", "日记包缺文件 ${f.name}")
            if (bytes.size.toLong() != f.bytes || sha256(bytes) != f.sha256) return Problem("journal_pack_corrupt", "日记包的 ${f.name} 校验不对（传输中损坏？请重新推送）")
        }
        return null
    }

    fun sha256(b: ByteArray): String = java.security.MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
}

@Serializable
private data class PackChunk(val id: String, val date: String, val title: String = "", val sensitivity: String = "private", val text: String)

@Singleton
class JournalPackImporter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val knowledge: LocalKnowledge,
    private val json: Json,
) {
    val dir: File? get() = context.getExternalFilesDir("journal-pack")?.apply { mkdirs() }

    /** 返回导入段数。导入后删除外部目录里的原件（外部目录其他 App 读不到，但没必要留两份）。 */
    suspend fun import(): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val d = dir ?: throw HearthException("no_storage", "外部存储不可用", 0)
            val mf = File(d, "manifest.json").takeIf { it.isFile }
                ?: throw HearthException("journal_pack_missing", "没有找到日记包：请先把 manifest.json / chunks.jsonl / vectors.f32 推到 ${d.absolutePath}", 0)
            val manifest = json.decodeFromString(JournalPackManifest.serializer(), mf.readText())
            val chunkBytes = File(d, "chunks.jsonl").takeIf { it.isFile }?.readBytes()
                ?: throw HearthException("journal_pack_corrupt", "日记包缺 chunks.jsonl", 0)
            val vecBytes = File(d, "vectors.f32").takeIf { it.isFile }?.readBytes()
                ?: throw HearthException("journal_pack_corrupt", "日记包缺 vectors.f32", 0)
            // 契约 I3/X2：新版清单校验版本、质量关卡、每个文件的 sha256；不通过就不导入，也不删原件（方便重推）
            JournalPackCheck.check(manifest, mapOf("chunks.jsonl" to chunkBytes, "vectors.f32" to vecBytes), EMBED_FILE.name, EMBED_DIM)
                ?.let { throw HearthException(it.code, it.message, 0) }
            val chunks = String(chunkBytes, Charsets.UTF_8).lines().filter { it.isNotBlank() }
                .map { json.decodeFromString(PackChunk.serializer(), it) }
            if (chunks.size != manifest.count || vecBytes.size != chunks.size * EMBED_DIM * 4) {
                throw HearthException("journal_pack_corrupt", "日记包不完整：段数 ${chunks.size}/${manifest.count}，向量 ${vecBytes.size / 4 / EMBED_DIM}", 0)
            }
            val buf = ByteBuffer.wrap(vecBytes).order(ByteOrder.LITTLE_ENDIAN)
            val now = System.currentTimeMillis()
            val rows = chunks.map { c ->
                val v = FloatArray(EMBED_DIM) { buf.float }
                Chunk("journal:${c.id}", "journal", c.title, c.date, c.sensitivity, c.text, now, v)
            }
            knowledge.replaceSource("journal", rows)
            listOf("manifest.json", "chunks.jsonl", "vectors.f32").forEach { File(d, it).delete() }
            rows.size
        }
    }

    companion object {
        const val EMBED_DIM = 512
    }
}
