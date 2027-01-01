package com.hearth.core.data.brain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime

class AnswerPolishTest {
    private val now = LocalDateTime.of(2026, 10, 31, 7, 30) // 周六

    @Test fun `时间说成人话`() {
        assertEquals("明天早上 8 点", SpokenTime.of(LocalDateTime.of(2026, 11, 1, 8, 0), now))
        assertEquals("今天晚上 9 点", SpokenTime.of(LocalDateTime.of(2026, 10, 31, 21, 0), now))
        assertEquals("周三（11月4日）下午 3 点", SpokenTime.of(LocalDateTime.of(2026, 11, 4, 15, 0), now))
        assertEquals("11月24日中午 12 点", SpokenTime.of(LocalDateTime.of(2026, 11, 24, 12, 0), now))
        assertEquals("2027年3月8日上午 9 点半", SpokenTime.of(LocalDateTime.of(2027, 3, 8, 9, 30), now))
        assertEquals("后天早上 7 点 15 分", SpokenTime.of(LocalDateTime.of(2026, 11, 2, 7, 15), now))
        assertEquals("10月20日", SpokenTime.day(LocalDate.of(2026, 10, 20), now.toLocalDate()))
    }

    @Test fun `整理回答`() {
        val raw = "knowledge_search\n好的，2026-11-01 08:00 提醒你。\n要点：\n• \n明天晴（第一次 10-30） 提醒\n档案：：[证件] 护照（id=ab12cd34）\n几点提醒："
        val t = AnswerPolish.clean(raw, now)
        assertTrue(t, t.contains("明天早上 8 点"))
        assertFalse(t, t.contains("• "))
        assertFalse(t, t.contains("：："))
        assertFalse(t, t.contains("[证件]"))
        assertFalse(t, t.contains("id="))
        assertFalse(t, t.contains("） 提醒"))
        assertFalse(t, t.endsWith("几点提醒："))
        assertFalse(t, t.contains("knowledge_search"))
    }

    @Test fun `正文里的日期说成几月几日，出处日期不动，没来源的来源行去掉`() {
        val today = now.toLocalDate()
        assertEquals("年检到期：12月20日（星期日），交强险 2027年1月3日到期", AnswerPolish.plainDates("年检到期：2026-12-20（星期日），交强险 2027-01-03到期", today))
        assertEquals("早睡更好（2026-08-03）", AnswerPolish.plainDates("早睡更好（2026-08-03）", today))
        val t = AnswerPolish.clean("续保前比三家报价。\n来源：搜索结果未提供具体网站名", now)
        assertFalse(t, t.contains("来源"))
        assertTrue(AnswerPolish.clean("明天晴。\n来源：中国天气网", now).contains("来源：中国天气网"))
    }
    @Test fun `同一个日期注释只留第一处`() {
        val t = AnswerPolish.clean("- 读《智能》（2026-10-07）\n- 读《真名》（2026-10-07）\n- 读红楼梦（2026-10-07）", now)
        assertEquals(1, Regex("2026-10-07").findAll(t).count())
        val two = AnswerPolish.clean("- A（2026-10-07）\n- B（2026-10-07）", now)
        assertEquals(2, Regex("2026-10-07").findAll(two).count())
    }

    @Test fun `标题里原话没有的机构和卡号去掉`() {
        val u = "信用卡账单3200元24号前还，帮我盯着"
        assertEquals("还信用卡账单 3200 元", AnswerPolish.titleFromUser("还信用卡账单 3200 元（招商银行尾号1234）", u))
        assertEquals("信用卡账单3200元还款", AnswerPolish.titleFromUser("招商银行信用卡账单3200元还款（尾号1234）", u))
        // 原话里说了的保留
        assertEquals("还招商银行信用卡 3200 元（尾号1234）", AnswerPolish.titleFromUser("还招商银行信用卡 3200 元（尾号1234）", "招商银行尾号1234的信用卡3200元24号前还"))
        assertEquals("缴纳物业费 860 元（10月）", AnswerPolish.titleFromUser("缴纳物业费 860 元（10月）", "10月物业费860元25号前交"))
    }
}

class CitationsAndDoneTextTest {
    @Test fun `只挂用到的出处`() {
        val hits = listOf("2026-10-07", "2026-10-29", "2026-08-03")
        assertEquals(setOf("2026-10-07"), Citations.used("10月7日辅导儿子语文（2026-10-07）", hits))
        assertEquals(setOf("2026-08-03", "2026-10-07"), Citations.used("8 月 3 日开始除螨，10-07 方案落定", hits))
        assertTrue(Citations.used("每个子女每月 2000 元", hits).isEmpty())
        assertTrue(Citations.used("你想让我处理什么？", hits).isEmpty())
    }

    @Test fun `兜底回答说人话`() {
        val now = LocalDateTime.of(2026, 10, 31, 7, 30)
        assertEquals(
            "记下了：还信用卡账单 3200 元，11月24日前。截止前 3 天、前 1 天和当天会提醒你。",
            DoneText.say(listOf("事项：还信用卡账单 3200 元（2026-11-24 前）"), now),
        )
        assertEquals("记下了：给妈打电话 明天早上 8 点。", DoneText.say(listOf("提醒：给妈打电话 2026-11-01 08:00"), now))
    }
}

class ReadOnlyQuestionTest {
    @Test fun `只是在问`() {
        listOf("我还有哪些事没办", "这个月我花了多少钱", "我明天几点要给妈打电话？", "列一下我的目标", "武汉明天天气怎么样", "下午有会吗")
            .forEach { assertTrue(it, PolicyRules.readOnlyQuestion(it)) }
    }

    @Test fun `要办事的不算`() {
        listOf(
            "帮我记一笔：午饭35", "明天早上8点提醒我吃药", "物业费交了", "研学费交了吗？帮我标记一下", "把测试复核那个提醒删掉",
            "信用卡账单3200元24号前还，帮我盯着", "我想今年学会游泳，帮我定个计划", "处理一下",
        ).forEach { assertFalse(it, PolicyRules.readOnlyQuestion(it)) }
    }
}

class MatterSimilarityTest {
    @Test fun `同一件事`() {
        assertTrue(MatterSimilarity.same("观察止鼾喷剂第一晚效果（是否打鼾减轻、晨起口干头痛）", "观察止鼾喷剂效果（昨晚自用第一晚）"))
        assertTrue(MatterSimilarity.same("招商银行信用卡账单3200元还款（尾号1234）", "还信用卡账单 3200 元（招商银行尾号1234）"))
    }

    @Test fun `不同的事`() {
        assertFalse(MatterSimilarity.same("缴纳物业费 860 元", "缴纳水费 128 元"))
        assertFalse(MatterSimilarity.same("给妈打电话", "给爸打电话问体检报告"))
        assertFalse(MatterSimilarity.same("还信用卡账单 3200 元", "还房贷 2800 元"))
    }
}

class UsabilityPolishTest {
    private val now = LocalDateTime.of(2026, 10, 31, 7, 30)

    @Test fun `长清单只留 8 条`() {
        val list = (1..11).joinToString("\n") { "$it. 第 $it 件事" }
        val t = AnswerPolish.clean("你还有 11 件没办：\n$list", now)
        assertTrue(t, t.contains("8. 第 8 件事"))
        assertFalse(t, t.contains("9. 第 9 件事"))
        assertTrue(t, t.contains("还有 3 条"))
        val short = AnswerPolish.clean("- a 事\n- b 事\n- c 事", now)
        assertFalse(short, short.contains("还有"))
    }

    @Test fun `文件路径和过多加粗去掉`() {
        val t = AnswerPolish.clean("建好总结文档 v2（ life/personal/建议_总结_20261012.md ）。**a** **b** **c** **d** **e**", now)
        assertFalse(t, t.contains(".md"))
        assertFalse(AnswerPolish.clean("文档 v2（ `life/personal/建议_20261012.md` ）。", now).contains(".md"))
        assertFalse(t, t.contains("**"))
        assertTrue(AnswerPolish.clean("**结论**：明天小雨", now).contains("**结论**"))
    }

    @Test fun `日子不重复`() {
        assertEquals("截止今天晚上 6 点", AnswerPolish.clean("截止今天 2026-10-31 18:00", now))
        val t = AnswerPolish.clean("还有 2 件：\n1. a 事\n2. b 事\n\n前 2 件都过期了。", now)
        assertTrue(t, t.contains("b 事\n\n前 2 件"))
    }

    @Test fun `会话标题`() {
        assertEquals("老妈血糖和买试纸", ChatTitle.clean("「老妈血糖和买试纸」"))
        assertEquals("这周钱花在哪", ChatTitle.clean("标题：这周钱花在哪。"))
        assertEquals(null, ChatTitle.clean("这是一个非常非常长的标题，说了太多太多的东西了"))
        assertEquals(null, ChatTitle.clean(""))
    }
}

class NarrationTest {
    @Test fun `去掉开头的过程话`() {
        val raw = "我先查一下最近两周的记录。\n第一次查到的多是 9 月的记录，我再针对 10 月中旬细查。\n再查一次 10 月中下旬的记录。\n再补查 10 月 21—25 日。\n最近两周你做的事：\n- 10-12 建好文档"
        val t = Narration.strip(raw)
        assertTrue(t, t.startsWith("最近两周你做的事"))
        assertTrue(t, t.contains("10-12 建好文档"))
        assertEquals("明天小雨，14~19℃。", Narration.strip("明天小雨，14~19℃。"))
    }
}
