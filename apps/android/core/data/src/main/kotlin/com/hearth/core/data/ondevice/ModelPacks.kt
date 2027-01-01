package com.hearth.core.data.ondevice

import android.content.Context
import com.hearth.core.model.HearthException
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/*
 * 端侧模型包（ONDEVICE_VL_RAG_AGENT.md §5.2，FULL_SENSE U1）。
 *
 * 一个包 = 若干文件（主模型 / 视觉投影 / 嵌入），每个文件都有 sha256；校验不过的文件当作不存在。
 * 来源：hf-mirror 上的 unsloth Qwen3.5 GGUF（Q4_K_M）与 CompendiumLabs bge-small-zh-v1.5 GGUF。
 * sha256 由 2026-10-17 在开发机下载后计算，见 scripts/ondevice/SHA256SUMS。
 *
 * 两种安装方式：
 *   1. App 内下载（断点续传 + 流式校验）；
 *   2. 开发期从电脑 `adb push` 到 /sdcard/Android/data/<包名>/files/models/，在设置页点「导入」。
 */
enum class PackFileRole { LLM, MMPROJ, EMBED }

data class PackFile(val role: PackFileRole, val name: String, val url: String, val sha256: String, val bytes: Long)

data class ModelPack(
    val id: String,
    val label: String,
    val note: String,
    val files: List<PackFile>,
    val ctx: Int,
    val minRamGb: Int,
) {
    val bytes: Long get() = files.sumOf { it.bytes }
    fun file(role: PackFileRole): PackFile? = files.firstOrNull { it.role == role }
}

const val PACK_2B = "qwen3.5-2b-q4"
const val PACK_4B = "qwen3.5-4b-q4"
const val PACK_EMBED = "bge-small-zh"

private const val HF = "https://hf-mirror.com"

val EMBED_FILE = PackFile(
    PackFileRole.EMBED, "bge-small-zh-v1.5-f16.gguf",
    "$HF/CompendiumLabs/bge-small-zh-v1.5-gguf/resolve/main/bge-small-zh-v1.5-f16.gguf",
    "ab9b81d9cd329c712eee379cf0068eabe6a5e2a01d0def61535eba9384085e2c", 47_886_240L,
)

private val BUILTIN_PACKS = listOf(
    ModelPack(
        id = PACK_2B,
        label = "Qwen3.5-2B（推荐）",
        note = "约 2.0GB。Magic 6 实测：生成 18–25 字/秒，看一张图约 20 秒",
        files = listOf(
            PackFile(
                PackFileRole.LLM, "qwen3.5-2b-q4_k_m.gguf",
                "$HF/unsloth/Qwen3.5-2B-GGUF/resolve/main/Qwen3.5-2B-Q4_K_M.gguf",
                "aaf42c8b7c3cab2bf3d69c355048d4a0ee9973d48f16c731c0520ee914699223", 1_280_835_840L,
            ),
            PackFile(
                PackFileRole.MMPROJ, "qwen3.5-2b-mmproj-f16.gguf",
                "$HF/unsloth/Qwen3.5-2B-GGUF/resolve/main/mmproj-F16.gguf",
                "7035e9cb8d7c6a9681d07eef9a364783e86ea4cd73faab2eabb4f43a101830c7", 668_227_264L,
            ),
        ),
        ctx = 8192,
        minRamGb = 6,
    ),
    ModelPack(
        id = PACK_4B,
        label = "Qwen3.5-4B（更聪明，更慢）",
        note = "约 3.4GB。Magic 6 实测：生成约 5 字/秒，适合不急的复杂问题",
        files = listOf(
            PackFile(
                PackFileRole.LLM, "qwen3.5-4b-q4_k_m.gguf",
                "$HF/unsloth/Qwen3.5-4B-GGUF/resolve/main/Qwen3.5-4B-Q4_K_M.gguf",
                "00fe7986ff5f6b463e62455821146049db6f9313603938a70800d1fb69ef11a4", 2_740_937_888L,
            ),
            PackFile(
                PackFileRole.MMPROJ, "qwen3.5-4b-mmproj-f16.gguf",
                "$HF/unsloth/Qwen3.5-4B-GGUF/resolve/main/mmproj-F16.gguf",
                "cd88edcf8d031894960bb0c9c5b9b7e1fea6ebee02b9f7ce925a00d12891f864", 672_423_616L,
            ),
        ),
        ctx = 8192,
        minRamGb = 12,
    ),
)

/** 文件状态：已就绪 / 下载中（进度）/ 缺失 */
data class PackFileState(val file: PackFile, val ready: Boolean, val progress: Float? = null)

data class PacksState(val files: Map<String, PackFileState> = emptyMap(), val busy: String? = null, val error: String? = null) {
    fun ready(pack: ModelPack): Boolean = pack.files.all { files[it.name]?.ready == true }
    val embedReady: Boolean get() = files[EMBED_FILE.name]?.ready == true
}

/**
 * 模型目录（ODA M3-8）：内置 Qwen3.5 2B / 4B / 嵌入，另可在 filesDir/models/catalog.json 里追加任意 GGUF 模型包，
 * 不用改代码、不用重新发版：同 id 覆盖内置，新 id 追加。格式见 docs/shengji/ODA_VALUE.md「加一个新模型」。
 */
object ModelCatalog {
    @Volatile var packs: List<ModelPack> = BUILTIN_PACKS
        private set

    fun load(context: Context) {
        val f = File(context.filesDir, "models/catalog.json")
        if (!f.isFile) { packs = BUILTIN_PACKS; return }
        val extra = runCatching {
            val arr = org.json.JSONArray(f.readText())
            (0 until arr.length()).mapNotNull { i -> parsePack(arr.getJSONObject(i)) }
        }.getOrDefault(emptyList())
        packs = BUILTIN_PACKS.filter { b -> extra.none { it.id == b.id } } + extra
    }

    private fun parsePack(o: org.json.JSONObject): ModelPack? = runCatching {
        val files = o.getJSONArray("files")
        ModelPack(
            id = o.getString("id"), label = o.optString("label", o.getString("id")), note = o.optString("note", ""),
            files = (0 until files.length()).map { i ->
                val x = files.getJSONObject(i)
                PackFile(PackFileRole.valueOf(x.getString("role").uppercase()), x.getString("name"), x.getString("url"), x.getString("sha256"), x.getLong("bytes"))
            },
            ctx = o.optInt("ctx", 8192), minRamGb = o.optInt("minRamGb", 6),
        )
    }.getOrNull()
}

val MODEL_PACKS: List<ModelPack> get() = ModelCatalog.packs

@Singleton
class ModelPackStore @Inject constructor(@ApplicationContext private val context: Context) {
    val dir: File get() = File(context.filesDir, "models").apply { mkdirs() }

    /** adb push 的落点：电脑上 `adb push x.gguf /sdcard/Android/data/<包名>/files/models/` */
    val importDir: File? get() = context.getExternalFilesDir("models")?.apply { mkdirs() }

    private val client = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS)
        .addInterceptor(com.hearth.core.network.EgressInterceptor()).build()
    private val _state = MutableStateFlow(PacksState())
    val state: StateFlow<PacksState> = _state.asStateFlow()

    private val allFiles: List<PackFile> get() = MODEL_PACKS.flatMap { it.files } + EMBED_FILE

    fun pathOf(f: PackFile): File = File(dir, f.name)

    /** 文件在且大小对得上即视为就绪（sha256 在下载 / 导入时已校验，启动时不重算 GB 级文件）。 */
    fun refresh() {
        _state.update { s -> s.copy(files = allFiles.associate { f -> f.name to PackFileState(f, isReady(f)) }) }
    }

    fun isReady(f: PackFile): Boolean {
        val p = pathOf(f)
        return p.isFile && p.length() == f.bytes && File(dir, f.name + ".ok").isFile
    }

    /** 下载一个包（含嵌入模型）里缺的文件。 */
    suspend fun download(pack: ModelPack): Result<Unit> = withContext(Dispatchers.IO) {
        val need = (pack.files + EMBED_FILE).filterNot(::isReady)
        val total = need.sumOf { it.bytes }
        val stat = android.os.StatFs(dir.path)
        if (stat.availableBytes < total + HEADROOM) {
            return@withContext Result.failure(HearthException("no_space", "存储空间不够：需要约 ${total / 1_000_000}MB", 0))
        }
        _state.update { it.copy(busy = pack.id, error = null) }
        // 下载是主人在设置页明确点的：临时放行模型站，结束后收回
        val hosts = need.mapNotNull { com.hearth.core.network.EgressGuard.hostOf(it.url) }.toSet()
        hosts.forEach(com.hearth.core.network.EgressGuard::allow)
        try {
            need.forEach { f -> fetch(f) }
            refresh()
            Result.success(Unit)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val err = e as? HearthException ?: HearthException("download_failed", e.message ?: "下载失败", 0)
            _state.update { it.copy(error = err.message) }
            Result.failure(err)
        } finally {
            hosts.forEach(com.hearth.core.network.EgressGuard::disallow)
            _state.update { it.copy(busy = null) }
            refresh()
        }
    }

    /** 从 adb push 的目录导入：逐个校验 sha256，通过的移进私有目录。返回导入成功的文件数。 */
    suspend fun importFromExternal(): Result<Int> = withContext(Dispatchers.IO) {
        val src = importDir ?: return@withContext Result.failure(HearthException("no_storage", "外部存储不可用", 0))
        _state.update { it.copy(busy = "import", error = null) }
        var n = 0
        val rejected = mutableListOf<String>()
        try {
            for (f in allFiles) {
                val from = File(src, f.name)
                if (!from.isFile || isReady(f)) continue
                if (from.length() != f.bytes || sha256(from) != f.sha256) {
                    rejected += f.name
                    continue
                }
                val to = pathOf(f)
                if (!from.renameTo(to)) {
                    from.inputStream().use { i -> FileOutputStream(to).use { o -> i.copyTo(o, 1 shl 20) } }
                    from.delete()
                }
                File(dir, f.name + ".ok").writeText(f.sha256)
                n++
            }
            if (rejected.isNotEmpty()) _state.update { it.copy(error = "校验不通过，已跳过：${rejected.joinToString()}") }
            Result.success(n)
        } finally {
            _state.update { it.copy(busy = null) }
            refresh()
        }
    }

    suspend fun remove(pack: ModelPack) = withContext(Dispatchers.IO) {
        pack.files.forEach { f ->
            pathOf(f).delete()
            File(dir, f.name + ".ok").delete()
            File(dir, f.name + ".part").delete()
        }
        refresh()
    }

    private fun fetch(f: PackFile) {
        val part = File(dir, f.name + ".part")
        var have = if (part.isFile) part.length() else 0L
        val req = Request.Builder().url(f.url).header("Range", "bytes=$have-").build()
        client.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw HearthException("download_failed", "下载 ${f.name} 失败（${res.code}）", res.code)
            val body = res.body ?: throw HearthException("download_failed", "下载 ${f.name} 失败：空响应", 0)
            val append = res.code == 206 && have > 0
            if (!append) have = 0
            var got = have
            var lastPublish = 0L
            body.byteStream().use { input ->
                FileOutputStream(part, append).use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        got += n
                        val now = System.currentTimeMillis()
                        if (now - lastPublish > 500) {
                            lastPublish = now
                            val p = (got.toFloat() / f.bytes).coerceIn(0f, 1f)
                            _state.update { s -> s.copy(files = s.files + (f.name to PackFileState(f, false, p))) }
                        }
                    }
                }
            }
        }
        if (part.length() != f.bytes || sha256(part) != f.sha256) {
            part.delete()
            throw HearthException("checksum_mismatch", "${f.name} 校验失败，已删除，请重新下载", 0)
        }
        if (!part.renameTo(pathOf(f))) throw HearthException("download_failed", "${f.name} 保存失败", 0)
        File(dir, f.name + ".ok").writeText(f.sha256)
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { i ->
            val buf = ByteArray(1 shl 20)
            while (true) {
                val n = i.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val HEADROOM = 500L * 1024 * 1024
    }
}
