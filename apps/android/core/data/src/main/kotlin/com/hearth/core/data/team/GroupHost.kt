package com.hearth.core.data.team

import com.hearth.core.data.agent.ChatMsg
import com.hearth.core.data.agent.DeviceAgent
import com.hearth.core.data.agent.LocalAgent
import com.hearth.core.data.agent.LocalChatStore
import com.hearth.core.data.agent.MsgKind
import com.hearth.core.data.brain.BrainClient
import com.hearth.core.data.brain.ToolRegistry
import com.hearth.core.model.EngineEvent
import com.hearth.core.model.ResultCardDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/** 群聊一轮里发生的事（界面按顺序画）。 */
sealed interface GroupEvent {
    /** 这几位正在输入 */
    data class Typing(val agents: List<String>) : GroupEvent
    /** 一位智能体说完了一条（已存库） */
    data class Message(val msg: ChatMsg) : GroupEvent
    /** 大总管的小结卡（已存库） */
    data class Summary(val msg: ChatMsg) : GroupEvent
    /** 这一句谁都不用接（「好的」「谢谢」） */
    data object Silent : GroupEvent
    /** 某位没答上来 */
    data class Failed(val agentId: String, val error: String) : GroupEvent
    /** 某位看了前面的回答，觉得不用补充：不发言（界面上把他的「正在输入」去掉） */
    data class Quiet(val agentId: String) : GroupEvent
    data object Done : GroupEvent
}

/**
 * 群聊调度（docs/AGENT_TEAM_DESIGN.md 第 7 节）：
 *   谁说话（@ → 选择器 → 关键词兜底，可以沉默）→ 并行回答（每条 ≤ 3 句）→ 被 @ 到的同事接一轮（最多 2 轮）
 *   → 写操作全部是提议，去重后由大总管出小结卡 → 主人点「确认」才执行。
 * 选择器和小结都很便宜：选择器一次小调用（失败就按关键词），小结不调模型（按提议清单生成）。
 */
@Singleton
class GroupHost @Inject constructor(
    private val chats: LocalChatStore,
    private val roster: AgentRoster,
    private val agent: Provider<LocalAgent>,
    private val brain: BrainClient,
    private val registry: ToolRegistry,
) {
    private val metaLock = Mutex()

    fun send(groupId: String, text: String): Flow<GroupEvent> = channelFlow {
        val thread = chats.thread(groupId)
        val members = thread?.members.orEmpty().mapNotNull(roster::get).filter { it.onDuty }.ifEmpty { listOf(roster.chief) }
        val before = chats.messagesFull(groupId, 30)
        chats.appendMessage(groupId, "user", text)
        val title = thread?.title ?: "群聊"
        val ctx = GroupCtx(title, members)

        val speakers = pickSpeakers(text, members, before)
        if (speakers.isEmpty()) {
            send(GroupEvent.Silent)
            send(GroupEvent.Done)
            return@channelFlow
        }
        send(GroupEvent.Typing(speakers.map { it.id }))
        val proposals = mutableListOf<SummaryItem>()
        val replies = mutableListOf<Pair<AgentDef, String>>()
        val lock = Mutex()
        val allNames = roster.all.map { it.name }

        // 模型那边的原因（欠费、没网、Key 不对）只在这一轮第一次失败时说一遍；后面几位只说没答上来，免得刷三遍
        var whyShown = false
        suspend fun runOne(a: AgentDef, note: String?) {
            var why: String? = null
            val r = try {
                withTimeoutOrNull(TURN_MS) { reply(a, text, before, ctx.copy(note = note)) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                why = (e as? com.hearth.core.model.HearthException)?.takeIf { it.code.startsWith("device_agent_") || it.code.startsWith("ondevice_") }?.message
                null.also { android.util.Log.w("TEAM", "group reply ${a.id} failed: ${e.message}") }
            }
            if (r == null) {
                val reason = why?.takeIf { !whyShown }?.also { whyShown = true }
                send(GroupEvent.Failed(a.id, if (reason != null) "${a.name}这次没答上来：${reason}" else "${a.name}这次没答上来，可以 @ 他再问一次"))
                return
            }
            val (answer, decide) = r
            lock.withLock { decide.forEach { d -> d.pendingId?.let { pid -> proposals += SummaryItem(pid, d.title.trim(), a.id, a.name) } } }
            // 整理完再去一次结尾的「要不要我…」：去掉内部提示句以后，提议可能露在最后
            val cleaned = com.hearth.core.data.agent.ThinkFilter.stripTrailingOffer(GroupRules.tidyMentions(GroupRules.cleanReply(answer, a.name), members, allNames))
            // 后说的觉得前面已经说全了（「（无）」），或者和前面某位说的差不多：这一位不发言（提的事照样进小结、去重）
            val quiet = GroupRules.isQuiet(cleaned) || lock.withLock { replies.any { (_, t) -> GroupRules.nearDuplicate(t, cleaned) } }
            val capped = if (quiet) "" else GroupRules.capSentences(cleaned).ifBlank { if (decide.isNotEmpty()) "放进小结了。" else "" }
            if (capped.isBlank()) {
                send(GroupEvent.Quiet(a.id))
                return
            }
            val id = chats.appendMessage(groupId, "assistant", capped, sender = a.id, preview = "${a.name}：$capped")
            lock.withLock { replies += a to capped }
            chats.message(id)?.let { send(GroupEvent.Message(it)) }
        }
        fun saidSoFar() = replies.joinToString("\n") { (who, t) -> "【${who.name}】$t" }

        // 第 1 轮：一位一位说，像真的群聊：后说的看得见前面说了什么，不重复、能接话（电脑端回放 20261101：
        // 以前并行，两位各说一遍同一件事、互相 @ 着让对方办）。大总管和同事一起被挑中时放最后，补没人管的部分
        val ordered = speakers.sortedBy { if (it.id == AgentRoster.CHIEF && speakers.size > 1) 1 else 0 }
        for (a in ordered) {
            val note = if (replies.isEmpty()) null
            else "主人这句话之后，同事们已经回答：\n${saidSoFar()}\n不要重复上面说过的；同事已经放进小结的事不要再提，也不要换个方式（记档案、记事项、设提醒）再提一遍；只补充你分管的部分，没有要补充的，只回复「（无）」。"
            runOne(a, note)
        }

        // 第 2 轮：第 1 轮里被 @ 到、还没说过话的同事（最多 2 位）
        val spoken = speakers.map { it.id }.toSet()
        val called = replies.flatMap { (from, t) -> GroupRules.handoffs(t, members).filter { it !in spoken && it != from.id }.map { it to from } }
            .distinctBy { it.first }.take(GroupRules.MAX_ROUND2)
        if (called.isNotEmpty()) {
            send(GroupEvent.Typing(called.map { it.first }))
            for ((id, from) in called) {
                val a = roster.get(id) ?: continue
                // 前面的回答放进系统提示（不放进对话记录：本轮主人的话要留在最后）
                runOne(a, "主人这句话之后，同事们已经回答：\n${saidSoFar()}\n${from.name}在群里 @ 了你，接着说你分管的那部分，不要重复上面说过的；不要再 @ 别人。没有要补充的，只回复「（无）」。")
            }
        }

        // 小结：有要办的事才发
        if (proposals.isNotEmpty()) {
            val unique = proposals.distinctBy { it.pendingId }
            val (kept, dup) = GroupRules.dedupe(unique)
            // 几位提了同一件事：多出来的那几条待确认直接关掉，只办一次
            dup.forEach { runCatching { registry.resolvePending(it.pendingId, approve = false) } }
            val meta = SummaryMeta(title = if (kept.size == 1) "要办的 1 件事" else "要办的 ${kept.size} 件事", items = kept)
            val chief = roster.chief
            val id = chats.appendMessage(groupId, "assistant", GroupRules.summaryText(meta), sender = chief.id, kind = MsgKind.SUMMARY, meta = GroupRules.encode(meta), preview = "${chief.name}：${meta.title}，等你确认")
            chats.message(id)?.let { send(GroupEvent.Summary(it)) }
        }
        send(GroupEvent.Done)
    }.flowOn(Dispatchers.IO)

    /**
     * 讨论模式（设计第 7 节，主人点「讨论一下」才跑）：拿主意用，比如「要不要换车」。
     *   ① 几位各自独立回答（用不同模型，最后一位专门唱反调）→ ② 看了别人的各补一句 → ③ 大总管总结共识、分歧、建议、还缺的信息
     *   → 小结卡里一条「出决策备忘」，主人确认才写。约 7 次模型调用。
     */
    fun discuss(groupId: String, question: String): Flow<GroupEvent> = channelFlow {
        val thread = chats.thread(groupId)
        val members = thread?.members.orEmpty().mapNotNull(roster::get).filter { it.onDuty }
        val panel = members.filter { it.id != AgentRoster.CHIEF }.take(3).ifEmpty { listOfNotNull(roster.get(AgentRoster.INSIGHT), roster.get(AgentRoster.FINANCE)) }
        val history = chats.messagesFull(groupId, 12).filter { it.kind != MsgKind.SYSTEM }.joinToString("\n") { m ->
            (if (m.role == "user") "主人" else roster.get(m.sender)?.name ?: "同事") + "：" + m.content.take(120)
        }
        chats.appendMessage(groupId, "user", "（讨论一下）$question")
        val contrarian = panel.firstOrNull { it.id == AgentRoster.INSIGHT } ?: panel.last()
        fun sys(a: AgentDef, rule: String) = a.rolePrompt() + "\n\n你们在群里讨论主人的一个问题，帮主人拿主意。" + rule +
            "\n只说你分管的角度；没有数据的数字不要编；用中文，像微信群里说话。" +
            (if (a.id == contrarian.id && panel.size > 1) "\n这一轮你专门唱反调：找出最大的风险、反对的理由、大家可能忽略的地方。开头写「唱个反调：」。" else "")
        val ctx = (if (history.isNotBlank()) "群里最近的聊天：\n$history\n\n" else "") + "主人的问题：$question"

        send(GroupEvent.Typing(panel.map { it.id }))
        val first = coroutineScope {
            panel.mapIndexed { i, a ->
                async {
                    val t = ask(sys(a, "先各自独立想，不看别人的：给出你的看法和理由，3 到 5 句。"), ctx, DISCUSS_MODELS[i % DISCUSS_MODELS.size], 450)
                    if (t != null) {
                        val id = chats.appendMessage(groupId, "assistant", t, sender = a.id, preview = "${a.name}：$t")
                        chats.message(id)?.let { send(GroupEvent.Message(it)) }
                    } else send(GroupEvent.Failed(a.id, "${a.name}这次没答上来"))
                    t?.let { a to it }
                }
            }.awaitAll().filterNotNull()
        }
        if (first.isEmpty()) { send(GroupEvent.Done); return@channelFlow }
        val said = first.joinToString("\n") { (a, t) -> "【${a.name}】$t" }
        if (first.size > 1) {
            send(GroupEvent.Typing(first.map { it.first.id }))
            coroutineScope {
                first.mapIndexed { i, (a, _) ->
                    async {
                        val t = ask(sys(a, "大家已经各自说了看法（见下面）。看完别人的，补一句：同意谁、反对哪点、补充什么。只要一句。"), "$ctx\n\n大家的看法：\n$said", DISCUSS_MODELS[i % DISCUSS_MODELS.size], 160)
                        if (t != null) {
                            val one = GroupRules.capSentences(t, 2)
                            val id = chats.appendMessage(groupId, "assistant", one, sender = a.id, preview = "${a.name}：$one")
                            chats.message(id)?.let { send(GroupEvent.Message(it)) }
                        }
                    }
                }.awaitAll()
            }
        }
        val chief = roster.chief
        send(GroupEvent.Typing(listOf(chief.id)))
        val all = chats.messagesFull(groupId, 20).filter { it.role != "user" && it.kind == MsgKind.TEXT && it.sender != null }.takeLast(first.size * 2)
            .joinToString("\n") { "【${roster.get(it.sender)?.name}】${it.content}" }
        val sum = ask(
            chief.rolePrompt() + "\n\n你在给一场讨论做总结，帮主人拿主意。分四段，每段一两句：\n共识：…\n分歧：…\n建议：…\n还缺的信息：…\n不要编造讨论里没有的数字，不要客套。",
            "主人的问题：$question\n\n讨论：\n$all", DISCUSS_MODELS.first(), 500,
        )
        if (sum != null) {
            val id = chats.appendMessage(groupId, "assistant", sum, sender = chief.id, preview = "${chief.name}：讨论小结")
            chats.message(id)?.let { send(GroupEvent.Message(it)) }
            // 想留档就出一份决策备忘（主人确认才写）
            val out = runCatching {
                registry.run(
                    "decision_memo", kotlinx.serialization.json.buildJsonObject { put("question", kotlinx.serialization.json.JsonPrimitive(question.take(200))) },
                    com.hearth.core.data.brain.ToolCtx(userText = question, proposeOnly = true, agentId = chief.id),
                )
            }.getOrNull()
            out?.pendingId?.let { pid ->
                val meta = SummaryMeta(title = "要不要留档", items = listOf(SummaryItem(pid, "出决策备忘：" + question.take(40), chief.id, chief.name)))
                val mid = chats.appendMessage(groupId, "assistant", GroupRules.summaryText(meta), sender = chief.id, kind = MsgKind.SUMMARY, meta = GroupRules.encode(meta), preview = "${chief.name}：要不要出决策备忘")
                chats.message(mid)?.let { send(GroupEvent.Summary(it)) }
            }
        } else send(GroupEvent.Failed(chief.id, "大总管这次没总结出来"))
        send(GroupEvent.Done)
    }.flowOn(Dispatchers.IO)

    /** 讨论模式里的一次问答（不带工具）：指定模型失败就退回设置里的模型再试一次；没指定就用设置里的。 */
    private suspend fun ask(system: String, user: String, model: String?, maxTokens: Int): String? {
        for (m in listOf(model, null).distinct()) {
            val t = runCatching { brain.complete(system, user, maxTokens = maxTokens, timeoutMs = 60_000, model = m) }.getOrNull()
                ?.let { com.hearth.core.data.agent.ThinkFilter.stripTrailingOffer(it.trim()) }
            if (!t.isNullOrBlank()) return t
        }
        return null
    }

    /** 一位智能体在群里的一条回答：返回（文字, 提议）。 */
    private suspend fun reply(a: AgentDef, input: String, transcript: List<ChatMsg>, ctx: GroupCtx): Pair<String, List<ResultCardDto.DecideItem>> {
        val history = turnsFor(a, transcript)
        val out = StringBuilder()
        var card: ResultCardDto? = null
        agent.get().send(null, history, input, agent = a, group = ctx).collect { e ->
            when (e) {
                is EngineEvent.Text -> out.append(e.delta)
                EngineEvent.TextReset -> out.clear()
                is EngineEvent.ResultCard -> card = e.card
                else -> Unit
            }
        }
        return out.toString().substringBefore("\n\n—— 参考：").trim() to card?.decide.orEmpty()
    }

    /** 群聊记录 → 这位智能体看到的对话：自己说的是 assistant，主人和同事说的合成 user（连着的并成一条）。 */
    private fun turnsFor(a: AgentDef, transcript: List<ChatMsg>): List<DeviceAgent.Turn> {
        val out = ArrayList<DeviceAgent.Turn>()
        for (m in transcript.takeLast(20)) {
            if (m.kind == MsgKind.SYSTEM) continue
            val (role, text) = when {
                m.role == "user" -> "user" to "主人：${m.content}"
                m.sender == a.id -> "assistant" to m.content
                else -> "user" to "【${roster.get(m.sender)?.name ?: "同事"}】${m.content}"
            }
            val last = out.lastOrNull()
            if (last != null && last.role == role && role == "user") out[out.size - 1] = DeviceAgent.Turn("user", last.content + "\n" + text)
            else out += DeviceAgent.Turn(role, text)
        }
        // 对话不能以 assistant 结尾再接本轮主人的话以外的东西：保持 user/assistant 交替即可
        return out
    }

    /** 谁来说：@ 优先；只是应一声就沉默；否则选择器挑（最多 3 位），选择器失败按关键词，再不行由大总管接。 */
    suspend fun pickSpeakers(text: String, members: List<AgentDef>, history: List<ChatMsg>): List<AgentDef> {
        val at = GroupRules.mentions(text, members)
        if (at.isNotEmpty()) return at.take(GroupRules.MAX_SPEAKERS).mapNotNull(roster::get)
        if (GroupRules.trivial(text)) return emptyList()
        val ids = members.map { it.id }
        // 主人在回答同事刚问的话：由问的人接着说
        GroupRules.askedBy(text, history, ids).takeIf { it.isNotEmpty() }?.let { asked -> return asked.mapNotNull(roster::get) }
        val picked = runCatching {
            withTimeoutOrNull(SELECTOR_MS) {
                val recent = history.takeLast(6).filter { it.kind != MsgKind.SYSTEM }.joinToString("\n") { m ->
                    (if (m.role == "user") "主人" else roster.get(m.sender)?.name ?: "同事") + "：" + m.content.take(80)
                }
                // 改了这里，scripts/oda/group_replay.py 的 selector 也要一起改
                val sys = "你在给一个家庭管家群聊挑发言人。成员：\n" + members.joinToString("\n") { "${it.id}｜${it.name}｜分管${it.duty}" } +
                    "\n规则：挑和主人这句话直接相关的成员，最多 3 位，通常 1–2 位，按相关程度排、最相关的在前；" +
                    "主人问清单类的事（还有什么没办、这周有什么、花了多少）只挑一位；只是闲聊或应答（好的、收到、我先去忙了）就一个都不挑。" +
                    "只输出 JSON，如 {\"speakers\":[\"finance\"]}，speakers 里只能是上面的 id。"
                brain.complete(sys, (if (recent.isNotBlank()) "最近的群聊：\n$recent\n\n" else "") + "主人刚说：$text", maxTokens = 60, timeoutMs = SELECTOR_MS)
            }?.let { GroupRules.parseSelector(it, ids) }
        }.getOrNull()
        val fallback = { GroupRules.keywordPick(text, members).ifEmpty { listOf(roster.chief.id).filter { it in ids }.ifEmpty { ids.take(1) } } }
        val chosen = when {
            picked == null -> fallback()
            // 选择器说谁都不用接，但这句明明在问、在交代事：还是要有人回（宁可多一句，不能没人理）
            picked.isEmpty() && GroupRules.needsReply(text) -> fallback()
            else -> picked
        }
        return chosen.mapNotNull(roster::get)
    }

    /** 小结卡上的「确认」：逐条执行提议，结果写回卡片。 */
    suspend fun confirm(msgId: String): SummaryMeta? = metaLock.withLock {
        val m = chats.message(msgId) ?: return null
        val meta = GroupRules.decode(m.meta) ?: return null
        if (meta.state != "open") return meta
        val items = meta.items.map { it0 ->
            if (it0.state != "open") it0 else {
                val (st, res) = runCatching { registry.resolvePending(it0.pendingId, approve = true) }.getOrElse { "failed" to (it0.line + "：没办成") }
                it0.copy(state = if (st == "approved") "approved" else "failed", result = res.take(120))
            }
        }
        val next = meta.copy(items = items, state = "confirmed")
        chats.updateMeta(msgId, GroupRules.encode(next))
        next
    }

    /** 「改一下」：这批提议都不办（主人接着说要改什么，同事们会重新提）。 */
    suspend fun revise(msgId: String): SummaryMeta? = metaLock.withLock {
        val m = chats.message(msgId) ?: return null
        val meta = GroupRules.decode(m.meta) ?: return null
        if (meta.state != "open") return meta
        meta.items.filter { it.state == "open" }.forEach { runCatching { registry.resolvePending(it.pendingId, approve = false) } }
        val next = meta.copy(items = meta.items.map { if (it.state == "open") it.copy(state = "rejected") else it }, state = "revised")
        chats.updateMeta(msgId, GroupRules.encode(next))
        next
    }

    companion object {
        /**
         * 讨论模式几位用的模型：空 = 设置里选的那个（出厂是按量付费的 qwen3.8-flash）。
         * 以前是 qwen3.8-max / deepseek-v4-pro / qwen3.7-max 轮着用，按量付费贵好几倍；主人定了只用 3.8 flash（2026-11-01）。
         * 想让讨论里几位用不同的模型，在这里写模型名（要是这个接口上有的）。
         */
        val DISCUSS_MODELS: List<String?> = listOf(null)
        const val TURN_MS = 120_000L
        const val SELECTOR_MS = 15_000L
    }
}
