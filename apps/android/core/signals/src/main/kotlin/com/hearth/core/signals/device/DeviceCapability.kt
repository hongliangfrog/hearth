package com.hearth.core.signals.device

import android.content.Context
import com.hearth.core.model.DeviceActionSpec
import com.hearth.core.model.DeviceCapabilitySpec
import com.hearth.core.model.ObservationInput
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * 手机能力（docs/STEWARD.md 第 4 节）：一项手机能提供给管家的“感官”和 / 或“双手”。
 *
 * 新增一种能力 = 写一个实现并用 Hilt @IntoSet 注册。服务端会按上报的清单自动生成工具，
 * 管家下一轮就能用；服务端代码和提示词都不用改。
 */
interface DeviceCapability {
    val id: String
    val title: String

    /** 给主人和管家看的说明：开了之后管家能做什么 */
    val description: String

    /** sense / tool / both */
    val kind: String

    /** 需要的系统权限（运行时权限）；为空表示不需要或走特殊授权（见 [specialPermission]） */
    val permissions: List<String> get() = emptyList()

    /** 特殊授权（使用情况访问、选择文件夹等）时，给设置页展示的说明；null 表示没有 */
    val specialPermission: String? get() = null

    /** 系统权限是否已具备 */
    fun permitted(context: Context): Boolean

    /** 提供给管家的动作 */
    val actions: List<DeviceActionSpec> get() = emptyList()

    /**
     * 采集新的观察（只在主人开启后调用）。实现自己记住上次采到哪里，只返回新的。
     * 默认没有感官。
     */
    suspend fun collect(context: Context): List<ObservationInput> = emptyList()

    /** 执行一个动作，返回给管家看的结果文字。失败抛异常，异常信息会交给管家。 */
    suspend fun execute(context: Context, action: String, args: Map<String, JsonElement>): String =
        throw IllegalArgumentException("「$title」不支持动作 $action")

    fun spec(context: Context): DeviceCapabilitySpec =
        DeviceCapabilitySpec(id = id, kind = kind, title = title, description = description, permitted = permitted(context), actions = actions)
}

// ---------------- 声明动作参数的小工具 ----------------

internal fun action(name: String, description: String, risk: String, vararg params: Param): DeviceActionSpec =
    DeviceActionSpec(
        name = name,
        description = description,
        risk = risk,
        params = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                params.forEach { p ->
                    putJsonObject(p.name) {
                        put("type", p.type)
                        put("description", p.description)
                    }
                }
            }
            putJsonArray("required") { params.filter { it.required }.forEach { add(JsonPrimitive(it.name)) } }
        },
    )

internal data class Param(val name: String, val type: String, val description: String, val required: Boolean = true)

internal fun Map<String, JsonElement>.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
internal fun Map<String, JsonElement>.int(key: String): Int? = this[key]?.jsonPrimitive?.intOrNull
