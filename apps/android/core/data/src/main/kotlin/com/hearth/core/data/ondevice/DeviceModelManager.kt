package com.hearth.core.data.ondevice

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.hearth.core.model.HearthException
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 端侧模型资产管理（docs/shengji/UPGRADE_REQUIREMENTS.md D-2）：
 * 下载（断点续传）、SHA-256 校验、存储空间检查、删除。模型不打包进 APK。
 *
 * 档位按机型内存自动建议：≥12GB → 4B；≥8GB → 1.7B；其余 → 0.6B。
 * 下载应从设置页发起，且默认仅限 Wi-Fi（由调用方的 WorkManager 约束保证）。
 */
@Serializable
data class DeviceModelInfo(
    val id: String,
    val label: String,
    /** 模型文件的下载地址 */
    val url: String,
    /** SHA-256；发布清单确认前为空，为空的模型禁止下载 */
    val sha256: String,
    /** 大约占用（字节），用于下载前的空间检查 */
    val bytes: Long,
    /** 建议的最低运行内存（GB） */
    val minRamGb: Int,
    val ctxTokens: Int,
)

/**
 * 首批目录。地址与校验和由 D-0 选型实测后发布（见 docs/shengji/D0_ONDEVICE_BENCHMARK.md）；
 * sha256 为空表示该档位尚未发布，下载会被拒绝——宁可不可用，不装来路不明的权重。
 * 目标机型：荣耀 Magic 6（16GB，骁龙 8 Gen 3）——按档位应能跑 4B。
 */
val DEVICE_MODEL_CATALOG = listOf(
    DeviceModelInfo(
        id = "qwen3-4b-q4",
        label = "Qwen3 4B（INT4，约 2.5GB，Magic 6 档）",
        url = "https://modelscope.cn/models/hearth/ondevice/resolve/master/qwen3-4b-q4.mnn",
        sha256 = "",
        bytes = 2_500_000_000L,
        minRamGb = 12,
        ctxTokens = 16384,
    ),
    DeviceModelInfo(
        id = "qwen3-1.7b-q4",
        label = "Qwen3 1.7B（INT4，约 1.2GB）",
        url = "https://modelscope.cn/models/hearth/ondevice/resolve/master/qwen3-1.7b-q4.mnn",
        sha256 = "",
        bytes = 1_200_000_000L,
        minRamGb = 8,
        ctxTokens = 8192,
    ),
    DeviceModelInfo(
        id = "qwen3-0.6b-q4",
        label = "Qwen3 0.6B（INT4，约 0.5GB，轻任务）",
        url = "https://modelscope.cn/models/hearth/ondevice/resolve/master/qwen3-0.6b-q4.mnn",
        sha256 = "",
        bytes = 500_000_000L,
        minRamGb = 6,
        ctxTokens = 4096,
    ),
)

data class InstalledModel(val info: DeviceModelInfo, val file: File)

@Singleton
class DeviceModelManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val store: DataStore<Preferences>,
    private val json: Json,
) {
    private val dir: File get() = File(context.filesDir, "ondevice").apply { mkdirs() }
    private val client = OkHttpClient.Builder().build()

    /** 已安装模型的状态流（设置页展示用）。 */
    val installed: Flow<InstalledModel?> = store.data.map { p ->
        readInstalled(p[INSTALLED])
    }

    /** 当前已安装模型文件；端侧推理就绪判断的第一步。 */
    suspend fun installedFile(): File? = readInstalled(store.data.first()[INSTALLED])?.file

    /** 按机型运行内存推荐档位。 */
    fun recommend(totalRamBytes: Long): DeviceModelInfo? {
        val gb = totalRamBytes / (1024L * 1024L * 1024L)
        return DEVICE_MODEL_CATALOG.lastOrNull { gb >= it.minRamGb }
    }

    /**
     * 下载并校验模型（阻塞 IO，调用方应放在 IO 线程 + WorkManager）。
     * 断点续传：下载中断后重试时用 Range 请求接着写同一个 .part 文件。
     */
    suspend fun download(info: DeviceModelInfo, onProgress: (Float) -> Unit = {}): Result<File> =
        withContext(Dispatchers.IO) {
            if (info.sha256.isBlank())
                return@withContext Result.failure(
                    HearthException("not_published", "该模型尚未发布校验和，暂不能下载", 0),
                )
            val stat = android.os.StatFs(dir.path)
            if (stat.availableBytes < info.bytes + SPACE_HEADROOM)
                return@withContext Result.failure(
                    HearthException("no_space", "存储空间不够：需要约 ${info.bytes / 1_000_000}MB", 0),
                )
            try {
                val partial = File(dir, fileName(info) + ".part")
                var downloaded = if (partial.isFile) partial.length() else 0L
                val request = Request.Builder()
                    .url(info.url)
                    .header("Range", "bytes=$downloaded-")
                    .build()
                client.newCall(request).execute().use { res ->
                    if (!res.isSuccessful)
                        throw HearthException("download_failed", "模型下载失败（${res.code}）", res.code)
                    val body = res.body ?: throw HearthException("download_failed", "模型下载失败：空响应", 0)
                    val append = res.code == 206 && downloaded > 0
                    if (!append) downloaded = 0
                    var total = downloaded
                    body.byteStream().use { input ->
                        java.io.FileOutputStream(partial, append).use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n == -1) break
                                out.write(buf, 0, n)
                                total += n
                                onProgress((total.toFloat() / info.bytes).coerceIn(0f, 1f))
                            }
                            out.flush()
                        }
                    }
                }
                // 校验和不对就删掉重来：宁可不可用，不装损坏的权重
                val hex = MessageDigest.getInstance("SHA-256").digest(partial.readBytes())
                    .joinToString("") { "%02x".format(it) }
                if (hex != info.sha256) {
                    partial.delete()
                    return@withContext Result.failure(
                        HearthException("checksum_mismatch", "模型文件校验失败，已删除，请重新下载", 0),
                    )
                }
                val final = File(dir, fileName(info))
                if (!partial.renameTo(final))
                    return@withContext Result.failure(HearthException("download_failed", "模型保存失败", 0))
                store.edit { it[INSTALLED] = json.encodeToString(DeviceModelInfo.serializer(), info) }
                Result.success(final)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e as? HearthException ?: HearthException("download_failed", e.message ?: "模型下载失败", 0))
            }
        }

    /** 删除已下载的模型。 */
    suspend fun remove() {
        dir.listFiles()?.forEach { f -> f.delete() }
        store.edit { it.remove(INSTALLED) }
    }

    private fun readInstalled(raw: String?): InstalledModel? =
        raw?.let {
            runCatching { json.decodeFromString(DeviceModelInfo.serializer(), it) }.getOrNull()
        }?.let { info -> File(dir, fileName(info)).takeIf(File::isFile)?.let { f -> InstalledModel(info, f) } }

    private fun fileName(info: DeviceModelInfo) = "${info.id}.model"

    private companion object {
        /** 下载之外再留 500MB，避免系统空间告急 */
        const val SPACE_HEADROOM = 500L * 1024 * 1024
        val INSTALLED = stringPreferencesKey("ondevice_installed")
    }
}
