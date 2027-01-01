package com.hearth.core.data.team

import com.hearth.core.data.agent.LocalAgent
import com.hearth.core.data.agent.LocalChatStore
import com.hearth.core.data.agent.ThreadKind
import com.hearth.core.data.brain.Origin
import com.hearth.core.data.brain.PolicyRules
import com.hearth.core.data.brain.ProposalText
import com.hearth.core.data.brain.Tier
import com.hearth.core.data.brain.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 智能体团队（docs/AGENT_TEAM_DESIGN.md）：定义、群聊规则、提议说法、权限。 */
class TeamTest {
    private val agents: List<AgentDef> by lazy {
        File("src/main/assets/agents").listFiles().orEmpty().filter { it.isDirectory }.mapNotNull { d -> AgentParser.parse(File(d, "AGENT.md").readText()) }.sortedBy { it.order }
    }
    private fun a(id: String) = agents.first { it.id == id }

    /** ToolRegistry.kt 里真有的工具名（资料卡只能列这些）。 */
    private val registryTools: Set<String> by lazy {
        Regex("Spec\\(\"([a-z_]+)\"").findAll(File("src/main/kotlin/com/hearth/core/data/brain/ToolRegistry.kt").readText()).map { it.groupValues[1] }.toSet()
    }

    @Test fun `九位智能体都读得出来`() {
        assertEquals(9, agents.size)
        assertEquals(listOf("chief", "affairs", "finance", "nutrition", "family", "study", "insight", "life", "work"), agents.map { it.id })
        assertEquals(agents.size, agents.map { it.id }.toSet().size)
        agents.forEach { assertTrue("${it.id} 缺分管或性格", it.duty.isNotBlank() && it.persona.isNotBlank()) }
        agents.filter { it.onDuty }.forEach { assertTrue("${it.id} 没有自我介绍", it.intro.isNotBlank()) }
    }

    @Test fun `每位都有卡通头像和性格`() {
        // 头像在设计系统里（2026-11-01 从 feature/chat 搬过去，Today 和「我的」也要用）
        val drawables = File("../../core/designsystem/src/main/res/drawable")
        val ui = File("../../core/designsystem/src/main/kotlin/com/hearth/core/designsystem/component/Tiles.kt").readText()
        agents.forEach { a ->
            val p = a.portrait
            assertNotNull("${a.id} 没有 portrait", p)
            assertTrue("${a.id} 的头像 agent_portrait_$p.xml 不存在（跑 scripts/design/agent_avatars.py）", File(drawables, "agent_portrait_$p.xml").exists())
            assertTrue("Portraits.res 没有认 $p", ui.contains("\"$p\" -> R.drawable.agent_portrait_$p"))
            assertEquals("${a.id} 的性格标签应该是 3 个", 3, a.traits.size)
            if (a.onDuty) assertTrue("${a.id} 缺说话方式或示例", a.voice.isNotBlank() && a.sample.isNotBlank())
        }
        assertEquals("头像不能重复", agents.size, agents.mapNotNull { it.portrait }.toSet().size)
    }

    @Test fun `工具清单只写真有的工具`() {
        agents.forEach { ag -> ag.tools.forEach { t -> assertTrue("${ag.id} 写了不存在的工具 $t", t in registryTools) } }
    }

    @Test fun `大总管能办老管家的所有日常事`() {
        val chief = a("chief")
        listOf("txn_add", "reminder_create", "matter_upsert", "fact_upsert", "plan_create", "spending_summary", "web_search", "calendar_write", "decision_memo", "home_robot_task").forEach {
            assertTrue("大总管缺 $it", chief.allows(it))
        }
        // 健康档案只由健康营养师提议记
        assertFalse(chief.allows("profile_set"))
        assertTrue(a("nutrition").allows("profile_set"))
        assertFalse(a("insight").allows("reminder_create"))
    }

    @Test fun `上岗和没上岗`() {
        // 出厂都用设置里选的模型（按量付费的 qwen3.8-flash，2026-11-01 主人定的），谁都不单独指定
        agents.forEach { assertNull("${it.id} 不该单独指定模型", it.model) }
        assertFalse(a("work").onDuty)
        assertNotNull(a("work").offReason)
        assertTrue(agents.filter { it.id != "work" }.all { it.onDuty })
    }

    @Test fun `解析不了的定义返回 null`() {
        assertNull(AgentParser.parse("没有头部"))
        assertNull(AgentParser.parse("---\nname: 无 id\n---\n正文"))
        val d = AgentParser.parse("---\nid: x1\nname: 测试员\ntools: [a, b]\nproactive: [早报|每天 1 条]\n---\n做事方式")!!
        assertEquals(listOf("a", "b"), d.tools)
        assertEquals("早报", d.proactive.single().label)
        assertEquals("每天 1 条", d.proactive.single().cap)
        assertEquals("做事方式", d.body)
        assertTrue(AgentRoster.FALLBACK_CHIEF.allows("任何工具"))
    }

    @Test fun `at 人：全名和短名`() {
        val members = listOf(a("chief"), a("nutrition"), a("family"), a("finance"))
        assertEquals(listOf("nutrition", "family"), GroupRules.mentions("@健康营养师 @家庭管家 帮我安排下", members))
        assertEquals(listOf("nutrition"), GroupRules.mentions("@营养师 这周怎么吃", members))
        assertEquals(listOf("finance"), GroupRules.mentions("问下 @ 财务管家", members))
        assertTrue(GroupRules.mentions("大家看看", members).isEmpty())
    }

    @Test fun `应一声不用接话`() {
        listOf("好的", "好", "谢谢", "收到！", "ok", "嗯嗯", "👍").forEach { assertTrue(it, GroupRules.trivial(it)) }
        listOf("好的，那周六几点？", "谢谢，顺便记一下物业费", "这周吃什么").forEach { assertFalse(it, GroupRules.trivial(it)) }
        assertTrue(GroupRules.needsReply("这周饮食怎么安排？"))
        assertTrue(GroupRules.needsReply("帮我记一下周六聚餐"))
        assertFalse(GroupRules.needsReply("好的"))
    }

    @Test fun `每条最多 3 句，依据那行留着`() {
        val t = "第一句。第二句！第三句？第四句。第五句。\n依据：中国居民膳食指南（2022）"
        assertEquals("第一句。第二句！第三句？\n依据：中国居民膳食指南（2022）", GroupRules.capSentences(t))
        assertEquals("就一句", GroupRules.capSentences("就一句"))
        // 连着的清单算一句、最多 5 项（以前按一行一句截，大总管列的 5 件事只剩 2 件）
        val list = "- 早餐：燕麦\n- 午餐：鱼\n- 晚餐：豆腐\n- 加餐：苹果"
        assertEquals(list, GroupRules.capSentences(list))
        val week = "这周要盯的：\n- a\n- b\n- c\n- d\n- e\n- f\n- g\n另外一句。再一句。"
        val capped = GroupRules.capSentences(week)
        assertTrue(capped, capped.contains("- e\n…还有 2 条"))
        assertFalse(capped, capped.contains("- f"))
        assertTrue(capped, capped.endsWith("另外一句。"))
    }
    @Test fun `后说的同事：说「（无）」或和前面差不多就不发`() {
        assertTrue(GroupRules.isQuiet("（无）"))
        assertTrue(GroupRules.isQuiet("无补充。"))
        assertFalse(GroupRules.isQuiet("无糖酸奶就行。"))
        assertTrue(GroupRules.nearDuplicate("提醒已放进小结：11月6日（星期五）下午5点接孩子，等主人确认。", "好嘞，周五（11月6日）下午5点接孩子，提醒已放进小结，等主人确认。"))
        assertFalse(GroupRules.nearDuplicate("物业费 11 月 25 日截止，我记成事项了。", "这个月钱紧，建议先交车险，物业费晚几天影响小。"))
        assertFalse(GroupRules.nearDuplicate("放进小结了。", "放进小结了。")) // 太短不比
    }
    @Test fun `点了名的转交也接第 2 轮，大总管不接`() {
        val members = listOf(a("chief"), a("finance"), a("nutrition"))
        assertEquals(listOf("nutrition"), GroupRules.handoffs("这个问题不归我管，健康营养师负责饮食搭配，你可以直接问他。", members))
        assertEquals(listOf("nutrition"), GroupRules.handoffs("@健康营养师 来接", members))
        assertTrue(GroupRules.handoffs("@大总管 放进小结吧", members).isEmpty())
        assertTrue(GroupRules.handoffs("这周餐饮花了 1620 元。", members).isEmpty())
        // 「该找健康营养师」也是转交（20261105 回放：财务管家这样说完，没人回答主人）
        assertEquals(listOf("nutrition"), GroupRules.handoffs("这个问题该找健康营养师，我不管饮食。", members))
        // 后说的只说了句「不用重复」：不发
        assertTrue(GroupRules.isQuiet("接孩子的事秘书已经记了提醒，我这边不用重复建。"))
        assertFalse(GroupRules.isQuiet("同意财务管家的看法，另外建议先交车险，因为脱保上路会被罚，物业费晚几天影响小。"))
    }
    @Test fun `只能 @ 群里的人`() {
        val members = listOf(a("chief"), a("family"))
        val names = agents.map { it.name }
        assertEquals("东湖带娃。生活助理查天气，@家庭管家 看日历", GroupRules.tidyMentions("@主人 东湖带娃。@生活助理查天气，@家庭管家 看日历", members, names))
        assertEquals("@大总管 帮忙记一下", GroupRules.tidyMentions("@大总管 帮忙记一下", members, names))
    }

    @Test fun `群里的回答整理`() {
        assertEquals("周六中午我来安排。", GroupRules.cleanReply("【家庭管家】周六中午我来安排。", "家庭管家"))
        assertEquals("放进小结了。", GroupRules.cleanReply("家庭管家：放进小结了。", "家庭管家"))
        assertEquals("已放进小结，等主人确认后才执行。", GroupRules.cleanReply("已办好：已放进小结，等主人确认后才执行。回复里只说「放进小结了」，不要说已经办好。。", "事务秘书"))
        assertEquals("这个月餐饮 1620 元。", GroupRules.cleanReply("这个月餐饮 1620 元。", "财务管家"))
    }

    @Test fun `选择器输出：只认成员，最多 3 位`() {
        val ids = listOf("chief", "finance", "nutrition")
        assertEquals(listOf("finance"), GroupRules.parseSelector("{\"speakers\":[\"finance\"]}", ids))
        assertEquals(listOf("nutrition"), GroupRules.parseSelector("好的 {\"speakers\":[\"nutrition\",\"robot\"]} 完", ids))
        assertEquals(emptyList<String>(), GroupRules.parseSelector("{\"speakers\":[]}", ids))
        assertNull(GroupRules.parseSelector("没有 JSON", ids))
        assertEquals(3, GroupRules.parseSelector("{\"speakers\":[\"chief\",\"finance\",\"nutrition\",\"finance\"]}", ids)!!.size)
    }

    @Test fun `关键词兜底`() {
        val members = listOf(a("chief"), a("nutrition"), a("finance"))
        assertEquals("nutrition", GroupRules.keywordPick("晚饭吃什么比较健康，蔬菜够不够", members).first())
        assertEquals("finance", GroupRules.keywordPick("这个月花销是不是超预算了", members).first())
        assertTrue(GroupRules.keywordPick("今天天气不错", listOf(a("nutrition"), a("finance"))).isEmpty())
    }

    @Test fun `几位提了同一件事只办一次`() {
        val items = listOf(
            SummaryItem("p1", "提醒：周五 18:00 订座", "affairs", "事务秘书"),
            SummaryItem("p2", "提醒：周五18:00订座", "family", "家庭管家"),
            SummaryItem("p3", "记日程：周六 12:00 陪老妈吃饭", "family", "家庭管家"),
        )
        val (kept, dup) = GroupRules.dedupe(items)
        assertEquals(listOf("p1", "p3"), kept.map { it.pendingId })
        assertEquals(listOf("p2"), dup.map { it.pendingId })
        assertFalse(GroupRules.sameProposal("提醒：交物业费", "提醒：交水费"))
        // 提醒和事项说的是同一件事：也只办一次
        assertTrue(GroupRules.sameProposal("提醒：交物业费，11月24日晚上 8 点", "记事项：交物业费，11月25日前"))
        assertFalse(GroupRules.sameProposal("记账：午饭 38 元", "记一餐：午饭一碗牛肉面"))
        // 两位各列一份出游清单（20261105 回放）：东西大半重合就算一件；完全不同的两批照样两件
        assertTrue(GroupRules.sameProposal("加进购物清单：儿童零食、饮用水、防晒帽、湿巾、老人折叠凳", "加进购物清单：水、零食、防晒帽、折叠凳、儿童推车备用物"))
        assertFalse(GroupRules.sameProposal("加进购物清单：大米、洗衣液", "加进购物清单：防晒帽、湿巾"))
    }

    @Test fun `小结卡存取`() {
        val meta = SummaryMeta("要办的 2 件事", listOf(SummaryItem("p1", "提醒：订座", "affairs", "事务秘书"), SummaryItem("p2", "记一餐：午饭", "nutrition", "健康营养师")))
        val back = GroupRules.decode(GroupRules.encode(meta))
        assertEquals(meta, back)
        assertTrue(GroupRules.summaryText(meta).contains("① 提醒：订座 · 事务秘书"))
        assertNull(GroupRules.decode("坏的"))
    }

    @Test fun `推送归谁`() {
        assertEquals(AgentRoster.FINANCE, AgentParser.ownerOfCategory("spending:餐饮"))
        assertEquals(AgentRoster.FINANCE, AgentParser.ownerOfCategory("fraud"))
        assertEquals(AgentRoster.AFFAIRS, AgentParser.ownerOfCategory("bill"))
        assertEquals(AgentRoster.AFFAIRS, AgentParser.ownerOfCategory("parcel"))
        assertEquals(AgentRoster.FAMILY, AgentParser.ownerOfCategory("school"))
        assertEquals(AgentRoster.STUDY, AgentParser.ownerOfCategory("goal"))
        assertEquals(AgentRoster.NUTRITION, AgentParser.ownerOfCategory("nutrition"))
        assertEquals(AgentRoster.INSIGHT, AgentParser.ownerOfCategory("diary"))
        assertEquals(AgentRoster.CHIEF, AgentParser.ownerOfCategory("brief"))
        assertEquals(AgentRoster.CHIEF, AgentParser.ownerOfCategory("review"))
    }

    @Test fun `提议说成人话`() {
        val now = java.time.LocalDateTime.of(2026, 10, 31, 7, 30)
        val r = ProposalText.of("reminder_create", mapOf("title" to "订座", "due" to "2026-11-06 18:00"), now)
        assertTrue(r, r.startsWith("提醒：订座，") && r.contains("11月6日") && r.contains("6 点") && !r.contains("2026-"))
        assertEquals("记事项：交物业费，11月25日前", ProposalText.of("matter_upsert", mapOf("title" to "交物业费", "due" to "2026-11-25"), now))
        assertEquals("记进健康档案：体重（公斤） 62", ProposalText.of("profile_set", mapOf("field" to "weight_kg", "value" to "62")))
        assertEquals("记账：超市 56 元", ProposalText.of("txn_add", mapOf("merchant" to "超市", "amount" to "56")))
        // 小结里一行写完（以前是「面条 100 谷薯\n牛肉 50 畜禽肉…」，卡片被撑成好几行）
        assertEquals("记一餐：面条 100 谷薯、牛肉 50 畜禽肉", ProposalText.of("meal_log", mapOf("text" to "面条 100 谷薯\n牛肉 50 畜禽肉\n")))
    }

    @Test fun `健康档案一律先确认，营养查询是只读`() {
        assertTrue(PolicyRules.decide("profile_set", Origin.USER) is Verdict.Confirm)
        assertEquals(Verdict.Allow, PolicyRules.decide("profile_set", Origin.USER, confirmed = true))
        listOf("day_nutrition", "food_lookup", "health_profile", "guide_search", "shop_list", "reading_list", "card_due", "belief_review").forEach {
            assertEquals(it, Tier.READ, PolicyRules.tierOf(it))
        }
        assertEquals(Tier.WRITE, PolicyRules.tierOf("meal_log"))
    }

    @Test fun `系统提示：角色在前，换掉通用开头`() {
        val base = "你是主人的私人管家，数据和工具都在主人的手机上。回答简洁。"
        val p = LocalAgent.composePrompt(base, "你是主人的管家团队里的「健康营养师」。", "群聊规则", "", null)
        assertTrue(p.startsWith("你是主人的管家团队里的「健康营养师」。"))
        assertFalse(p.contains("你是主人的私人管家"))
        assertTrue(p.contains("数据和工具都在主人的手机上"))
        assertTrue(p.endsWith("群聊规则"))
        assertEquals(base, LocalAgent.composePrompt(base, null, null, "", null))
        assertTrue(LocalAgent.composePrompt(base, null, null, "【财务管家】……", "红线").contains("<资料 来源=\"同事最近的对话\">"))
    }

    @Test fun `会话 id 的约定`() {
        assertEquals("agent:nutrition", LocalChatStore.agentThreadId("nutrition"))
        assertEquals("nutrition", LocalChatStore.agentOfId("agent:nutrition"))
        assertNull(LocalChatStore.agentOfId("group:abc"))
        assertEquals(ThreadKind.AGENT, LocalChatStore.kindOfId("agent:chief"))
        assertEquals(ThreadKind.GROUP, LocalChatStore.kindOfId("group:1"))
        assertEquals(ThreadKind.TOPIC, LocalChatStore.kindOfId("3f2a-uuid"))
        assertEquals("好的 明天提醒你", LocalChatStore.previewOf("**好的**\n明天提醒你\n\n—— 参考：日记 2026-10-07", null))
    }

    @Test fun `认知伙伴的引用一字不差`() {
        val diary = listOf(QuoteGuard.norm("今天想明白了：波动比水位更危险，仓位要看最坏的那一天。"))
        val found = { q: String -> diary.any { it.contains(q) } }
        val ok = "一个月前你写过：「波动比水位更危险，仓位要看最坏的那一天」。现在还这么看吗？"
        assertEquals(ok, QuoteGuard.verify(ok, found).first)
        val fake = "你在日记里写过：「投资最重要的是长期持有不动摇」。这个想法挺好。"
        val (t, bad) = QuoteGuard.verify(fake, found)
        assertEquals(1, bad.size)
        assertFalse(t.contains("长期持有不动摇"))
        assertTrue(t.contains("没在你的日记里找到原文"))
        // 只是说话里带引号（按钮名、书名）不算引用
        val plain = "点「确认」就记下。"
        assertEquals(plain, QuoteGuard.verify(plain, found).first)
    }

    @Test fun `群聊规则写进提示`() {
        val ctx = GroupCtx("这周饮食", listOf(a("chief"), a("nutrition")))
        val p = ctx.prompt(a("nutrition"))
        assertTrue(p.contains("最多 3 句"))
        assertTrue(p.contains("放进小结"))
        assertTrue(ctx.prompt(a("chief")).contains("主持"))
        assertEquals("健康营养师、家庭管家", GroupRules.defaultTitle(listOf(a("chief"), a("nutrition"), a("family"))))
    }
}
