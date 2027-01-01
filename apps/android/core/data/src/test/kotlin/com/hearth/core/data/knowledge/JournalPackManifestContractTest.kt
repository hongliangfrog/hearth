package com.hearth.core.data.knowledge

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 契约 I3/X2（手机一端）：ai_app/contracts/system/i3/examples 是工作区 contracts/i3 的副本。
 * 新版清单（hearth.pack/1）逐项校验；旧版（现有 journal-pack-v2）照旧能导入。
 * 发布端：ai_faminy_llm tests/unit/test_pack_manifest.py（publish_journal_pack.build 的产物过同一套检查）。
 */
class JournalPackManifestContractTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val embedder = "bge-small-zh-v1.5-f16.gguf"

    private fun repoFile(relative: String): File? {
        var dir: File? = File("").absoluteFile
        repeat(8) {
            val d = dir ?: return null
            File(d, relative).takeIf { it.isFile }?.let { return it }
            dir = d.parentFile
        }
        return null
    }

    private fun manifest(name: String): JournalPackManifest {
        val f = repoFile("contracts/system/i3/examples/$name")
        assumeTrue("找不到契约副本 $name，跳过", f != null)
        return json.decodeFromString(JournalPackManifest.serializer(), f!!.readText())
    }

    /** 按清单里的字节数造文件，再把 sha256 改成真实值（示例里的 sha256 是占位） */
    private fun withRealFiles(m: JournalPackManifest): Pair<JournalPackManifest, Map<String, ByteArray>> {
        val files = m.files.associate { it.name to ByteArray(minOf(it.bytes, 4096).toInt()) { i -> (i % 251).toByte() } }
        return m.copy(files = m.files.map { f -> f.copy(bytes = files.getValue(f.name).size.toLong(), sha256 = JournalPackCheck.sha256(files.getValue(f.name))) }) to files
    }

    @Test
    fun `新版日记包：关卡通过、文件校验对得上就能导入`() {
        val (m, files) = withRealFiles(manifest("valid-pack--journal.json"))
        assertEquals("hearth.pack/1", m.schema)
        assertNull(JournalPackCheck.check(m, files, embedder, 512))
    }

    @Test
    fun `旧版清单（journal-pack-v2）照旧导入，不校验 sha256`() {
        val m = manifest("valid-legacy-journal--v2.json")
        assertNull(m.schema)
        assertNull(JournalPackCheck.check(m, emptyMap(), embedder, 512))
    }

    @Test
    fun `文件被改过、缺文件、关卡没过、版本太新、不是日记包、嵌入模型不同都拒绝`() {
        val (m, files) = withRealFiles(manifest("valid-pack--journal.json"))
        val tampered = files.mapValues { (k, v) -> if (k == "vectors.f32") v.copyOf().also { it[0] = 9 } else v }
        assertEquals("journal_pack_corrupt", JournalPackCheck.check(m, tampered, embedder, 512)?.code)
        assertEquals("journal_pack_corrupt", JournalPackCheck.check(m, files - "chunks.jsonl", embedder, 512)?.code)
        assertEquals("journal_pack_gate", JournalPackCheck.check(m.copy(gate = PackGate("failed", "regression")), files, embedder, 512)?.code)
        assertEquals("journal_pack_gate", JournalPackCheck.check(m.copy(gate = PackGate("experimental")), files, embedder, 512)?.code)
        assertEquals("journal_pack_version", JournalPackCheck.check(m.copy(schema = "hearth.pack/2"), files, embedder, 512)?.code)
        assertEquals("journal_pack_version", JournalPackCheck.check(m.copy(kind = "gguf-model"), files, embedder, 512)?.code)
        assertEquals("journal_pack_embedder", JournalPackCheck.check(m, files, "other.gguf", 512)?.code)
    }

    @Test
    fun `模型包示例能解析（kind 不同，导入日记包时被拒）`() {
        val m = manifest("valid-pack--gguf-model.json")
        assertEquals("gguf-model", m.kind)
        assertEquals("journal_pack_version", JournalPackCheck.check(m, emptyMap(), embedder, 512)?.code)
    }
}
