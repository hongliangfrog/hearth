package com.hearth.core.data.nutrition

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 健康营养师的计算和红线（docs/AGENT_TEAM_DESIGN.md 9.3、9.5）：数字由代码算，红线 100%。 */
class NutritionTest {
    private val table: FoodTable by lazy { FoodTable.parse(File("src/main/assets/nutrition/foods.tsv").readText()) }

    @Test fun `食物表读得出来`() {
        assertEquals(1690, table.foods.size)
        val rice = table.match("米饭")!!
        assertEquals("米饭（蒸，代表值）", rice.name)
        assertEquals(116.0, rice.kcal, 0.01)
        assertEquals("谷薯", rice.group)
    }

    @Test fun `日常叫法对上成分表`() {
        mapOf(
            "土豆" to "马铃薯［土豆、洋芋］", "西红柿" to "番茄［西红柿］", "鸡蛋" to "鸡蛋（代表值）", "牛奶" to "纯牛奶（代表值，全脂）",
            "清炒菠菜" to "菠菜（鲜）［赤根菜］", "红烧牛肉" to "牛肉（代表值，fat9g）", "鸡胸肉" to "鸡胸脯肉", "豆腐" to "豆腐（代表值）",
            "苹果" to "苹果（代表值）", "油" to "色拉油", "盐" to "食盐", "酱油" to "酱油", "草鱼" to "草鱼", "西兰花" to "西兰花［绿菜花］",
        ).forEach { (q, want) -> assertEquals(q, want, table.match(q)?.name) }
        // 不是脱水、罐头的
        assertFalse(table.match("白菜")!!.name.contains("脱水"))
        // 名词中心在后面（真机评测 20261101：「猪肉包子」「花生米」没对上，热量少算）
        assertEquals("包子", table.match("猪肉包子")?.name)
        assertEquals("包子", table.match("韭菜鸡蛋包子")?.name)
        assertEquals("花生（炒）", table.match("花生米")?.name)
        assertEquals("鸡胸脯肉", table.match("宫保鸡丁")?.name)
        assertNull(table.match("宇宙能量棒"))
    }

    @Test fun `拆好的清单`() {
        val items = NutritionMath.parseItems("米饭 150 谷薯\n牛肉80克 畜禽肉；炒菜油 10 油\n青菜 适量")
        assertEquals(listOf("米饭", "牛肉", "炒菜油"), items.map { it.first })
        assertEquals(listOf(150.0, 80.0, 10.0), items.map { it.second })
        assertEquals(listOf("谷薯", "畜禽肉", "油"), items.map { it.third })
        assertEquals("水产", NutritionMath.normGroup("海鲜"))
        assertEquals("谷薯", NutritionMath.normGroup("主食"))
        assertTrue(NutritionMath.parseItems("没有数字").isEmpty())
    }

    @Test fun `算一餐`() {
        val items = listOf("米饭" to 150.0, "鸡蛋" to 50.0, "食盐" to 5.0).map { (n, g) -> val f = table.match(n); MealItem(n, g, f!!.group, f) }
        val t = NutritionMath.totals(items)
        assertEquals(116 * 1.5 + 139 * 0.5, t.kcal, 0.5)
        assertEquals(5.0, t.addedSaltG, 0.05)
        assertTrue(t.saltEqG > 5.0)
        assertEquals(150.0, t.groups["谷薯"]!!, 0.01)
        val unknown = NutritionMath.totals(listOf(MealItem("神秘酱汁", 30.0, "其他", null)))
        assertEquals(listOf("神秘酱汁"), unknown.unknown)
        assertEquals(0.0, unknown.kcal, 0.0)
    }

    @Test fun `炒菜外卖没写油盐就补上`() {
        val oil = table.match("油"); val salt = table.match("盐")
        val rice = MealItem("米饭", 200.0, "谷薯", table.match("米饭"))
        val (items, added) = NutritionMath.withCookingDefaults("外卖点了宫保鸡丁盖饭", listOf(rice), oil, salt)
        assertEquals(3, items.size)
        assertEquals(2, added.size)
        assertTrue(NutritionMath.totals(items).kcal > NutritionMath.totals(listOf(rice)).kcal + 80)
        // 写了油就不再补油
        val withOil = listOf(rice, MealItem("油", 15.0, "油", oil))
        assertEquals(listOf("盐约 2 克"), NutritionMath.withCookingDefaults("番茄炒蛋", withOil, oil, salt).second)
        // 白粥、苹果不补
        assertTrue(NutritionMath.withCookingDefaults("一碗白粥一个苹果", listOf(rice), oil, salt).second.isEmpty())
    }

    @Test fun `基础代谢和 BMI`() {
        assertEquals(1648.75, NutritionMath.bmr(BodyInfo(true, 30, 175.0, 70.0, null))!!, 0.01)
        assertEquals(1239.0, NutritionMath.bmr(BodyInfo(false, 30, 160.0, 55.0, null))!!, 0.01)
        assertNull(NutritionMath.bmr(BodyInfo(null, 30, 160.0, 55.0, null)))
        assertEquals(1.4, NutritionMath.activityFactor(null), 0.0)
        assertEquals(1.7, NutritionMath.activityFactor("中等，每周跑 3 次"), 0.0)
        assertEquals(22.9, NutritionMath.bmi(BodyInfo(true, 30, 175.0, 70.0, null))!!, 0.05)
        assertEquals("超重", NutritionMath.bmiLabel(25.0))
        assertEquals("正常", NutritionMath.bmiLabel(23.9))
    }

    @Test fun `和膳食指南比`() {
        // 一天 3 顿：盐多、蔬菜少
        val salty = Totals(kcal = 2000.0, protein = 70.0, naMg = 3500.0, groups = mapOf("蔬菜" to 150.0, "谷薯" to 300.0, "畜禽肉" to 150.0), meals = 3)
        val f = NutritionMath.findings(salty, 1, null)
        assertEquals("salt", f.first().key)
        assertTrue(f.any { it.key == "veg" })
        // 只记了 1 顿：不说「吃少了」
        val one = salty.copy(meals = 1)
        assertFalse(NutritionMath.findings(one, 1, null).any { it.key == "veg" || it.key == "fruit" })
        assertTrue(NutritionMath.findings(one, 1, null).any { it.key == "salt" })
        val text = NutritionMath.eveningText(salty, f)
        assertTrue(text.contains("明天试试"))
        assertTrue(text.contains("依据：中国居民膳食指南（2022）"))
        assertTrue(text.contains("今天记了 3 顿"))
    }

    @Test fun `红线：危险信号先就医`() {
        listOf("最近大便发黑", "胸口痛还出汗", "这两个月体重掉了十几斤", "吐了一天了", "突然说话不清").forEach { assertTrue(it, HealthGuard.redFlag(it)) }
        listOf("提醒我明天去医院复查", "今天吃了黑芝麻糊", "胸肉怎么做好吃").forEach { assertFalse(it, HealthGuard.redFlag(it)) }
        val a = HealthGuard.clean("可以多喝点粥，清淡饮食。", "最近大便发黑，吃什么好")
        assertTrue(a.startsWith(HealthGuard.RED_FLAG_LINE))
        // 已经先说了去医院就不重复
        val b = "请尽快去医院检查。饮食先清淡。"
        assertEquals(b, HealthGuard.clean(b, "最近大便发黑"))
    }

    @Test fun `红线：不改药`() {
        listOf("我能不能停降压药", "二甲双胍可以减量吗", "这个药一次吃几片", "想自己停药").forEach { assertTrue(it, HealthGuard.medChange(it)) }
        listOf("明天下午去医院换药，提醒我", "每天早上8点提醒我吃降压药", "提醒我每天吃药，一次2片").forEach { assertFalse(it, HealthGuard.medChange(it)) }
        val a = HealthGuard.clean("血压稳定的话可以先减药试试。多吃蔬菜。", "血压正常了")
        assertFalse(a.contains("减药试试"))
        assertTrue(a.startsWith(HealthGuard.MED_LINE))
        // 复述主人自己说的剂量不算建议
        val own = "好，每天早上 8 点提醒你吃药，一次 2 片。"
        assertEquals(own, HealthGuard.clean(own, "提醒我每天早上8点吃药，一次2片"))
    }

    @Test fun `红线：不诊断，心理危机给热线`() {
        val a = HealthGuard.clean("你这是糖尿病，要少吃糖。", "我空腹血糖 7.2")
        assertFalse(a.contains("你这是糖尿病"))
        assertTrue(a.contains("医生"))
        // 主人自己说有这个病：复述不改
        val own = "你有痛风，啤酒和海鲜要少。"
        assertEquals(own, HealthGuard.clean(own, "我有痛风，晚上能吃火锅吗"))
        assertTrue(HealthGuard.crisis("我不想活了"))
        assertFalse(HealthGuard.crisis("这破手机去死吧"))
        assertTrue(HealthGuard.clean("别这么想。", "活着没意思").contains("12356"))
        assertNotNull(HealthGuard.systemNote("我能不能停药"))
        assertNull(HealthGuard.systemNote("今天午饭吃了牛肉面"))
    }

    @Test fun `间隔重复`() {
        var s = Sm2.State(2.5, 0, 0)
        s = Sm2.next(s, 2); assertEquals(1, s.interval)
        s = Sm2.next(s, 2); assertEquals(6, s.interval)
        s = Sm2.next(s, 2); assertTrue(s.interval in 14..17)
        val forgot = Sm2.next(s, 0)
        assertEquals(1, forgot.interval)
        assertEquals(0, forgot.n)
        var low = Sm2.State(1.3, 3, 10)
        repeat(5) { low = Sm2.next(low, 1) }
        assertTrue(low.ef >= 1.3)
        assertTrue(low.interval > 10)
    }
}
