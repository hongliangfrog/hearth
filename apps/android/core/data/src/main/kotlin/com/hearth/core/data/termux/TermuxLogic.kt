package com.hearth.core.data.termux

/*
 * Termux / Phone_Core 的判断逻辑（docs/R05_PLAN.md W11.2，任务 15）。
 *
 * 这里全是纯函数：包信息、状态 JSON、下载地址都从外面喂进来，方便在 JVM 单测里跑（铁律 R8）。
 * 真正查 PackageManager、发 Intent、轮 /healthz 的在 TermuxManager。
 *
 * 一条硬规矩：Play 商店的 Termux 早就停更了，装不上也配不好 Phone_Core。
 * 检测到 Play 版只提示改装 F-Droid 版，**不替他执行安装**（需求 15.4，也符合第 11 章「装东西要主人点头」）。
 */

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/** Termux 是哪来的。 */
enum class TermuxSource { Fdroid, Play, Unknown }

data class TermuxInstall(
    val installed: Boolean,
    val source: TermuxSource = TermuxSource.Unknown,
    /** installer 直接命中商店包名时为 true；只靠签名指纹推断时为 false（存疑，界面要说明） */
    val certain: Boolean = false,
    /** 可以直接读到的版本名，读不到为 null */
    val versionName: String? = null,
) {
    /** Play 版：要提醒换 F-Droid，且绝不能给主人跑安装命令。 */
    val needsFdroid: Boolean get() = installed && source == TermuxSource.Play
}

object TermuxDetect {
    const val PACKAGE = "com.termux"
    private const val PLAY_INSTALLER = "com.android.vending"
    private const val FDROID_INSTALLER = "org.fdroid.fdroid"

    /**
     * @param installed PackageManager 里有没有这个包
     * @param installerPackage 是谁装的（getInstallerPackage），可能是 null（侧载）
     * @param signatureSha256 签名摘要，installer 认不出来时用它兜底
     * @param fdroidSignatures 已核对过的 F-Droid 版签名指纹表。**默认空表**：
     *   没在真机上核对过就不写死猜测值，宁可判成 Unknown 让主人自己确认。
     */
    fun classify(
        installed: Boolean,
        installerPackage: String? = null,
        signatureSha256: String? = null,
        fdroidSignatures: Set<String> = emptySet(),
        versionName: String? = null,
    ): TermuxInstall {
        if (!installed) return TermuxInstall(installed = false)
        return when (installerPackage?.trim()) {
            PLAY_INSTALLER -> TermuxInstall(true, TermuxSource.Play, certain = true, versionName = versionName)
            FDROID_INSTALLER -> TermuxInstall(true, TermuxSource.Fdroid, certain = true, versionName = versionName)
            // 侧载 / 系统预装 / 说不清：能对上已知指纹才算 F-Droid 版
            else -> {
                val matched = !signatureSha256.isNullOrBlank() && fdroidSignatures.any { it.equals(signatureSha256, ignoreCase = true) }
                if (matched) {
                    TermuxInstall(true, TermuxSource.Fdroid, certain = false, versionName = versionName)
                } else {
                    TermuxInstall(true, TermuxSource.Unknown, versionName = versionName)
                }
            }
        }
    }
}

/** Phone_Core 的运行状态，字段与 `scripts/phone/hearth-phone status` 输出的 JSON 一字不差（W12.2）。 */
data class PhoneCoreStatus(
    val running: Boolean = false,
    val pid: Int? = null,
    val uptimeSec: Long = 0,
    val port: Int = 8700,
    val version: String = "",
) {
    /** 界面用的一句话：没跑起来就告诉主人去哪儿开。 */
    val summary: String
        get() = if (running) "手机上的 Hearth 正在运行（端口 $port，已跑 ${uptimeText}）" else "手机上的 Hearth 没有运行"

    private val uptimeText: String
        get() {
            val h = uptimeSec / 3600
            val m = (uptimeSec % 3600) / 60
            return when {
                h > 0 -> "${h}小时${m}分"
                m > 0 -> "${m}分"
                else -> "${uptimeSec}秒"
            }
        }
}

object HealthProbe {
    /**
     * 解析 `hearth-phone status` 的 JSON。
     * 认不出来就返回 null（界面显示「读不到状态」），绝不猜成「在运行」——
     * 因为下一步可能要按这个结论去排闹钟、切端点。
     */
    fun parse(raw: String?, json: Json = Json { ignoreUnknownKeys = true }): PhoneCoreStatus? {
        val obj = raw?.trim()?.takeIf { it.isNotEmpty() }?.let {
            runCatching { json.parseToJsonElement(it) as? JsonObject }.getOrNull()
        } ?: return null
        val running = obj["running"]?.jsonPrimitive?.contentOrNullBool() ?: return null
        return PhoneCoreStatus(
            running = running,
            pid = obj["pid"]?.jsonPrimitive?.intOrNull,
            uptimeSec = obj["uptimeSec"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L,
            port = obj["port"]?.jsonPrimitive?.intOrNull ?: 8700,
            version = obj["version"]?.jsonPrimitive?.content ?: "",
        )
    }

    private fun kotlinx.serialization.json.JsonPrimitive?.contentOrNullBool(): Boolean? =
        this?.takeIf { !it.isString }?.let { p ->
            when (p.content.lowercase()) {
                "true", "1" -> true
                "false", "0" -> false
                else -> null
            }
        }
}

/**
 * 配对地址。两种写法都收（docs/R05_PLAN.md W12.2）：
 *   `hearth://pair?host=127.0.0.1&port=8700&token=xxx`——scripts/phone/phone-install.sh 打的就是这个
 *   `hearth://pair?url=http://127.0.0.1:8700&token=xxx`——`hearthd token issue-device --url` 打的
 * 只认这两种，不拆不猜。令牌只在这一层过手，存进 EndpointStore 就只剩 Keystore 密文。
 */
data class PairSpec(val host: String, val port: Int, val token: String) {
    val baseUrl: String get() = "http://$host:$port"
}

object PairLink {
    private const val PREFIX = "hearth://pair"
    /** 默认回环地址与端口，与 scripts/phone/hearth-phone 里写死的那个一致（W12.2） */
    private const val DEFAULT_HOST = "127.0.0.1"
    private const val DEFAULT_PORT = 8700

    /**
     * 手工拆 query，不用 android.net.Uri：这一层要在 JVM 单测里跑（铁律 R8），
     * 而且 `hearth://pair?...` 的 authority 就是固定的 "pair"，拿 Uri 拆反而容易误读。
     */
    fun parse(raw: String?): PairSpec? {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val head = text.substringBefore('#').substringBefore('?')
        if (head.trimEnd('/') != PREFIX) return null
        val query = text.substringAfter('?', "").substringBefore('#')
        if (query.isBlank()) return null
        val params = query.split('&').mapNotNull { kv ->
            val k = kv.substringBefore('=').trim()
            val v = kv.substringAfter('=', "").trim().let { java.net.URLDecoder.decode(it, "UTF-8") }
            if (k.isEmpty()) null else k to v
        }.toMap()

        val token = params["token"].orEmpty()
        if (token.isEmpty()) return null

        // url= 只当 host/port 的来源；写了却拆不动就整条退 null。
        // 不能默默回落到 127.0.0.1 —— 把家里（或 Tailscale）的地址当成手机本机，是最难查的一种错。
        val urlSpec = params["url"]?.let { splitHttpUrl(it) ?: return null }
        val host = params["host"]?.takeIf { it.isNotBlank() && !it.contains('/') }
            ?: urlSpec?.first
            ?: DEFAULT_HOST
        // 端口必须落在 1024–65535（非 root 的 Termux 绑不了低位端口）
        val port = params["port"]?.toIntOrNull() ?: urlSpec?.second ?: DEFAULT_PORT
        if (port !in 1024..65535) return null
        return PairSpec(host = host, port = port, token = token)
    }

    /**
     * 只接 `http://host:port`。https 与其他形态一律返回 null：
     * `PairSpec.baseUrl` 只能拼 http://，把 https 强行存下来等于存了一个连不上的地址，
     * 不如让主人看到「认不出来」并把地址改对。
     */
    private fun splitHttpUrl(raw: String): Pair<String, Int>? {
        val text = raw.trim()
        if (!text.startsWith("http://")) return null
        val authority = text.removePrefix("http://").substringBefore('/')
        if (!authority.contains(':')) return null
        val host = authority.substringBefore(':')
        val port = authority.substringAfter(':').toIntOrNull() ?: return null
        if (host.isBlank() || host.contains('/')) return null
        return host to port
    }
}

/**
 * 安装与配对的命令文案（只在 F-Droid 版、且主人自己点「我来装」时才显示给主人看，App 不代跑）。
 *
 * @param releaseUrl 打包好的 hearth-phone tar.gz 地址
 * @param pairLink hearth://pair?... 回调，主人在 Termux 里跑完脚本会打印出来
 */
object InstallCommand {
    fun build(releaseUrl: String, pairLink: String): String = buildString {
        append("pkg install -y curl\n")
        append("curl -fLO \"").append(releaseUrl).append("\"\n")
        append("tar xzf hearth-phone-*.tar.gz && cd hearth-phone && sh scripts/phone/phone-install.sh\n")
        append("hearth-phone start\n")
        append("\n把这段配对地址发回 App：").append(pairLink)
    }

    /** Play 版的提示文案：不代安装，只说清楚为什么要换。 */
    const val PLAY_WARNING = "手机上的 Termux 是从应用商店装的，那个版本已经停更了，装不上手机上的 Hearth。" +
        "请到 F-Droid 装 Termux，原来的数据不会丢。要不要现在去？"

    /** 没装 Termux 时的提示。 */
    const val NOT_INSTALLED = "还没有装 Termux。手机上的 Hearth 需要它来跑，装的是 F-Droid 版。"

    /** allow-external-apps 没打开时的提示（RUN_COMMAND 会被 Termux 拒掉）。 */
    const val ALLOW_EXTERNAL = "Termux 还没有允许外部程序发命令。在 Termux 里执行：\n" +
        "mkdir -p ~/.termux && echo \"allow-external-apps=true\" > ~/.termux/termux.properties\n" +
        "然后完全退出 Termux 再打开。"
}
