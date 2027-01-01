package com.hearth.core.data.team

import android.content.Context
import com.hearth.core.data.agent.LocalChatStore
import com.hearth.core.data.agent.MsgKind
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/*
 * 智能体团队（docs/AGENT_TEAM_DESIGN.md）：每位智能体一份定义 assets/agents/<id>/AGENT.md，
 * 头部是名字、分管、性格、工具清单、主动规则；正文是给模型看的做事方式。
 * 工具清单由程序执行（LocalAgent 里不在清单的工具一律拒绝），资料卡上的「能做什么」也由它生成。
 */

/** 资料卡上的一条主动规则：做什么 | 什么时候、上限。 */
data class ProactiveSpec(val label: String, val cap: String)

data class AgentDef(
    val id: String,
    val name: String,
    /** 头像上的一个字 */
    val avatar: String,
    /** 0xAARRGGBB */
    val color: Long,
    val order: Int,
    val duty: String,
    val persona: String,
    /** 云端模型覆盖（AGENT.md 的 model）；空则用设置里选的。出厂九位都不写（2026-11-01 主人定了只用按量付费的 qwen3.8-flash） */
    val model: String?,
    val tools: List<String>,
    val skills: List<String>,
    val keywords: List<String>,
    val proactive: List<ProactiveSpec>,
    val onDuty: Boolean,
    /** 没上岗的原因（资料卡如实写） */
    val offReason: String?,
    /** 私聊里的第一条自我介绍 */
    val intro: String,
    /** 给模型看的做事方式 */
    val body: String,
    /** 卡通头像的名字（scripts/design/portraits.json；手机上是 drawable/agent_portrait_<名字>）；没有就用 icon */
    val portrait: String? = null,
    /** 头像图标（Material Icons Round 的名字，如 room_service）：没有卡通头像时用；也认不出就退回头像上的字 */
    val icon: String? = null,
    /** 头像渐变右下角的深色（0xAARRGGBB）；空则由 color 压暗 */
    val color2: Long? = null,
    /** 资料卡上的性格标签（3 个左右） */
    val traits: List<String> = emptyList(),
    /** 说话方式：拼进系统提示，资料卡上也写出来 */
    val voice: String = "",
    /** 资料卡上「说话像这样」的示例（只给人看，不进系统提示，免得模型照抄里面的数） */
    val sample: String = "",
    /** 会话里还没说过话时，介绍下面的「可以这样说」：点了填进输入框，不直接发（「…」结尾的是半句，留给主人接着写） */
    val starters: List<String> = emptyList(),
) {
    val threadId: String get() = LocalChatStore.agentThreadId(id)
    val toolSet: Set<String> = tools.toSet()

    /** 这位智能体能不能用这个工具（定义里没写工具清单 = 不限）。 */
    fun allows(tool: String): Boolean = toolSet.isEmpty() || tool in toolSet

    /** 拼进系统提示最前面的角色说明。 */
    fun rolePrompt(): String = ("你是主人的管家团队里的「$name」，分管$duty。性格：$persona。" + (if (voice.isNotBlank()) "说话方式：$voice" else "") + "\n$body").trim()

    /** @ 时认得的叫法：全名，以及去掉前两个字的短名（「营养师」「秘书」），短名在成员里重复就不用。 */
    fun aliases(): List<String> = buildList {
        add(name)
        if (name.length >= 4) add(name.drop(2))
        if (name.length == 3) add(name.drop(1))
    }
}

object AgentParser {
    /** 解析 AGENT.md：--- 包起来的头部（key: value；列表写成 [a, b]），后面是正文。格式不对返回 null。 */
    fun parse(md: String): AgentDef? {
        val text = md.removePrefix("\uFEFF").trimStart()
        if (!text.startsWith("---")) return null
        val end = text.indexOf("\n---", 3)
        if (end < 0) return null
        val head = text.substring(3, end).lines().mapNotNull { l ->
            val i = l.indexOf(':')
            if (i <= 0 || l.isBlank()) null else l.substring(0, i).trim() to l.substring(i + 1).trim()
        }.toMap()
        fun str(k: String) = head[k]?.trim()?.trim('"')?.takeIf { it.isNotBlank() }
        fun list(k: String): List<String> {
            val v = head[k]?.trim() ?: return emptyList()
            val inner = if (v.startsWith("[") && v.endsWith("]")) v.substring(1, v.length - 1) else v
            return inner.split(',').map { it.trim().trim('"') }.filter { it.isNotBlank() }
        }
        val id = str("id")?.takeIf { it.matches(Regex("[a-z][a-z0-9_]{1,24}")) } ?: return null
        val name = str("name") ?: return null
        fun argb(k: String) = str(k)?.removePrefix("#")?.let { h -> runCatching { (if (h.length == 6) "FF$h" else h).toLong(16) }.getOrNull() }
        val color = argb("color") ?: 0xFF5B8DEF
        return AgentDef(
            id = id, name = name, avatar = str("avatar") ?: name.take(1), color = color, order = str("order")?.toIntOrNull() ?: 99,
            duty = str("duty").orEmpty(), persona = str("persona").orEmpty(), model = str("model"),
            tools = list("tools"), skills = list("skills"), keywords = list("keywords"),
            proactive = list("proactive").map { p -> p.split('|', limit = 2).let { ProactiveSpec(it[0].trim(), it.getOrElse(1) { "" }.trim()) } },
            onDuty = str("on_duty")?.lowercase() != "false", offReason = str("off_reason"), intro = str("intro").orEmpty(),
            body = text.substring(end + 4).trim(),
            portrait = str("portrait"), icon = str("icon"), color2 = argb("color2"), traits = list("traits"), voice = str("voice").orEmpty(), sample = str("sample").orEmpty(),
            starters = list("starters"),
        )
    }

    /** 推送的类别 → 归哪位智能体（纯函数，单测）。没上岗的由调用方改交给大总管。 */
    fun ownerOfCategory(category: String): String = when {
        // 花钱的分析、诈骗提醒归财务管家；有截止的缴费、还款催办归事务秘书（盯截止日）
        category.startsWith("spending") || category.startsWith("insight:spending") -> AgentRoster.FINANCE
        category in setOf("fraud", "finance", "subscription", "budget", "salary", "tax") -> AgentRoster.FINANCE
        category in setOf("bill", "utility", "card", "loan", "credit", "parcel", "appointment", "document", "expiry", "license", "deadline", "other", "matter", "reminder", "calendar", "visa", "permit", "insurance") -> AgentRoster.AFFAIRS
        category in setOf("school", "family", "birthday", "celebration", "kid", "elder") -> AgentRoster.FAMILY
        category in setOf("goal", "plan", "study", "reading", "card_review") -> AgentRoster.STUDY
        category in setOf("nutrition", "meal", "health") -> AgentRoster.NUTRITION
        category in setOf("diary", "belief", "revisit", "reflection") -> AgentRoster.INSIGHT
        category in setOf("shop", "life", "weather", "travel") -> AgentRoster.LIFE
        else -> AgentRoster.CHIEF
    }
}

/** 群聊里的一轮（GroupHost → LocalAgent）：写操作一律变成小结里的提议。 */
data class GroupCtx(val title: String, val members: List<AgentDef>, val note: String? = null) {
    // 改了这里，scripts/oda/group_replay.py 的 group_rules 也要一起改（电脑端回放用同一段话）
    fun prompt(self: AgentDef): String = buildString {
        append("现在是在群聊「").append(title).append("」里，成员：主人、").append(members.joinToString("、") { it.name }).append("。\n")
        append("- 你只说你分管的事，最多 3 句（清单最多 5 条），像微信群里说话一样简短；不重复同事已经说过的，也不替同事回答。\n")
        append("- 先直接回答或给出建议，再最多问一个问题；不要只问不答。\n")
        append("- 要办的事（记事项、设提醒、记日程、记账、记饮食、加购物清单、改档案）你自己调用工具：系统会放进大总管的小结，主人点「确认」才执行。调了工具才说「放进小结了」，不要说「我会建」「麻烦某某记一下」。\n")
        append("- 主人已经定下来的（时间、地点、要买什么），直接调用工具放进小结，不要再问要不要记。\n")
        append("- 只有确实需要某位同事接着说时才写「@名字」，只能 @ 群里的成员；不要 @ 主人，不要把自己能办的事 @ 给同事。小结是系统自动出的，不用请大总管或别人放进小结。\n")
        append("- 主人说了要办的才放进小结；主人只是在商量、问办法时，最多提一件最该记的（比如生日记进档案），别把建议都变成提醒、待办或机器人任务。\n")
        append("- 群聊记录里【名字】开头的是同事说的话，「主人：」开头的是主人说的。")
        if (self.id == AgentRoster.CHIEF) append("\n- 你是群里的主持：同事已经回答的不用重复，只补充没人管的部分。")
        note?.let { append("\n").append(it) }
    }
}

/** 团队名单：从 assets/agents 读，按 order 排。 */
@Singleton
class AgentRoster @Inject constructor(@ApplicationContext private val context: Context) {
    val all: List<AgentDef> by lazy {
        runCatching {
            context.assets.list("agents").orEmpty().mapNotNull { dir ->
                runCatching { context.assets.open("agents/$dir/AGENT.md").bufferedReader().readText() }.getOrNull()?.let(AgentParser::parse)
            }
        }.getOrDefault(emptyList()).sortedBy { it.order }
    }

    fun onDuty(): List<AgentDef> = all.filter { it.onDuty }
    fun get(id: String?): AgentDef? = all.firstOrNull { it.id == id }
    /** 定义读不出来时（资源损坏）退回一个不限工具的大总管，管家照样能用 */
    val chief: AgentDef get() = get(CHIEF) ?: FALLBACK_CHIEF

    /** 私聊会话对应的智能体；不是私聊返回 null。 */
    fun ofThread(convId: String?): AgentDef? = convId?.let(LocalChatStore::agentOfId)?.let(::get)

    /** 推送归谁：按类别找分管的，没上岗就交给大总管。 */
    fun ownerOf(category: String): AgentDef = get(AgentParser.ownerOfCategory(category))?.takeIf { it.onDuty } ?: chief

    /**
     * 给同事看的团队名单：不归自己管的事，告诉主人找谁，用真名
     * （真机评测 20261101：认知伙伴编出「日程管家」，健康营养师说「管家团队的记账成员」）。
     */
    fun colleaguesLine(self: AgentDef): String = colleaguesLine(self, onDuty())

    /** 这个工具该找谁：上岗的专人里工具清单有它的（按 order），没有就是大总管。 */
    fun ownerOfTool(tool: String, except: String? = null): AgentDef = ownerOfTool(tool, except, onDuty()) ?: chief

    companion object {
        val FALLBACK_CHIEF = AgentDef(
            "chief", "大总管", "总", 0xFF5B8DEF, 1, "全局", "稳，先说结论", null, emptyList(), emptyList(), emptyList(), emptyList(),
            onDuty = true, offReason = null, intro = "", body = "",
        )
        fun colleaguesLine(self: AgentDef, team: List<AgentDef>): String =
            team.filter { it.id != self.id }.joinToString("；", prefix = "团队里的同事（不归你管的事，告诉主人找谁，只用这些名字）：", postfix = "。") { "${it.name}管${it.duty}" }

        fun ownerOfTool(tool: String, except: String?, team: List<AgentDef>): AgentDef? =
            team.firstOrNull { it.id != CHIEF && it.id != except && tool in it.toolSet } ?: team.firstOrNull { it.id == CHIEF && it.id != except }

        const val CHIEF = "chief"
        const val AFFAIRS = "affairs"
        const val FINANCE = "finance"
        const val NUTRITION = "nutrition"
        const val FAMILY = "family"
        const val STUDY = "study"
        const val INSIGHT = "insight"
        const val LIFE = "life"
        const val WORK = "work"
    }
}

/**
 * 团队和会话之间的事：保证每位上岗的智能体都有私聊、主动消息投进对应私聊、主动开关、给大总管的「同事最近的对话」。
 */
@Singleton
class TeamHub @Inject constructor(
    private val roster: AgentRoster,
    private val chats: LocalChatStore,
    @ApplicationContext context: Context,
) {
    private val prefs = context.getSharedPreferences("team", Context.MODE_PRIVATE)

    companion object {
        private const val WELCOME_2_0 = "welcome_2_0"
        const val WELCOME_TEXT = "管家升级到 2.0 了：从一个管家变成一个团队。\n" +
            "· 聊天页里每位同事一个会话：事务秘书、财务管家、健康营养师、家庭管家、学习教练、认知伙伴、生活助理。我是大总管，日常的事还是直接跟我说。\n" +
            "· 右上角「+」拉群，几位一起商量；要办的事我出小结，你点「确认」才办。群里点「讨论一下」，几位各自想、互相补一句，我来总结。\n" +
            "· 健康营养师：说一句吃了什么或拍张照，按《中国食物成分表》算营养，每晚最多一条建议；健康信息你点确认才存，只在这台手机上。\n" +
            "· 以前的对话在聊天页最下面的「历史对话」，只能看、能搜。\n" +
            "· 底部「团队」能看每位能做什么，也能关掉谁的主动消息。"
    }

    /** 主人此刻打开着的会话：投进这个会话的消息不算未读。 */
    @Volatile var openConversation: String? = null

    @Volatile private var ensured = false

    /** 每位上岗的智能体一个私聊（新建时带自我介绍）。幂等，开 App 和打开列表时调。升级到 2.0 第一次打开时，大总管说一段新版说明。 */
    suspend fun ensureThreads() {
        if (ensured) return
        // 「升级到 2.0」只对从 1.0 升上来的人说；新装的人没有旧对话，没用过 1.0，这句话没头没尾
        val upgraded = runCatching { chats.conversations().isNotEmpty() }.getOrDefault(false)
        for (a in roster.onDuty()) runCatching { chats.ensureAgentThread(a.id, a.name, a.intro, pinned = a.id == AgentRoster.CHIEF) }
        if (!prefs.getBoolean(WELCOME_2_0, false) && !upgraded) {
            prefs.edit().putBoolean(WELCOME_2_0, true).apply()
        } else if (!prefs.getBoolean(WELCOME_2_0, false)) {
            runCatching { chats.appendMessage(roster.chief.threadId, "assistant", WELCOME_TEXT, sender = roster.chief.id, unread = openConversation != roster.chief.threadId) }
                .onSuccess { prefs.edit().putBoolean(WELCOME_2_0, true).apply() }
        }
        ensured = true
    }

    /** 主人在资料卡上给这位智能体选的模型；null = 用定义里的或设置里的 */
    fun modelFor(agentId: String): String? = prefs.getString("model.$agentId", null)?.takeIf { it.isNotBlank() }
    fun setModel(agentId: String, model: String?) = prefs.edit().putString("model.$agentId", model.orEmpty()).apply()

    fun proactiveOn(agentId: String): Boolean = prefs.getBoolean("proactive.$agentId", true)
    fun setProactive(agentId: String, on: Boolean) = prefs.edit().putBoolean("proactive.$agentId", on).apply()

    /** 今天这位智能体主动发过几条（每天上限用）。 */
    fun sentToday(agentId: String, today: String): Int = prefs.getInt("sent.$agentId.$today", 0)
    private fun markSent(agentId: String, today: String) = prefs.edit().putInt("sent.$agentId.$today", sentToday(agentId, today) + 1).apply()

    /** 把一条主动消息投进智能体的私聊（未读 +1，除非主人正开着这个会话）。返回会话 id。 */
    suspend fun deliver(agentId: String, text: String): String? {
        val a = roster.get(agentId)?.takeIf { it.onDuty } ?: roster.chief
        // 主人在资料卡上关了这位的主动消息：不投
        if (!proactiveOn(a.id)) return null
        ensureThreads()
        val conv = a.threadId
        return runCatching {
            chats.appendMessage(conv, "assistant", text.trim(), sender = a.id, kind = MsgKind.PROACTIVE, unread = openConversation != conv)
            markSent(a.id, java.time.LocalDate.now().toString())
            conv
        }.getOrNull()
    }

    /** 同一件事（按 key）只投一次：每天一次的晨报、晚间小结即使通知被价值闸拦下，也照样进会话。 */
    suspend fun deliverOnce(key: String, agentId: String, text: String): String? {
        val done = prefs.getStringSet("delivered", emptySet()).orEmpty()
        if (key in done) return null
        val conv = deliver(agentId, text) ?: return null
        // 只留最近 300 个 key
        prefs.edit().putStringSet("delivered", (done.toList().takeLast(299) + key).toSet()).apply()
        return conv
    }

    /** 大总管的「同事最近的对话」：每位同事私聊里最近 3 天的几轮摘录。没有就返回空串。 */
    suspend fun colleaguesDigest(): String {
        val parts = roster.onDuty().filter { it.id != AgentRoster.CHIEF }.mapNotNull { a ->
            val ex = runCatching { chats.recentExchanges(a.threadId) }.getOrDefault(emptyList())
            if (ex.isEmpty()) null else "【${a.name}】\n" + ex.joinToString("\n") { (q, ans) -> "主人：$q\n${a.name}：$ans" }
        }
        return if (parts.isEmpty()) "" else "同事最近的对话（最近 3 天，摘录）：\n" + parts.joinToString("\n\n")
    }
}
