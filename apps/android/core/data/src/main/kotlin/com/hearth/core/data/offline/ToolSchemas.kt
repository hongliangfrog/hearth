package com.hearth.core.data.offline

/*
 * 离线可执行工具的参数校验（docs/R05_PLAN.md W11.3，任务 21.1）。
 *
 * 断网时手机上的 Hearth 也要能把主人说的「提醒我……」「记住……」落地，
 * 但建出来的东西必须和联网时服务端校验过的**完全同一套规矩**，
 * 否则离线攒的一批回放过去会整片报错。所以这里手写三个工具的最小 schema，
 * 字段名、必选/可选、长度范围逐条对照 packages/mcp-server/src/tools 目录里的 zod 定义。
 * （写注释时留意：Kotlin 的块注释可以嵌套，注释里出现“斜杠加星号”会把注释再开一层，
 * 导致收尾的那个注释结束符只关掉内层，外层一直开到文件结尾。）
 *
 * 一致的边界（Property 8）：
 *   一、未知字段不报错 —— 服务端的 zod 默认不是 strict，多余键会被丢掉，这里同样放过；
 *   二、只校验 schema 层（类型 / 必填 / 长度 / 枚举），格式与语义（比如时间到底能不能解析）
 *       留给服务端，避免离线端比在线端更严而误拒。
 * 契约测试见 ToolSchemasContractTest：缺 contracts/tools/tools.json 时跳过，不硬失败。
 */

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** 一个参数位的规矩。 */
sealed interface FieldRule {
    /** 字符串：长度按字符数算（与服务端 zod 的 min/max 一致，中文一字算一） */
    data class Text(val min: Int, val max: Int, val optional: Boolean = false) : FieldRule

    /** 枚举：值必须逐字对上 */
    data class OneOf(val values: List<String>, val optional: Boolean = false) : FieldRule

    /** 布尔 */
    data class Flag(val optional: Boolean = true) : FieldRule

    /** 字符串数组：每项长度 + 最多几项 */
    data class TextList(val itemMin: Int, val itemMax: Int, val maxItems: Int, val optional: Boolean = true) : FieldRule

    val isOptional: Boolean
        get() = when (this) {
            is Text -> this.optional
            is OneOf -> this.optional
            is Flag -> this.optional
            is TextList -> this.optional
        }

    /** 出错时给主人看的一句话（不含字段名以外的技术术语）。 */
    fun describe(): String = when (this) {
        is Text -> "${min}~${max} 个字"
        is OneOf -> "只能是 ${values.joinToString("、")}"
        is Flag -> " true 或 false"
        is TextList -> "每项 ${itemMin}~${itemMax} 个字，最多 ${maxItems} 项"
    }
}

data class ToolSchema(val name: String, val fields: Map<String, FieldRule>) {
    /** 校验一批参数；返回 null = 合法，否则返回第一条问题的完整说法。 */
    fun validate(args: JsonObject): String? {
        for ((field, rule) in fields) {
            val value = args[field]
            if (value == null || value is JsonNull) {
                if (!rule.isOptional) return "$name 少了「$field」（${rule.describe()}）"
                continue
            }
            val problem = check(rule, value)
            if (problem != null) return "$name 的「$field」不对：$problem"
        }
        return null
    }

    // 用块体而不是表达式体：下面好几个分支要在 when 里直接 return，
    // 表达式体（`= when(...)`）里写 return 会被编译器拒掉。
    private fun check(rule: FieldRule, value: JsonElement): String? {
        return when (rule) {
            // 只认 JSON 字符串：数字 123 不能当文字收（服务端 zod 会拒，离线端也必须拒，否则两边结论不一致）
            is FieldRule.Text -> {
                val text = value.asText() ?: return "应是文字"
                when {
                    text.length < rule.min -> "太短（${rule.describe()}）"
                    text.length > rule.max -> "太长（${rule.describe()}）"
                    else -> null
                }
            }

            is FieldRule.OneOf -> {
                val text = value.asText() ?: return "应是文字"
                if (text !in rule.values) "应是 ${rule.values.joinToString("、")} 里的那个" else null
            }

            is FieldRule.Flag -> {
                // 必须是真的 JSON 布尔。字符串 "true" 不算：服务端 zod 会拒它，而 kotlinx 的
                // booleanOrNull 对内容恰好是 "true"/"false" 的字符串会返回非 null，
                // 不先看 isString 就会出现「离线收了、联网被拒」的两端不一致。
                val p = value as? JsonPrimitive
                if (p == null || p.isString || p.booleanOrNull == null) "应是 true 或 false" else null
            }

            is FieldRule.TextList -> {
                val arr = value as? JsonArray ?: return "应是一串文字"
                if (arr.size > rule.maxItems) return "最多 ${rule.maxItems} 项"
                arr.forEach { item ->
                    val text = item.asText() ?: return "每一项都应是文字"
                    if (text.length < rule.itemMin || text.length > rule.itemMax) {
                        return "每项 ${rule.itemMin}~${rule.itemMax} 个字"
                    }
                }
                null
            }
        }
    }

    /** JSON 字符串才取值，数字/布尔/数组都算「应是文字」。（isString 是 JsonPrimitive 的成员，不用 import）*/
    private fun JsonElement?.asText(): String? =
        (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
}

object ToolSchemas {
    /** 与服务端 reminder_create 的 input 逐字段对照（tools/reminder.ts）。 */
    val reminderCreate = ToolSchema(
        "reminder_create",
        linkedMapOf(
            "title" to FieldRule.Text(min = 1, max = 100),
            "due" to FieldRule.Text(min = 8, max = 40),
            "repeat" to FieldRule.OneOf(listOf("none", "daily", "weekly", "monthly", "yearly"), optional = true),
            "note" to FieldRule.Text(min = 0, max = 500, optional = true),
        ),
    )

    /** 与 tools/memory.ts 的 memory_save 对照。 */
    val memorySave = ToolSchema(
        "memory_save",
        linkedMapOf(
            "content" to FieldRule.Text(min = 2, max = 500),
            "tags" to FieldRule.TextList(itemMin = 0, itemMax = 20, maxItems = 5, optional = true),
            "shared" to FieldRule.Flag(optional = true),
        ),
    )

    /** 与 tools/butler.ts 的 matter_create 对照。title 最短 2 个字，和提醒不一样，别抄错。 */
    val matterCreate = ToolSchema(
        "matter_create",
        linkedMapOf(
            "title" to FieldRule.Text(min = 2, max = 60),
            "detail" to FieldRule.Text(min = 0, max = 300, optional = true),
            "due" to FieldRule.Text(min = 8, max = 40, optional = true),
            "goal" to FieldRule.Text(min = 0, max = 80, optional = true),
            "steps" to FieldRule.TextList(itemMin = 2, itemMax = 40, maxItems = 6, optional = true),
        ),
    )

    val all: Map<String, ToolSchema> = listOf(reminderCreate, memorySave, matterCreate).associateBy { it.name }

    /** 工具名不在这三个里：离线端不能自己编一个工具去做。 */
    fun validate(tool: String, args: JsonObject): String? {
        val schema = all[tool] ?: return "离线时做不了「$tool」，这个要等连上家里的 Hearth"
        return schema.validate(args)
    }

    fun validateJson(tool: String, argsJson: String, json: Json = Json { ignoreUnknownKeys = true }): String? {
        val element = runCatching { json.parseToJsonElement(argsJson) }.getOrNull()
        val obj = element as? JsonObject ?: return "$tool 的参数不是键值对"
        return validate(tool, obj)
    }
}
