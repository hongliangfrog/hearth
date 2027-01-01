package com.hearth.core.data.brain

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** 一个技能 = 一个目录里的 SKILL.md（开放格式：YAML 头里有 name 和 description，正文是做法）。 */
data class Skill(val name: String, val description: String, val body: String, val builtin: Boolean, val version: Int = 1)

object SkillParser {
    fun parse(md: String, builtin: Boolean): Skill? {
        val text = md.removePrefix("\uFEFF").trimStart()
        if (!text.startsWith("---")) return null
        val end = text.indexOf("\n---", 3)
        if (end < 0) return null
        val head = text.substring(3, end).lines().mapNotNull { l ->
            val i = l.indexOf(':')
            if (i <= 0) null else l.substring(0, i).trim() to l.substring(i + 1).trim().trim('"')
        }.toMap()
        val name = head["name"]?.takeIf { it.matches(Regex("[a-z0-9][a-z0-9\\-_]{1,48}")) } ?: return null
        val desc = head["description"]?.takeIf { it.isNotBlank() } ?: return null
        return Skill(name, desc, text.substring(end + 4).trim(), builtin, head["version"]?.toIntOrNull() ?: 1)
    }

    /** 按问题关键词给技能打分；描述里的词出现在问题里就加分。 */
    fun score(skill: Skill, query: String): Int {
        val terms = skill.description.split(Regex("[，。、；,.\\s/]+")).filter { it.length >= 2 }
        return terms.count { query.contains(it) }
    }
}

/**
 * 技能库（ODA M2-5）。启动时只载入名称与描述（省上下文）；命中再 skill_load 取全文。
 * 内置技能在 assets/skills；你批准入库的在 filesDir/skills（可回滚：每次安装留旧版本）。
 */
@Singleton
class SkillStore @Inject constructor(@ApplicationContext private val context: Context) {
    private val userDir get() = File(context.filesDir, "skills").apply { mkdirs() }

    @Volatile private var cache: List<Skill>? = null

    fun all(): List<Skill> = cache ?: load().also { cache = it }

    private fun load(): List<Skill> {
        val out = linkedMapOf<String, Skill>()
        runCatching {
            context.assets.list("skills")?.forEach { dir ->
                runCatching { context.assets.open("skills/$dir/SKILL.md").bufferedReader().readText() }.getOrNull()
                    ?.let { SkillParser.parse(it, builtin = true) }?.let { out[it.name] = it }
            }
        }
        userDir.listFiles()?.forEach { d ->
            val f = File(d, "SKILL.md")
            if (f.isFile) SkillParser.parse(f.readText(), builtin = false)?.let { out[it.name] = it }
        }
        return out.values.toList()
    }

    /** 提示词模板（assets/prompts/<name>.txt）。电脑端调试脚本读同一份文件，所以两端提示词不会不一致。 */
    fun prompt(name: String): String = runCatching { context.assets.open("prompts/$name.txt").bufferedReader().readText().trimEnd() }.getOrDefault("")

    fun get(name: String): Skill? = all().firstOrNull { it.name == name }

    /** 与问题相关的技能（最多 k 个），提示词里只放它们的名称和一句描述。 */
    fun relevant(query: String, k: Int = 2): List<Skill> =
        all().map { it to SkillParser.score(it, query) }.filter { it.second > 0 }.sortedByDescending { it.second }.take(k).map { it.first }

    /** 安装或更新（主人批准后才调用）。旧版本备份为 SKILL.md.v<N>，便于回滚。 */
    fun install(md: String): Result<Skill> {
        val s = SkillParser.parse(md, builtin = false) ?: return Result.failure(IllegalArgumentException("技能格式不对：需要 name 和 description"))
        val d = File(userDir, s.name).apply { mkdirs() }
        val f = File(d, "SKILL.md")
        if (f.isFile) f.copyTo(File(d, "SKILL.md.v${SkillParser.parse(f.readText(), false)?.version ?: 0}"), overwrite = true)
        f.writeText(md)
        cache = null
        return Result.success(s)
    }

    fun rollback(name: String): Boolean {
        val d = File(userDir, name)
        val last = d.listFiles { x -> x.name.startsWith("SKILL.md.v") }?.maxByOrNull { it.lastModified() } ?: return false
        last.copyTo(File(d, "SKILL.md"), overwrite = true)
        cache = null
        return true
    }
}
