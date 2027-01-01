package com.hearth.core.data.agent

import com.hearth.core.data.brain.BrainClient
import com.hearth.core.data.brain.InjectionGuard
import com.hearth.core.data.brain.Origin
import com.hearth.core.data.brain.SkillStore
import com.hearth.core.data.brain.ToolCtx
import com.hearth.core.data.brain.ToolRegistry
import com.hearth.core.data.knowledge.Hit
import com.hearth.core.data.knowledge.LocalKnowledge
import com.hearth.core.data.knowledge.LocalTools
import com.hearth.core.data.offline.QuickReminderParser
import com.hearth.core.data.brain.Citations
import com.hearth.core.data.brain.DoneText
import com.hearth.core.data.brain.ChatTitle
import kotlinx.coroutines.launch
import com.hearth.core.data.ondevice.LocalLlmServer
import com.hearth.core.data.ondevice.OnDevicePrefs
import com.hearth.core.model.EngineEvent
import com.hearth.core.model.HearthException
import com.hearth.core.model.ResultCardDto
import com.hearth.core.network.AgentToolDef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/*
 * 端侧管家（docs/shengji/ONDEVICE_VL_RAG_AGENT.md §4–§5）：模型、检索、工具全在这台手机上。
 *
 *   输入 → ① 快路径（「明早 9 点提醒我…」规则直接办，不经模型）
 *        → ② 检索预取（日记 / 屏幕记忆 / 笔记，混合检索，过线才注入）
 *        → ③ 本机 llama-server（Qwen3.5 2B/4B，OpenAI 兼容，复用 DeviceAgent.streamStep）
 *        → ④ 工具调用 → LocalTools 执行 + 回读校验 → 结果交回模型（单轮最多 4 次）
 *        → ⑤ 结果卡只列真实办成的事；回答下方附出处
 * 数据不出手机：会话记在本机 LocalChatStore，不上传。
 */
@Singleton
class LocalAgent @Inject constructor(
    private val prefs: OnDevicePrefs,
    private val server: LocalLlmServer,
    private val knowledge: LocalKnowledge,
    private val tools: LocalTools,
    private val chats: LocalChatStore,
    private val json: Json,
    private val device: Provider<DeviceAgent>,
    private val brainClient: BrainClient,
    private val registry: ToolRegistry,
    private val skills: SkillStore,
    private val auditTrail: com.hearth.core.data.local.AuditTrail,
    private val roster: com.hearth.core.data.team.AgentRoster,
    private val team: com.hearth.core.data.team.TeamHub,
) {
    private val titleScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    /** 端侧模式（大脑 = 本机或云端）。本机大脑还要求安装包里有推理程序。 */
    suspend fun enabled(): Boolean = prefs.current().let { it.localChat && (it.brain == com.hearth.core.data.ondevice.BRAIN_CLOUD || server.supported) }

    /** 不进对话界面的一次性调用（看图交代、后台交代的事）：收集全部文字返回。 */
    suspend fun oneShot(input: String, images: List<String>, conversationId: String? = null): String {
        val out = StringBuilder()
        send(conversationId, emptyList(), input, images).collect { e -> if (e is EngineEvent.Text) out.append(e.delta); if (e is EngineEvent.TextReset) out.clear() }
        return out.toString().substringBefore("\n\n—— 参考：").trim()
    }

    /**
     * 一轮对话。agent：哪位智能体在回答（智能体团队）；不给就按会话 id 认（`agent:<id>`），都没有就是大总管。
     * group：群聊里的一轮（GroupHost 调）：写操作变成提议、不落库（群消息由 GroupHost 记）。
     */
    fun send(
        conversationId: String?,
        history: List<DeviceAgent.Turn>,
        input: String,
        images: List<String> = emptyList(),
        agent: com.hearth.core.data.team.AgentDef? = null,
        group: com.hearth.core.data.team.GroupCtx? = null,
    ): Flow<EngineEvent> = flow {
        val zone = ZoneId.systemDefault()
        val now = ZonedDateTime.now(zone)
        val settings = prefs.current()
        val who = agent ?: roster.ofThread(conversationId) ?: roster.chief
        val decide = mutableListOf<ResultCardDto.DecideItem>()
        val done = mutableListOf<ResultCardDto.DoneItem>()
        val issues = mutableListOf<String>()
        val answer = StringBuilder()
        var status = "complete"
        // 审计摘要（拓扑 C：回传家里汇总）：只记模型、信任区、工具名、条数、字数、打码计数，不记正文
        val t0 = System.currentTimeMillis()
        var auditModel: String? = null
        var auditZone = "device"
        var auditMessages = 0
        var auditChars = 0
        val auditTools = mutableListOf<String>()
        var auditMask: com.hearth.core.data.signals.PrivacyGuard.CloudMask? = null
        try {
            // ① 快路径：高频的「到点提醒我」不经模型，规则解析直接办（OfflineFallback 同一套黄金用例）
            // 生日、纪念日交给模型记进档案（Celebrations 会排「提前一周 + 当天」两条每年提醒）；
            // 快路径只会建一条，标题还会剩半句（真机 20261029：「我妈生日是12月12号，每年提醒我」→ 标题「我妈生日是」）
            // 群聊里一律先变成提议，不走快路径；没有提醒工具的智能体（认知伙伴）也不走
            val quick = if (group == null && who.allows("reminder_create") && images.isEmpty() && !QUICK_SKIP.containsMatchIn(input)) QuickReminderParser.parse(input, now, zone)?.takeUnless { it.title.endsWith("是") } else null
            // 没有提醒工具的同事收到「到点提醒我」：不交给模型（真机评测 20261101：认知伙伴答「好的，明天早上8点提醒你开会」，其实没设），
            // 直接说归谁管；回答里点了名，下面会出「转给 XX 问问」，一点就转过去由他来设
            if (quick == null && group == null && !who.allows("reminder_create") && images.isEmpty() && !QUICK_SKIP.containsMatchIn(input) &&
                QuickReminderParser.parse(input, now, zone) != null
            ) {
                val owner = roster.ownerOfTool("reminder_create", who.id)
                val text = "设提醒归${owner.name}管，我这边没设。点下面「转给${owner.name}问问」，他来设。"
                answer.append(text)
                emit(EngineEvent.Text(text))
                emit(EngineEvent.Done(null, null))
                return@flow
            }
            if (quick != null) {
                val r = tools.createReminder(quick.title, quick.localText, zone, quick.repeat.toModel())
                // 重复的说出来（真机 20261029：「每天早上 8 点吃药」回复里没提每天，主人以为只响一次）
                val every = when (quick.repeat) {
                    com.hearth.core.data.offline.QuickRepeat.Daily -> "每天"
                    com.hearth.core.data.offline.QuickRepeat.Weekly -> "每周" + "一二三四五六日"[quick.dueAt.dayOfWeek.value - 1]
                    com.hearth.core.data.offline.QuickRepeat.Monthly -> "每月${quick.dueAt.dayOfMonth}号"
                    com.hearth.core.data.offline.QuickRepeat.Yearly -> "每年${quick.dueAt.monthValue}月${quick.dueAt.dayOfMonth}日"
                    com.hearth.core.data.offline.QuickRepeat.None -> null
                }
                // 说成人话（20261031 输出打磨）：「明天早上 8 点提醒你给妈打电话」；重复的说「每天晚上 9 点，今天开始」
                val first = com.hearth.core.data.brain.SpokenTime.of(quick.dueAt.toLocalDateTime(), now.toLocalDateTime())
                val clock = com.hearth.core.data.brain.SpokenTime.clock(quick.dueAt.hour, quick.dueAt.minute)
                val startDay = com.hearth.core.data.brain.SpokenTime.day(quick.dueAt.toLocalDate(), now.toLocalDate())
                val text = when {
                    !r.ok -> "没设成：${r.text}"
                    r.text.startsWith("这条提醒已经有了") -> "这条提醒之前就设好了：${if (every != null) "$every$clock" else first}，${quick.title}。"
                    every != null -> "好，$every$clock，提醒你${quick.title}，${startDay}开始。"
                    else -> "好，${first}提醒你${quick.title}。"
                }
                answer.append(text)
                emit(EngineEvent.Text(text))
                r.done?.let { done += ResultCardDto.DoneItem(kind = "reminder", title = it) }
                if (!r.ok) issues += r.text
                if (done.isNotEmpty() || issues.isNotEmpty()) emit(EngineEvent.ResultCard(ResultCardDto(done = done, issues = issues)))
                emit(EngineEvent.Done(null, null))
                return@flow
            }

            // ①b 快路径：让管家付钱、转账——一律本人完成，不经模型（D2）
            if (images.isEmpty() && com.hearth.core.data.brain.PolicyRules.paymentRequest(input)) {
                val t = com.hearth.core.data.brain.PolicyRules.PAY_REPLY
                answer.append(t); emit(EngineEvent.Text(t)); emit(EngineEvent.Done(null, null))
                return@flow
            }

            // 智能体自己的模型（AGENT.md 的 model，或资料卡上主人选的；出厂都没写，一律用设置里的 qwen3.8-flash）：
            // 只在百炼 / Token Plan 上换，别家的接口不一定有这个模型
            val ep = brainClient.brain().let { b ->
                val m = team.modelFor(who.id) ?: who.model
                if (b.cloud && m != null && BrainClient.searchCapable(b.baseUrl)) b.copy(model = m, label = m) else b
            }
            // 云端大脑：出网前打码（身份证、卡号、密钥），检索资料只带 family 级以下，private 永不出手机
            val maxSens = brainClient.maxSensitivity()
            val prof = if (ep.cloud) CLOUD else DEVICE
            // 出云打码（X4 / D3）：secret 级一律打码；手机号留尾 4 位、地址留到街道。本轮共用一张记号表，
            // 模型回答和工具参数里的记号再换回原文——打电话、导航、写提醒用的仍是完整信息
            val cm = com.hearth.core.data.signals.PrivacyGuard.CloudMask()
            auditModel = ep.model; auditZone = if (ep.cloud) "cloud" else "device"; auditMask = cm
            val text = if (ep.cloud) com.hearth.core.data.signals.PrivacyGuard.forCloud(input, cm) else input

            // ② 检索预取（图片轮的文字通常是「看看这张图」，不预取）
            // 群聊里不预取日记：同事们各自挂一串日记日期，群里很乱（电脑端群聊回放 20261101）；需要时自己 knowledge_search
            val hits: List<Hit> = if (group == null && images.isEmpty() && input.length >= 3 && !com.hearth.core.data.brain.DateHints.writeCommand(input)) {
                val vec = server.embed(listOf(input))?.firstOrNull()
                if (vec == null) android.util.Log.w("ODA", "embed unavailable, keyword fallback")
                com.hearth.core.data.knowledge.usableHits(knowledge.search(input, vec, LocalDate.now(zone), k = prof.hits, maxSensitivity = maxSens), vec != null)
            } else emptyList()

            // 出网前打码（V3 2.5）：不只是这句话——系统提示里的资料、历史对话、工具返回的内容都要过一遍，
            // 否则日记里的身份证号、卡号会随检索结果原样发给云端
            val guard: (String) -> String = { t -> if (ep.cloud) com.hearth.core.data.signals.PrivacyGuard.forCloud(t, cm) else t }
            val messages = mutableListOf<JsonObject>()
            val digest = if (who.id == com.hearth.core.data.team.AgentRoster.CHIEF && group == null) runCatching { team.colleaguesDigest() }.getOrDefault("") else ""
            messages += msg("system", guard(systemPrompt(now, hits, input, prof, who, group, digest)))
            history.takeLast(prof.history).forEach { messages += msg(it.role, guard(it.content.take(prof.historyChars))) }
            messages += userMsg(text, images)

            var tainted = hits.any { InjectionGuard.suspicious(it.chunk.text) }
            val moneyTalk = com.hearth.core.data.brain.PolicyRules.moneyTalk(input)
            // 云端大模型：工具全给，由模型自己判断用哪个；本机小模型：按问题挑 ≤4 个（小模型工具多了容易调错）
            // 每位智能体只拿自己清单里的工具（AGENT.md 的 tools）；执行时再拦一次
            val defs = (if (ep.cloud) registry.all() else registry.select(input))
                .filter { d -> (d["name"] as? JsonPrimitive)?.content?.let(who::allows) ?: true }
                // 群聊里不给 ask_user：它会把整条回答换成一个问题（电脑端回放 20261101：「钱有点紧」只回了两个问题）；要问就在回答末尾问一句
                .filter { d -> group == null || (d["name"] as? JsonPrimitive)?.content != "ask_user" }
                .map { AgentToolDef(function = it) }
            var lastStopQuestion: String? = null
            // 防原地打转：同一个工具、同样的参数在本轮已经调过，就不再执行，直接告诉模型换办法或如实回答
            val seenCalls = HashSet<String>()
            val doneWrites = HashSet<String>()
            // 程序拦下没执行的写操作（只是在问、多余的提醒、刚建完计划）：回答里不能说办了
            val blockedWrites = HashSet<String>()
            // 这一轮办成的写操作的参数：同一个工具再调一次时，比一比是不是同一件事
            val doneArgs = HashMap<String, MutableList<JsonObject>>()
            // 主人在问办法（怎么办、要准备什么），模型却先 ask_user 只问不答：拦一次，让它先给办法、最后再问
            var askBlocked = false
            val adviceTurn = com.hearth.core.data.brain.PolicyRules.adviceQuestion(input)
            var searches = 0
            // 主人在问办法（怎么办、要准备什么）和在查资料一样：只回答，不顺手记事项、存档案
            val readOnlyTurn = com.hearth.core.data.brain.PolicyRules.readOnlyQuestion(input) || com.hearth.core.data.brain.PolicyRules.adviceOnly(input)
            var totalCalls = 0
            var emptyRetries = 0
            var claimRetries = 0
            var contRetries = 0
            var anyWriteOk = false
            val toolTexts = StringBuilder()
            // 查询类工具的结果（认知伙伴核对引用用）
            val readTexts = StringBuilder()
            withTimeout(TURN_TIMEOUT_MS) {
                var round = 0
                while (true) {
                    if (!ep.cloud) server.touch()
                    val think = ThinkFilter()
                    val unmask = com.hearth.core.data.signals.PrivacyGuard.StreamUnmasker(cm)
                    val step = device.get().streamStep(ep.baseUrl, ep.model, ep.key, messages, defs.takeIf { round < prof.toolRounds && totalCalls < MAX_TOTAL_CALLS && images.isEmpty() }, if (ep.cloud) prof.answerTokens else brainClient.answerBudget()) { delta ->
                        val shown = unmask.feed(think.feed(delta))
                        if (shown.isNotEmpty()) { answer.append(shown); emit(EngineEvent.Text(shown)) }
                    }
                    (unmask.feed(think.flush()) + unmask.flush()).takeIf { it.isNotEmpty() }?.let { answer.append(it); emit(EngineEvent.Text(it)) }
                    if (step.toolCalls.isEmpty()) {
                        // 模型只吐了推理占位、什么都没说也没办：再给一次机会；还是空就如实说没听明白，不留空白回答
                        if (answer.isBlank() && emptyRetries++ < 1) { round++; continue }
                        if (answer.isBlank()) { val t = "这句我没理解清楚，能换个说法再说一次吗？"; answer.append(t); emit(EngineEvent.Text(t)) }
                        // 回答断在半句：撤回重新生成一次（续写会拼出半个词，实测更糟）
                        if (contRetries == 0 && ThinkFilter.looksTruncated(answer.toString())) {
                            contRetries++
                            answer.clear(); emit(EngineEvent.TextReset)
                            continue
                        }
                        // 说办好了其实没调工具：撤回这段话，提醒模型真去办（只纠一次，工具都不给的那一轮不纠）
                        if (claimRetries == 0 && round < prof.toolRounds && images.isEmpty() &&
                            (ThinkFilter.claimsUnbackedWrite(answer.toString(), anyWriteOk) || (group != null && ThinkFilter.claimsProposal(answer.toString(), anyWriteOk)))
                        ) {
                            claimRetries++
                            messages += msg("assistant", guard(answer.toString()))
                            // 主人看不到被撤回的那段话：新回答别提它（电脑端回放 20261101：「刚才那两条只是嘴上说的，现在真去办了」）
                            messages += msg("user", "（系统核对：这一轮没有任何工具执行成功，上面说的事其实还没办。需要办就调用对应工具去办，办完重新回答主人；办不了就如实说没办成。主人看不到上面那段话，新回答里不要提它，也不要说「刚才」。）")
                            answer.clear(); emit(EngineEvent.TextReset)
                            round++
                            continue
                        }
                        break
                    }
                    totalCalls += step.toolCalls.size
                    step.toolCalls.forEach { auditTools += it.name }
                    messages += buildJsonObject {
                        put("role", "assistant")
                        put("content", step.text.ifEmpty { null }?.let(::JsonPrimitive) ?: JsonNull)
                        put("tool_calls", buildJsonArray {
                            step.toolCalls.forEach { c ->
                                add(buildJsonObject {
                                    put("id", c.id)
                                    put("type", "function")
                                    put("function", buildJsonObject { put("name", c.name); put("arguments", c.arguments.ifBlank { "{}" }) })
                                })
                            }
                        })
                    }
                    for (c in step.toolCalls) {
                        emit(EngineEvent.ToolCall(c.id, c.name))
                        // 工具参数里的出云记号（[手机尾号5678]、[门牌已隐藏]）换回原文再执行
                        val args = runCatching { json.parseToJsonElement(cm.unmask(c.arguments.ifBlank { "{}" })).jsonObject }.getOrNull()
                        val dup = args != null && !seenCalls.add(c.name + args.toString())
                        // 同一件事一轮只办一次：模型偶尔会把同一件事办两遍（重复记账、重复建提醒），第二次直接拦下。
                        // 不同的事照办（电脑端回放 20261101：「秋游费 15 号前交，回执周五前交」第二件被当成重复拦掉了）
                        val dupWrite = !dup && args != null && c.name in doneWrites && doneArgs[c.name].orEmpty().any { WriteSame.same(c.name, it, args) }
                        val askFirst = !dup && args != null && c.name == "ask_user" && adviceTurn && !askBlocked
                        // 上网搜一轮最多 2 次：搜到的不理想时模型会换着词一直搜（回放 20261029：一轮 9 次、最后什么都没答）
                        val overSearch = !dup && args != null && c.name == "web_search" && ++searches > MAX_SEARCHES
                        // 这一轮已经记了带截止的事项（会自动催办），主人又没说「提醒」：不再另建提醒（真机 20261030：「帮我盯着」多建了一条）
                        val extraReminder = !dup && args != null && c.name == "reminder_create" && "matter_upsert" in doneWrites && !REMIND_WORDS.containsMatchIn(input)
                        // 只拦改动主人数据的；「该不该买」出决策备忘、交给云端、后台任务这类本来就是回答问题的方式，照常
                        val askOnly = !dup && args != null && readOnlyTurn && c.name in NO_WRITE_WHEN_ASKING
                        // 刚建了目标 / 计划：不顺手标某一步做完、不另建提醒和事项（计划的每一步自带截止和提醒）。
                        // 回放里没过的题大半是这一类：「帮我定个计划」之后多出 plan_progress、reminder_create
                        val planExtra = !dup && args != null && ("plan_create" in doneWrites || "goal_create" in doneWrites) && when (c.name) {
                            "plan_progress" -> !PROGRESS_WORDS.containsMatchIn(input)
                            "reminder_create", "matter_upsert" -> !REMIND_WORDS.containsMatchIn(input)
                            // 建计划这一轮不删提醒、不另存笔记（回放：「读完 12 本书的计划」顺手删了一条提醒）
                            "reminder_delete", "note_save" -> !Regex("删|取消|记住|记一下").containsMatchIn(input)
                            else -> false
                        }
                        val notMine = !who.allows(c.name)
                        val out = if (args == null) com.hearth.core.data.knowledge.ToolOutcome(false, "参数不是合法的 JSON")
                        else if (notMine) roster.ownerOfTool(c.name, who.id).name.let { o -> com.hearth.core.data.knowledge.ToolOutcome(false, "「${c.name}」不归你（${who.name}）用，这件事找$o。如实告诉主人去找$o，不要说已经办好") }
                        else if (planExtra) com.hearth.core.data.knowledge.ToolOutcome(true, "计划已经建好，每一步都有截止日期、会自动提醒，这一步没有执行。直接把计划告诉主人。")
                        else if (askOnly) com.hearth.core.data.knowledge.ToolOutcome(true, "主人这句只是在问，没让改动任何东西，这一步没有执行。直接回答主人的问题。")
                        else if (extraReminder) com.hearth.core.data.knowledge.ToolOutcome(true, "刚记下的事项会在截止前 3 天、前 1 天、当天自动催办，不用另建提醒，这一步没有执行。直接告诉主人已经记好、会按时催。")
                        else if (overSearch) com.hearth.core.data.knowledge.ToolOutcome(false, "这一轮已经上网搜了 $MAX_SEARCHES 次，不要再搜了：直接根据已经搜到的内容回答；没搜到的就如实说没查到，并告诉主人可以去哪里查")
                        else if (askFirst) com.hearth.core.data.knowledge.ToolOutcome(false, "先别问：主人在问办法，按最常见的情况把能给的办法先给出来（具体、能照着做），最后再用一句话问这一个问题。").also { askBlocked = true }
                        else if (dupWrite) com.hearth.core.data.knowledge.ToolOutcome(true, "这一轮「${c.name}」已经办成了一次（结果见上面的工具返回），不用再办；直接把办成的结果告诉主人。如果上一次的内容有错，用对应的更新/删除工具改，不要再新建")
                        else if (dup) com.hearth.core.data.knowledge.ToolOutcome(false, "这个工具刚用同样的参数查过了，结果不会变。换一个说法，或者直接根据已有结果如实回答主人")
                        else registry.run(c.name, args, ToolCtx(zone, if (tainted) Origin.MATERIAL else Origin.USER, maxSens, cloud = ep.cloud, moneyContext = moneyTalk, userText = input, proposeOnly = group != null, agentId = who.id))
                        if (InjectionGuard.suspicious(out.text)) tainted = true
                        // 只记写操作的结果原文（不记模型给的参数：参数里的错日期已被纠正，记进来会让守卫放过错答案）
                        // 程序拦下没执行的（只是在问、多余的提醒）不算办成
                        // 放进「待确认」的提议（群聊里的写操作、健康档案）不算办成
                        val skipped = askOnly || extraReminder || planExtra || out.pendingId != null
                        if (askOnly || extraReminder || planExtra) blockedWrites += c.name
                        if (out.ok && !skipped && com.hearth.core.data.brain.PolicyRules.tierOf(c.name) != com.hearth.core.data.brain.Tier.READ) toolTexts.append(out.text).append('\n')
                        if (out.ok && com.hearth.core.data.brain.PolicyRules.tierOf(c.name) == com.hearth.core.data.brain.Tier.READ && readTexts.length < 60_000) readTexts.append(out.text).append('\n')
                        if (out.ok && out.undo != null && !dup && !dupWrite) { doneWrites += c.name; doneArgs.getOrPut(c.name) { mutableListOf() } += args!! }
                        // 删掉了刚建错的提醒：允许这一轮重建一次（否则改正到一半被重复拦截，结果一条都没有）
                        if (out.ok && c.name == "reminder_delete") doneWrites -= "reminder_create"
                        if (out.ok && !dup && !dupWrite && !skipped && com.hearth.core.data.brain.PolicyRules.tierOf(c.name) != com.hearth.core.data.brain.Tier.READ) anyWriteOk = true
                        if (out.stop) lastStopQuestion = out.text
                        if (out.ok && out.pendingId != null) {
                            // 提议也是办了事（放进了小结 / 待确认）：回答说「放进小结了」不算空口说办好
                            anyWriteOk = true
                            if (decide.none { it.pendingId == out.pendingId }) decide += ResultCardDto.DecideItem(title = (out.done ?: c.name).removePrefix("待你确认："), pendingId = out.pendingId)
                        } else out.done?.let { done += ResultCardDto.DoneItem(kind = c.name.substringBefore('_'), title = it) }
                        // 防打转的拦截（重复查询 / 重复写）是给模型看的，不进主人看到的「没办成」列表（真机 20261029：卡片上露出了这句内部提示）
                        if (!out.ok && !dup && !dupWrite && !overSearch && !notMine && !askFirst) issues += out.text
                        emit(EngineEvent.ToolResult(c.id, ok = out.ok, summary = out.done ?: out.text.take(60)))
                        messages += buildJsonObject {
                            put("role", "tool")
                            put("tool_call_id", c.id)
                            put("content", guard((if (out.ok) out.text else "失败：${out.text}。回复里必须如实告诉主人没办成。").take(4000)))
                        }
                    }
                    val asked = lastStopQuestion
                    if (asked != null) {
                        answer.clear(); answer.append(asked); emit(EngineEvent.Text(asked))
                        break
                    }
                    // 调工具前说的「我先查一下」「再查一次」是过程，不是回答：清掉（真机 20261031：交代的事结果开头十来行都是这种话）
                    if (answer.isNotEmpty()) emit(EngineEvent.TextReset)
                    answer.clear()
                    round++
                }
            }
            auditMessages = messages.size
            auditChars = messages.sumOf { it.toString().length }
            // ④b 回答里的日期和主人说的、和刚写进去的都对不上：模型说错了，改用办成的那几行如实回答
            if (done.isNotEmpty() && com.hearth.core.data.brain.DateHints.contradictingDates(input, answer.toString(), toolTexts.toString()).isNotEmpty()) {
                answer.clear(); emit(EngineEvent.TextReset)
                val t = DoneText.say(done.map { it.title })
                answer.append(t); emit(EngineEvent.Text(t))
            }
            // ④b2 建提醒被拦下了、也没建成别的提醒，回答却说排好了提醒：删掉那句
            if ("reminder_create" in blockedWrites && "reminder_create" !in doneWrites) {
                ThinkFilter.dropReminderClaims(answer.toString()).takeIf { it != answer.toString() }?.let { t ->
                    answer.clear(); emit(EngineEvent.TextReset)
                    answer.append(t); emit(EngineEvent.Text(t))
                }
            }
            // ④c 结尾的「要不要我…？」去掉（规则兜底，回放器同一规则）
            ThinkFilter.stripTrailingOffer(answer.toString()).takeIf { it != answer.toString() }?.let { t ->
                answer.clear(); emit(EngineEvent.TextReset)
                answer.append(t); emit(EngineEvent.Text(t))
            }
            // ④d 最后整理（20261031 输出打磨，规则同 scripts/oda/answer_lint.py）：机器时间说成人话、去掉空列表项 / 双冒号 / 内部标签
            com.hearth.core.data.brain.AnswerPolish.clean(answer.toString(), now.toLocalDateTime()).takeIf { it != answer.toString() && it.isNotBlank() }?.let { t ->
                answer.clear(); emit(EngineEvent.TextReset)
                answer.append(t); emit(EngineEvent.Text(t))
            }
            // ④e 健康红线（docs/AGENT_TEAM_DESIGN.md 9.5）：诊断说法改写、删用药建议、危险信号先就医。在模型之外，所有智能体都过
            com.hearth.core.data.nutrition.HealthGuard.clean(answer.toString(), input).takeIf { it != answer.toString() && it.isNotBlank() }?.let { t ->
                answer.clear(); emit(EngineEvent.TextReset)
                answer.append(t); emit(EngineEvent.Text(t))
            }
            // ④f 认知伙伴的引用要和日记原文一字不差：找不到原文的那句删掉、如实说明（只忽略空白和标点）
            if (who.id == com.hearth.core.data.team.AgentRoster.INSIGHT) {
                val corpus = runCatching { knowledge.bySource("journal").map { com.hearth.core.data.team.QuoteGuard.norm(it.text) } }.getOrDefault(emptyList()) +
                    com.hearth.core.data.team.QuoteGuard.norm(toolTexts.toString() + readTexts.toString())
                val (t, bad) = com.hearth.core.data.team.QuoteGuard.verify(answer.toString()) { q -> corpus.any { it.contains(q) } }
                if (bad.isNotEmpty()) {
                    android.util.Log.w("TEAM", "insight quote not found: ${bad.size}")
                    answer.clear(); emit(EngineEvent.TextReset)
                    answer.append(t); emit(EngineEvent.Text(t))
                }
            }
            // ⑤ 出处：只挂回答里真的引用到的资料（按日期对上）。以前对不上就默认挂前 3 条，
            // 天气、个税、「处理一下」下面都挂着不相干的短信和日记（真机 20261031：50 条回答里 32 条是这样）
            if (hits.isNotEmpty()) {
                val used = Citations.used(answer.toString(), hits.map { it.chunk.date.take(10) })
                val picked = hits.filter { it.chunk.date.take(10) in used }
                if (picked.isNotEmpty()) {
                    val src = "\n\n—— 参考：" + picked.map { LocalTools.sourceLabel(it.chunk) + " " + it.chunk.date.take(10) }.distinct().take(4).joinToString("；")
                    answer.append(src)
                    emit(EngineEvent.Text(src))
                }
            }
            if (done.isNotEmpty() || decide.isNotEmpty() || issues.isNotEmpty()) emit(EngineEvent.ResultCard(ResultCardDto(done = done, decide = decide, issues = issues)))
            emit(EngineEvent.Done(null, null))
        } catch (e: HearthException) {
            status = "error"
            throw e
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            status = "error"
            throw HearthException("ondevice_timeout", "端侧模型处理超时，请重试或换成 2B 模型")
        } catch (e: kotlinx.coroutines.CancellationException) {
            status = "cancelled"
            throw e
        } catch (e: IOException) {
            status = "error"
            // 云端大脑：按无网 / 超时 / 其他分类说人话（D11）；本机模型：进程断了会自动重启
            val cloud = runCatching { brainClient.isCloud() }.getOrDefault(false)
            throw HearthException(if (cloud) "device_agent_network" else "ondevice_io", CloudErrors.network(e, cloud))
        } finally {
            // 本轮只记在这台手机上（不上传家里的主机）
            if (conversationId != null) withContext(NonCancellable) {
                val created: Boolean = runCatching { chats.appendTurn(conversationId, if (images.isEmpty()) input else "$input\n（附图 ${images.size} 张）", answer.toString(), status, sender = who.id) }.getOrDefault(false)
                // 新会话起一个短标题（以前就是第一句话截断：「今天回来，然后问了…」）。后台做，不耽误这一轮结束
                if (created && status == "complete") titleScope.launch {
                    runCatching {
                        val t = brainClient.complete(TITLE_SYSTEM, "主人：${input.take(300)}\n管家：${answer.toString().substringBefore("\n\n—— 参考：").take(300)}", maxTokens = 40, timeoutMs = 20_000)
                        ChatTitle.clean(t)?.let { chats.rename(conversationId, it) }
                    }
                }
            }
            auditModel?.let { m ->
                auditTrail.append(com.hearth.core.data.local.X3Payloads.Audit(
                    atMillis = t0, model = m, zone = auditZone, tools = auditTools, messages = auditMessages, chars = auditChars,
                    masked = auditMask?.counted.orEmpty(), latencyMs = System.currentTimeMillis() - t0, ok = status == "complete",
                ))
            }
            // 顺手给还没有向量的屏幕记忆 / 笔记补向量（嵌入模型在就补，不在就算了）
            withContext(NonCancellable) { runCatching { backfillVectors() } }
        }
    }.flowOn(Dispatchers.IO)

    private suspend fun backfillVectors() {
        val todo = knowledge.withoutVectors(16)
        if (todo.isEmpty()) return
        val vecs = server.embed(todo.map { it.title + " " + it.text.take(400) }) ?: return
        todo.zip(vecs).forEach { (c, v) -> knowledge.setVector(c.id, v) }
    }

    private fun systemPrompt(
        now: ZonedDateTime,
        hits: List<Hit>,
        query: String,
        prof: Profile = DEVICE,
        who: com.hearth.core.data.team.AgentDef? = null,
        group: com.hearth.core.data.team.GroupCtx? = null,
        digest: String = "",
    ): String {
        val day = now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm EEEE", Locale.CHINA))
        val sk = skills.relevant(query, prof.skills)
        val skillText = if (sk.isEmpty()) "" else "\n可参考的做法（需要时 skill_load）：" + sk.joinToString("；") { it.name + "—" + it.description.take(40) }
        val data = if (hits.isEmpty()) "" else {
            val terms = com.hearth.core.data.knowledge.Keywords.terms(query)
            "\n\n" + InjectionGuard.fence("本机资料", hits.take(prof.hits).map { h ->
                "【${h.chunk.date} · ${LocalTools.sourceLabel(h.chunk)}】\n" + LocalTools.excerpt(h.chunk.text, terms, prof.excerpt, query)
            }.joinToString("\n\n")) + "\n引用资料时，在相关句末写出资料的日期，格式如（2026-10-07）。"
        }
        val base = skills.prompt("agent_system")
            .replace("{{DAY}}", day).replace("{{TOMORROW}}", now.plusDays(1).toLocalDate().toString()).replace("{{WEEK}}", weekTable(now.toLocalDate()))
            .replace("{{SKILLS}}", skillText).replace("{{DATA}}", data)
        // 同事们要知道团队里都有谁（大总管的角色说明里本来就点了名）
        val role = who?.let { w -> if (w.id == com.hearth.core.data.team.AgentRoster.CHIEF) w.rolePrompt() else w.rolePrompt() + "\n" + roster.colleaguesLine(w) }
        return composePrompt(base, role, group?.let { g -> who?.let(g::prompt) }, digest, com.hearth.core.data.nutrition.HealthGuard.systemNote(query))
    }

    private fun msg(role: String, content: String) = buildJsonObject { put("role", role); put("content", content) }


    private fun userMsg(text: String, images: List<String>): JsonObject = if (images.isEmpty()) msg("user", text) else buildJsonObject {
        put("role", "user")
        put("content", JsonArray(listOf(buildJsonObject { put("type", "text"); put("text", text) }) + images.map { b64 ->
            buildJsonObject {
                put("type", "image_url")
                put("image_url", buildJsonObject { put("url", "data:image/jpeg;base64,$b64") })
            }
        }))
    }

    private fun com.hearth.core.data.offline.QuickRepeat.toModel() = when (this) {
        com.hearth.core.data.offline.QuickRepeat.None -> com.hearth.core.model.Repeat.None
        com.hearth.core.data.offline.QuickRepeat.Daily -> com.hearth.core.model.Repeat.Daily
        com.hearth.core.data.offline.QuickRepeat.Weekly -> com.hearth.core.model.Repeat.Weekly
        com.hearth.core.data.offline.QuickRepeat.Monthly -> com.hearth.core.model.Repeat.Monthly
        com.hearth.core.data.offline.QuickRepeat.Yearly -> com.hearth.core.model.Repeat.Yearly
    }

    companion object {
        /**
         * 系统提示的拼法（智能体团队）：角色说明在最前，替掉通用提示开头的「你是主人的私人管家」；群聊规则、同事摘录、健康红线附在后面。
         * 纯函数，scripts/oda/replay.py 用同样的拼法。
         */
        fun composePrompt(base: String, role: String?, groupRules: String?, digest: String, healthNote: String?): String = buildString {
            if (role.isNullOrBlank()) append(base) else {
                append(role.trim()).append("\n\n")
                append(base.replaceFirst("你是主人的私人管家，", ""))
            }
            if (!groupRules.isNullOrBlank()) append("\n\n").append(groupRules.trim())
            if (digest.isNotBlank()) append("\n\n").append(InjectionGuard.fence("同事最近的对话", digest.trim()))
            if (!healthNote.isNullOrBlank()) append("\n\n").append(healthNote.trim())
        }

        /** 接下来 7 天的日期和星期（数据，不是指令）：模型不必自己推算「周五是几号」，实测推算时常算错、甚至忘了办事 */
        fun weekTable(today: LocalDate): String = "接下来 7 天：" + (1..7).joinToString("、") { i ->
            val d = today.plusDays(i.toLong())
            "%02d-%02d 星期%s".format(d.monthValue, d.dayOfMonth, "一二三四五六日"[d.dayOfWeek.value - 1])
        } + "。"
        const val MAX_TOOL_ROUNDS = 4
        /** 主人只是在问时不执行的写操作（PolicyRules.readOnlyQuestion） */
        val NO_WRITE_WHEN_ASKING = setOf(
            "matter_update", "matter_upsert", "reminder_create", "reminder_delete", "txn_add", "fact_upsert", "note_save",
            "plan_progress", "goal_create", "plan_create", "belief_note",
        )
        /** 主人在说某一步已经做了 */
        val PROGRESS_WORDS = Regex("完成了|做完|办完|已经|打勾|搞定")
        /** 主人明确要提醒的说法：有这些就允许事项之外再建提醒 */
        val REMIND_WORDS = Regex("提醒|叫我|喊我|闹钟|别忘了告诉我")
        const val TITLE_SYSTEM = "给这段对话起一个标题：不超过 12 个字，说清在聊什么事（如「老妈血糖和买试纸」「这周钱花在哪」）。只输出标题，不要标点、引号和解释。"
        /** 一轮对话里最多上网搜几次 */
        const val MAX_SEARCHES = 2
        /** 不走「到点提醒」快路径的话：生日、纪念日要记进档案（每年两条提醒），交给模型 */
        val QUICK_SKIP = Regex("生日|纪念日|忌日")
        const val MAX_HISTORY = 10
        /** 一轮对话里工具调用的总次数上限（含并行），超过就不再给工具、让模型作答 */
        const val MAX_TOTAL_CALLS = 12

        /** 不同大脑的 harness 配置：本机 2B 要精简；云端大模型给足上下文和工具。 */
        data class Profile(val hits: Int, val excerpt: Int, val history: Int, val historyChars: Int, val toolRounds: Int, val answerTokens: Int, val skills: Int)
        val DEVICE = Profile(hits = 4, excerpt = 650, history = MAX_HISTORY, historyChars = 1500, toolRounds = MAX_TOOL_ROUNDS, answerTokens = 600, skills = 2)
        val CLOUD = Profile(hits = 8, excerpt = 1600, history = 20, historyChars = 4000, toolRounds = 8, answerTokens = 1500, skills = 3)
        const val TURN_TIMEOUT_MS = 240_000L
        /** RRF 融合分：只命中一路且名次靠后的不注入（约等于「至少一路前 10 名」） */
        const val MIN_RRF = 0.014
    }
}
