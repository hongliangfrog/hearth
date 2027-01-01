package com.hearth.core.data.offline

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 离线参数校验（docs/R05_PLAN.md W11.3，任务 21.1）。
 *
 * 分两层：
 *   一、手写的边界断言（必填、长度、枚举、类型、未知字段放过）；
 *   二、双端契约：读 contracts/tools/golden-args.json，与 mcp-server/test/golden-args.test.ts 同一批。
 *   Gradle 单测的工作目录是模块目录，仓库根要往上找；找不到（比如单独打包跑测试）就跳过而不是失败。
 */
class ToolSchemasTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun obj(raw: String): JsonObject = json.parseToJsonElement(raw) as JsonObject

    @Test
    fun 提醒的必填与长度() {
        assertNull(ToolSchemas.validate("reminder_create", obj("""{"title":"交物业费","due":"2026-10-01 09:00"}""")))
        assertNotNull(ToolSchemas.validate("reminder_create", obj("""{"due":"2026-10-01 09:00"}""")))
        assertNotNull(ToolSchemas.validate("reminder_create", obj("""{"title":"吃药"}""")))
        assertNotNull("标题不能为空", ToolSchemas.validate("reminder_create", obj("""{"title":"","due":"2026-10-01 09:00"}""")))
        assertNotNull("时间至少 8 个字符", ToolSchemas.validate("reminder_create", obj("""{"title":"吃药","due":"明天"}""")))
    }

    @Test
    fun 重复值只能是那五个() {
        assertNull(ToolSchemas.validate("reminder_create", obj("""{"title":"吃药","due":"2026-10-01 09:00","repeat":"yearly"}""")))
        assertNotNull(ToolSchemas.validate("reminder_create", obj("""{"title":"吃药","due":"2026-10-01 09:00","repeat":"每小时"}""")))
    }

    @Test
    fun 数字不能当文字收() {
        assertNotNull(ToolSchemas.validate("reminder_create", obj("""{"title":"吃药","due":20261001}""")))
        assertNotNull(ToolSchemas.validate("memory_save", obj("""{"content":"过敏","shared":"true"}""")))
    }

    @Test
    fun 未知字段放过因为服务端也是丢弃不报错() {
        assertNull(ToolSchemas.validate("reminder_create", obj("""{"title":"吃药","due":"2026-10-01 09:00","source":"offline"}""")))
    }

    @Test
    fun 事务标题最少两个字提醒只要一个字() {
        assertNotNull(ToolSchemas.validate("matter_create", obj("""{"title":"交"}""")))
        assertNull(ToolSchemas.validate("matter_create", obj("""{"title":"交研学费"}""")))
        assertNull(ToolSchemas.validate("reminder_create", obj("""{"title":"药","due":"2026-10-01 09:00"}""")))
    }

    @Test
    fun 步骤最多六项每项至少两个字() {
        assertNull(
            ToolSchemas.validate(
                "matter_create",
                obj("""{"title":"打疫苗","steps":["网上预约","准备疫苗本","出发前提醒"]}"""),
            ),
        )
        assertNotNull(ToolSchemas.validate("matter_create", obj("""{"title":"打疫苗","steps":["约"]}""")))
        assertNotNull(
            ToolSchemas.validate(
                "matter_create",
                obj("""{"title":"打疫苗","steps":["一一二","二二二","三三三","四四四","五五五","六六六","七七七"]}"""),
            ),
        )
    }

    @Test
    fun 认不出的工具离线时一律不做() {
        val reason = ToolSchemas.validate("send_email", obj("""{"to":"a@b.c"}"""))
        assertNotNull(reason)
        assertTrue(reason!!.contains("离线时做不了"))
    }

    @Test
    fun 长度边界与服务端一致() {
        // reminder_create 的 title：1~100
        val at100 = "字".repeat(100)
        assertNull(ToolSchemas.validate("reminder_create", obj("""{"title":"$at100","due":"2026-10-01 09:00"}""")))
        assertNotNull(ToolSchemas.validate("reminder_create", obj("""{"title":"${at100}多","due":"2026-10-01 09:00"}""")))
        // memory_save 的 content：2~500
        val at500 = "记".repeat(500)
        assertNull(ToolSchemas.validate("memory_save", obj("""{"content":"$at500"}""")))
        assertNotNull(ToolSchemas.validate("memory_save", obj("""{"content":"${at500}多"}""")))
    }

    // ---------------- 双端契约 ----------------

    private data class GoldenCase(val tool: String, val args: JsonObject, val valid: Boolean)

    private fun repoFile(relative: String): File? {
        var dir: File? = File("").absoluteFile
        repeat(8) {
            val d = dir ?: return null
            val candidate = File(d, relative)
            if (candidate.isFile) return candidate
            dir = d.parentFile
        }
        return null
    }

    private fun loadGolden(): List<GoldenCase> {
        val file = repoFile("contracts/tools/golden-args.json")
        // 单独跑某个模块、或从打包产物里跑时可能看不到仓库根：跳过，不误报
        assumeTrue("找不到 contracts/tools/golden-args.json，跳过双端契约测试", file != null)
        val raw = json.parseToJsonElement(file!!.readText()) as JsonArray
        return raw.map {
            val o = it as JsonObject
            GoldenCase(
                tool = o["tool"].text(),
                args = o["args"] as JsonObject,
                valid = (o["valid"] as? JsonPrimitive)?.booleanOrNull == true,
            )
        }
    }

    @Test
    fun 双端契约同一批样例结论一致() {
        val cases = loadGolden()
        assertTrue("样例表不能是空的", cases.isNotEmpty())
        for (c in cases) {
            val problem = ToolSchemas.validate(c.tool, c.args)
            assertEquals("${c.tool} ${c.args} 应该${if (c.valid) "通过" else "拒收"}", c.valid, problem == null)
        }
    }

    private fun JsonElement?.text(): String = (this as? JsonPrimitive)?.contentOrNull ?: ""

    /** tools.json 由 `pnpm contracts` 生成；没生成过就跳过，不硬失败（docs/R05_PLAN.md W13.7）。 */
    @Test
    fun 字段名与必填项和生成的契约一致() {
        val file = repoFile("contracts/tools/tools.json")
        assumeTrue("没有 contracts/tools/tools.json（需要跑 pnpm contracts），跳过", file != null)
        val root = json.parseToJsonElement(file!!.readText())
        val arr = (root as? JsonArray) ?: ((root as JsonObject)["tools"] as? JsonArray) ?: return
        for (item in arr.filterIsInstance<JsonObject>()) {
            val name = (item["name"] as? JsonPrimitive)?.contentOrNull ?: continue
            val schema = ToolSchemas.all[name] ?: continue
            val props = ((item["inputSchema"] ?: item["parameters"]) as? JsonObject)?.get("properties") as? JsonObject ?: continue
            val required = (((item["inputSchema"] ?: item["parameters"]) as? JsonObject)?.get("required") as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()
            // 字段名必须一一对上（多的少的都算改错）
            assertEquals("$name 的字段名与生成契约不一致", props.keys.sorted(), schema.fields.keys.sorted())
            for ((field, rule) in schema.fields) {
                assertEquals("$name 的「$field」必选性不一致", field in required, !rule.isOptional)
            }
        }
    }
}
