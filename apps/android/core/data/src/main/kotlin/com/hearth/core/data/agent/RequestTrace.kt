package com.hearth.core.data.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.File
import com.hearth.core.network.AgentToolDef

/**
 * 调试包的请求留档（V3 0.8 / D8）：每次发给模型的请求写一行 JSON。
 * 只有 model、temperature、messages、工具名——不含地址和 Key（Key 在请求头里，这里拿不到）。
 * 单文件超过 2 MB 改名为 .1 重新写，只留一份旧的。
 */
object RequestTrace {
    const val MAX_BYTES = 2L * 1024 * 1024

    fun line(model: String, messages: List<JsonObject>, tools: List<AgentToolDef>?, zone: String? = null): String = buildJsonObject {
        put("at", java.time.Instant.now().toString())
        put("model", model)
        // cloud / device：privacy_check.py 只对发往云端的请求查完整手机号和门牌（D3）
        zone?.let { put("zone", it) }
        put("messages", JsonArray(messages))
        put("tools", JsonArray(tools.orEmpty().map { JsonPrimitive((it.function["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()) }))
    }.toString()

    @Synchronized
    fun append(dir: File, line: String) {
        val f = File(dir, "req.jsonl")
        if (f.length() > MAX_BYTES) f.renameTo(File(dir, "req.jsonl.1"))
        f.appendText(line + "\n")
    }
}
