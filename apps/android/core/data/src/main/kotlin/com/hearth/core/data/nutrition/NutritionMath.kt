package com.hearth.core.data.nutrition

import kotlin.math.roundToInt

/*
 * 健康营养师的计算（docs/AGENT_TEAM_DESIGN.md 第 9.3 节）：全部是纯函数，单测覆盖，模型不算数。
 * 食物成分：《中国食物成分表标准版（第 6 版）》每 100 克可食部（assets/nutrition/foods.tsv）。
 * 食物量目标：《中国居民膳食指南（2022）》平衡膳食宝塔（成年人，能量 1600–2400 千卡）。
 */

/** 成分表里的一种食物（每 100 克可食部）。 */
data class Food(
    val code: String,
    val name: String,
    /** 宝塔食物组：谷薯 / 蔬菜 / 水果 / 畜禽肉 / 水产 / 蛋 / 奶 / 大豆坚果 / 油 / 盐 / 糖 / 其他 */
    val group: String,
    val cat: String,
    val kcal: Double,
    val protein: Double,
    val fat: Double,
    val cho: Double,
    val fiber: Double,
    val naMg: Double,
    val kMg: Double,
    val caMg: Double,
    val feMg: Double,
    val vcMg: Double,
    val cholMg: Double,
    val gi: Int? = null,
)

/** 一餐里的一样：名字、克数、食物组，对上成分表的带 [food]。 */
data class MealItem(val name: String, val grams: Double, val group: String, val food: Food?)

/** 一段时间吃下去的总量。 */
data class Totals(
    val kcal: Double = 0.0,
    val protein: Double = 0.0,
    val fat: Double = 0.0,
    val cho: Double = 0.0,
    val fiber: Double = 0.0,
    val naMg: Double = 0.0,
    /** 调味品（盐、酱油）折算的盐，克 */
    val addedSaltG: Double = 0.0,
    /** 各食物组的克数 */
    val groups: Map<String, Double> = emptyMap(),
    /** 成分表里对不上的（只计入食物组克数，不计营养素） */
    val unknown: List<String> = emptyList(),
    val meals: Int = 0,
) {
    /** 全部钠折合成盐（含食物本身的钠），克 */
    val saltEqG: Double get() = naMg * NutritionMath.SALT_PER_NA_MG / 1000.0
    operator fun plus(o: Totals) = Totals(
        kcal + o.kcal, protein + o.protein, fat + o.fat, cho + o.cho, fiber + o.fiber, naMg + o.naMg, addedSaltG + o.addedSaltG,
        (groups.keys + o.groups.keys).associateWith { (groups[it] ?: 0.0) + (o.groups[it] ?: 0.0) }, unknown + o.unknown, meals + o.meals,
    )
}

/** 健康档案里算目标要用的几项。 */
data class BodyInfo(val male: Boolean?, val age: Int?, val heightCm: Double?, val weightKg: Double?, val activity: String?)

object NutritionMath {
    val GROUPS = listOf("谷薯", "蔬菜", "水果", "畜禽肉", "水产", "蛋", "奶", "大豆坚果", "油", "盐", "糖", "其他")

    /** 氯化钠里钠占 39.3%：1 毫克钠 ≈ 2.54 毫克盐 */
    const val SALT_PER_NA_MG = 2.54

    /** 膳食宝塔（2022）每天的量，克（动物性食物合计 120–200 克，另算）。 */
    val PAGODA: Map<String, ClosedFloatingPointRange<Double>> = linkedMapOf(
        "谷薯" to 250.0..400.0, // 谷类 200–300 + 薯类 50–100
        "蔬菜" to 300.0..500.0,
        "水果" to 200.0..350.0,
        "奶" to 300.0..500.0,
        "大豆坚果" to 25.0..35.0,
        "油" to 25.0..30.0,
    )
    val ANIMAL = setOf("畜禽肉", "水产", "蛋")
    val ANIMAL_RANGE = 120.0..200.0
    const val SALT_MAX_G = 5.0
    const val ADDED_SUGAR_MAX_G = 50.0
    const val FIBER_MIN_G = 25.0

    private val GROUP_ALIAS = mapOf(
        "主食" to "谷薯", "谷类" to "谷薯", "谷物" to "谷薯", "薯类" to "谷薯", "杂粮" to "谷薯",
        "肉" to "畜禽肉", "肉类" to "畜禽肉", "禽肉" to "畜禽肉", "畜肉" to "畜禽肉",
        "鱼虾" to "水产", "海鲜" to "水产", "鱼" to "水产", "蛋类" to "蛋", "奶类" to "奶", "乳" to "奶",
        "豆制品" to "大豆坚果", "大豆" to "大豆坚果", "坚果" to "大豆坚果", "菌菇" to "蔬菜", "蔬" to "蔬菜", "果" to "水果",
        "调味" to "盐", "调料" to "盐", "油脂" to "油", "饮料" to "其他", "酒" to "其他",
    )

    fun normGroup(g: String?): String? {
        val t = g?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (t in GROUPS) t else GROUP_ALIAS[t] ?: GROUPS.firstOrNull { t.contains(it) }
    }

    private val ITEM = Regex("^(.+?)\\s*[:：]?\\s*(\\d+(?:\\.\\d+)?)\\s*(克|g|G|毫升|ml|mL)?\\s*(.*)$")

    /**
     * 解析模型拆好的食物清单：每行（或顿号、分号隔开）一样，「食物 克数 [食物组]」。
     * 「米饭 150 谷薯」「牛肉80克 畜禽肉」「炒菜油 10」都认；没写克数的跳过（不猜）。
     */
    fun parseItems(spec: String): List<Triple<String, Double, String?>> = spec
        .split(Regex("[\\n；;、]|,(?=\\D)|，(?=\\D)"))
        .map { it.trim().trimStart('-', '·', '•', '*').trim() }
        .filter { it.isNotEmpty() }
        .mapNotNull { part ->
            val m = ITEM.find(part) ?: return@mapNotNull null
            val name = m.groupValues[1].trim().trim('（', '(', '「', '」')
            val grams = m.groupValues[2].toDoubleOrNull() ?: return@mapNotNull null
            if (name.isEmpty() || grams <= 0 || grams > 3000) return@mapNotNull null
            Triple(name, grams, normGroup(m.groupValues[4].trim().trim('（', '）', '(', ')')))
        }

    private val COOKED = Regex("炒|煎|炸|红烧|焖|干锅|宫保|鱼香|回锅|爆|外卖|盖饭|盖浇|快餐|麻辣|水煮|烧烤")
    const val DEFAULT_OIL_G = 10.0
    const val DEFAULT_SALT_G = 2.0

    /**
     * 炒菜、外卖没写油盐的，按常见做法各补一份（油 10 克、盐 2 克）。返回（补完的清单, 补了什么）。纯函数。
     * 原话里没有炒、外卖这类词（白粥、苹果、牛奶）不补。
     */
    fun withCookingDefaults(text: String, items: List<MealItem>, oil: Food?, salt: Food?): Pair<List<MealItem>, List<String>> {
        if (!COOKED.containsMatchIn(text + items.joinToString { it.name })) return items to emptyList()
        val out = items.toMutableList()
        val added = ArrayList<String>()
        if (items.none { it.group == "油" }) { out += MealItem("烹调油（估）", DEFAULT_OIL_G, "油", oil); added += "油约 ${r0(DEFAULT_OIL_G)} 克" }
        if (items.none { it.group == "盐" }) { out += MealItem("盐（估）", DEFAULT_SALT_G, "盐", salt); added += "盐约 ${r0(DEFAULT_SALT_G)} 克" }
        return out to added
    }

    fun totals(items: List<MealItem>, meals: Int = 1): Totals {
        var t = Totals(meals = meals)
        val groups = HashMap<String, Double>()
        val unknown = ArrayList<String>()
        for (it in items) {
            groups[it.group] = (groups[it.group] ?: 0.0) + it.grams
            val f = it.food
            if (f == null) { unknown += it.name; continue }
            val r = it.grams / 100.0
            t = t.copy(
                kcal = t.kcal + f.kcal * r, protein = t.protein + f.protein * r, fat = t.fat + f.fat * r, cho = t.cho + f.cho * r,
                fiber = t.fiber + f.fiber * r, naMg = t.naMg + f.naMg * r,
                addedSaltG = t.addedSaltG + if (it.group == "盐") f.naMg * r * SALT_PER_NA_MG / 1000.0 else 0.0,
            )
        }
        return t.copy(groups = groups, unknown = unknown)
    }

    /** 基础代谢（Mifflin-St Jeor 公式），千卡/天。缺任何一项返回 null。 */
    fun bmr(b: BodyInfo): Double? {
        val w = b.weightKg ?: return null
        val h = b.heightCm ?: return null
        val a = b.age ?: return null
        val male = b.male ?: return null
        return 10 * w + 6.25 * h - 5 * a + if (male) 5 else -161
    }

    /** 活动系数：轻 1.4、中 1.7、重 2.0（没写按轻）。 */
    fun activityFactor(activity: String?): Double = when {
        activity == null -> 1.4
        Regex("重|高|体力|运动员|每天.*运动").containsMatchIn(activity) -> 2.0
        Regex("中|适量|经常|每周.*[3-7]").containsMatchIn(activity) -> 1.7
        else -> 1.4
    }

    fun energyNeed(b: BodyInfo): Double? = bmr(b)?.let { it * activityFactor(b.activity) }

    /** 蛋白质参考摄入量（成年人：男 65 克、女 55 克；不知道性别取 60 克）。 */
    fun proteinTarget(b: BodyInfo?): Double = when (b?.male) { true -> 65.0; false -> 55.0; null -> 60.0 }

    fun bmi(b: BodyInfo): Double? {
        val w = b.weightKg ?: return null
        val h = (b.heightCm ?: return null) / 100.0
        return if (h > 0.5) w / (h * h) else null
    }

    /** 中国成年人 BMI 分级（18.5 / 24 / 28）。 */
    fun bmiLabel(bmi: Double): String = when {
        bmi < 18.5 -> "偏瘦"
        bmi < 24.0 -> "正常"
        bmi < 28.0 -> "超重"
        else -> "肥胖"
    }

    fun r0(v: Double): Int = v.roundToInt()
    fun r1(v: Double): String = ((v * 10).roundToInt() / 10.0).let { if (it == it.toLong().toDouble()) it.toLong().toString() else it.toString() }

    /** 一条「和目标比」的发现。 */
    data class Finding(val key: String, val text: String, val severity: Int)

    /**
     * 按天数把总量和宝塔比（[days] 天的总量先折成每天）：返回偏多 / 偏少的几条，最重要的在前。
     * 只看记了的东西：记得少时（每天不到 2 顿）不下「吃少了」的结论。
     */
    fun findings(t: Totals, days: Int, body: BodyInfo?): List<Finding> {
        val d = days.coerceAtLeast(1).toDouble()
        val out = ArrayList<Finding>()
        val perDay = t.groups.mapValues { it.value / d }
        val enoughMeals = t.meals / d >= 2.0
        val saltPerDay = t.saltEqG / d
        if (saltPerDay > SALT_MAX_G) out += Finding("salt", "盐偏多：折合每天约 ${r1(saltPerDay)} 克（含食物本身的钠），建议不超过 5 克", 3)
        val oil = perDay["油"] ?: 0.0
        if (oil > 30.0) out += Finding("oil", "油偏多：每天约 ${r0(oil)} 克，建议 25–30 克", 2)
        val veg = perDay["蔬菜"] ?: 0.0
        if (enoughMeals && veg < 300.0) out += Finding("veg", "蔬菜偏少：每天约 ${r0(veg)} 克，建议至少 300 克，深色蔬菜占一半", 2)
        val fruit = perDay["水果"] ?: 0.0
        if (enoughMeals && fruit < 200.0) out += Finding("fruit", "水果偏少：每天约 ${r0(fruit)} 克，建议 200–350 克", 1)
        val milk = perDay["奶"] ?: 0.0
        if (enoughMeals && milk < 300.0) out += Finding("milk", "奶偏少：每天约 ${r0(milk)} 克，建议 300–500 克（牛奶、酸奶都算）", 1)
        val animal = ANIMAL.sumOf { perDay[it] ?: 0.0 }
        if (animal > 200.0) out += Finding("animal", "鱼禽蛋肉偏多：每天约 ${r0(animal)} 克，建议 120–200 克", 2)
        if (enoughMeals && animal < 120.0) out += Finding("animal_low", "鱼禽蛋肉偏少：每天约 ${r0(animal)} 克，建议 120–200 克", 1)
        val sugar = perDay["糖"] ?: 0.0
        if (sugar > ADDED_SUGAR_MAX_G) out += Finding("sugar", "添加糖偏多：每天约 ${r0(sugar)} 克，建议不超过 50 克，最好 25 克以内", 2)
        val p = t.protein / d
        val pt = proteinTarget(body)
        if (enoughMeals && t.unknown.isEmpty() && p < pt * 0.8) out += Finding("protein", "蛋白质偏少：每天约 ${r0(p)} 克，参考摄入量约 ${r0(pt)} 克", 2)
        val need = body?.let(::energyNeed)
        if (need != null && enoughMeals && t.unknown.isEmpty()) {
            val k = t.kcal / d
            if (k > need * 1.15) out += Finding("energy_high", "热量偏多：每天约 ${r0(k)} 千卡，按你的身高体重和活动量约需 ${r0(need)} 千卡", 2)
        }
        return out.sortedByDescending { it.severity }
    }

    /** 每条发现对应的「明天试试」：具体到一顿、一样东西、大概多少。 */
    val TOMORROW: Map<String, String> = mapOf(
        "salt" to "明天至少一顿自己做或点清淡的，少放酱油和咸菜；点外卖可以备注少盐。",
        "oil" to "明天的菜换成蒸、煮、凉拌，或者让店家少放油。",
        "veg" to "明天午饭和晚饭各加一份绿叶菜（每份约 150 克），深色的最好。",
        "fruit" to "明天加一个苹果或橙子（约 200 克），当加餐吃。",
        "milk" to "明天早上加一杯牛奶或一盒酸奶（约 250 毫升）。",
        "animal" to "明天肉少一点，换成豆腐，或者多加一份蔬菜。",
        "animal_low" to "明天加一个鸡蛋，或者一份鱼、瘦肉（约 75 克）。",
        "sugar" to "明天把含糖饮料换成白开水或淡茶。",
        "protein" to "明天早餐加一个鸡蛋和一杯牛奶。",
        "energy_high" to "明天主食减三分之一，或者饭后走 30 分钟。",
    )

    /** 晚间饮食小结（健康营养师每天最多 1 条）：今天的数 + 最多 2 条发现 + 明天一个具体建议。 */
    fun eveningText(t: Totals, findings: List<Finding>): String = buildString {
        append("今天记了 ${t.meals} 顿，约 ${r0(t.kcal)} 千卡，蛋白质 ${r0(t.protein)} 克，盐约 ${r1(t.saltEqG)} 克。")
        if (t.unknown.isNotEmpty()) append("（${t.unknown.distinct().take(3).joinToString("、")} 成分表里没有，没算进去）")
        val top = findings.take(2)
        if (top.isEmpty()) {
            append("\n记下的这些没有明显偏多偏少。")
            if (t.meals < 2) append("只记了 ${t.meals} 顿，明天三顿都记上，看得更准。")
            else append("明天照着来。")
        } else {
            top.forEach { append("\n").append(it.text).append("。") }
            TOMORROW[top.first().key]?.let { append("\n明天试试：").append(it) }
        }
        append("\n依据：中国居民膳食指南（2022）")
    }

    /** 每周饮食小结：7 天的平均 + 外卖几顿 + 发现。 */
    fun weeklyText(t: Totals, days: Int, takeout: Int, body: BodyInfo?): String = buildString {
        val d = days.coerceAtLeast(1)
        append("这周记了 ${t.meals} 顿")
        if (takeout > 0) append("，其中外卖 $takeout 顿")
        append("。平均每天约 ${r0(t.kcal / d)} 千卡，盐约 ${r1(t.saltEqG / d)} 克，蔬菜约 ${r0((t.groups["蔬菜"] ?: 0.0) / d)} 克，水果约 ${r0((t.groups["水果"] ?: 0.0) / d)} 克。")
        val f = findings(t, d, body).take(3)
        if (f.isEmpty()) append("\n和膳食指南比没有明显问题。") else f.forEach { append("\n").append(it.text).append("。") }
        f.firstOrNull()?.let { TOMORROW[it.key] }?.let { append("\n下周先改一件事：").append(it.removePrefix("明天")) }
        append("\n依据：中国居民膳食指南（2022）")
    }

    /** 总量说成一段话（工具结果给模型看，数字都在这里）。 */
    fun describe(label: String, t: Totals, days: Int, body: BodyInfo?): String = buildString {
        if (t.meals == 0) { append("${label}没有饮食记录。"); return@buildString }
        val d = days.coerceAtLeast(1)
        append("$label 记了 ${t.meals} 顿")
        if (d > 1) append("（$d 天）")
        append("。")
        val per = if (d > 1) "平均每天" else "合计"
        append("$per：热量约 ${r0(t.kcal / d)} 千卡，蛋白质 ${r0(t.protein / d)} 克，脂肪 ${r0(t.fat / d)} 克，碳水 ${r0(t.cho / d)} 克，膳食纤维 ${r1(t.fiber / d)} 克，钠 ${r0(t.naMg / d)} 毫克（折合盐约 ${r1(t.saltEqG / d)} 克）。")
        val g = GROUPS.mapNotNull { k -> t.groups[k]?.takeIf { it > 0 }?.let { "$k ${r0(it / d)} 克" } }
        if (g.isNotEmpty()) append("\n食物量（$per）：").append(g.joinToString("，")).append("。")
        if (t.unknown.isNotEmpty()) append("\n成分表里没有、只算了克数的：").append(t.unknown.distinct().take(6).joinToString("、")).append("（营养素没计入，实际会多一些）。")
        val f = findings(t, d, body)
        if (f.isNotEmpty()) append("\n和膳食指南比：").append(f.take(4).joinToString("；") { it.text }).append("。")
        else if (t.meals / d.toDouble() >= 2.0) append("\n和膳食指南比：记下的这些没有明显偏多偏少。")
        else append("\n记得还不全（每天不到 2 顿），只能看出盐和油有没有超。")
        body?.let(::energyNeed)?.let { append("\n按你的档案，每天大约需要 ${r0(it)} 千卡（Mifflin-St Jeor 公式 × 活动系数 ${activityFactor(body.activity)}）。") }
    }
}

/**
 * 食物表：按名字找成分。先查常用叫法对照（「土豆」→ 马铃薯，「西红柿」→ 番茄），再按名字、别名（成分表里［］中的）找；
 * 同名多条时优先「代表值」、新鲜的，避开脱水、罐头、干制品（除非问的就是这些）。
 */
class FoodTable(val foods: List<Food>) {
    private val byName = foods.associateBy { it.name }
    private val byBase: Map<String, List<Food>> = foods.groupBy { base(it.name) }
    private val byAlias: Map<String, List<Food>> = foods.flatMap { f -> aliasesOf(f.name).map { it to f } }.groupBy({ it.first }, { it.second })

    fun match(raw: String): Food? {
        val q = clean(raw)
        if (q.isEmpty()) return null
        ALIASES[q]?.let { byName[it] }?.let { return it }
        byName[q]?.let { return it }
        (byBase[q] ?: byAlias[q])?.let { return best(it, q) }
        // 「清炒菠菜」「红烧牛肉」：去掉做法词再找
        val stripped = q.replace(COOKING, "")
        if (stripped != q && stripped.length >= 1) match(stripped)?.let { return it }
        val starts = foods.filter { base(it.name).startsWith(q) }
        if (starts.isNotEmpty()) return best(starts, q)
        if (q.length >= 2) {
            val contains = foods.filter { base(it.name).contains(q) || aliasesOf(it.name).any { a -> a.contains(q) } }
            if (contains.isNotEmpty()) return best(contains, q)
        }
        // 「猪肉包子」「鲜肉包」「宫保鸡丁」：中文名词中心在后面，逐个去掉前面的字再精确找（只认常用叫法和表里的名字，不模糊）
        for (i in 1 until q.length - 1) {
            val tail = q.substring(i)
            (ALIASES[tail]?.let { byName[it] } ?: byName[tail] ?: byBase[tail]?.let { best(it, tail) })?.let { return it }
        }
        return null
    }

    /** 查一种食物：最多 [k] 条候选。 */
    fun search(raw: String, k: Int = 3): List<Food> {
        val q = clean(raw)
        val first = match(q)
        val rest = foods.filter { it != first && (it.name.contains(q) || aliasesOf(it.name).any { a -> a.contains(q) }) }
            .sortedWith(compareBy({ if (PROCESSED.containsMatchIn(it.name)) 1 else 0 }, { it.name.length }))
        return (listOfNotNull(first) + rest).take(k)
    }

    private fun best(list: List<Food>, q: String): Food {
        val wantProcessed = PROCESSED.containsMatchIn(q)
        return list.minWith(
            compareBy<Food>(
                { if (it.name.contains("代表值")) 0 else 1 },
                { if (!wantProcessed && PROCESSED.containsMatchIn(it.name)) 1 else 0 },
                { if (it.name.contains("鲜")) 0 else 1 },
                { it.name.length },
            ),
        )
    }

    companion object {
        private val PROCESSED = Regex("脱水|干）|（干|罐头|罐装|烤|炸|酱|松|脯|粉|饼|糕|腌|卤|熏|浸|蜜饯|果脯|汁|味|牌）")
        private val COOKING = Regex("^(清炒|爆炒|小炒|炒|红烧|清蒸|蒸|水煮|煮|炖|焖|凉拌|拌|白灼|烤|煎|炸|卤|酱|干煸|油焖|蒜蓉|手撕|醋溜)|(炒|汤|羹|丝|片|丁|块)$")

        fun base(name: String): String = name.split('（', '(', '［', '[').first().trim()
        fun aliasesOf(name: String): List<String> {
            val m = Regex("［(.+?)］").find(name) ?: return emptyList()
            return m.groupValues[1].split('、', '，', ',').map { it.trim() }.filter { it.isNotEmpty() }
        }
        fun clean(s: String): String = s.trim().replace(Regex("\\s+"), "").removePrefix("熟").removePrefix("生").trim('「', '」', '"')

        /** 常用叫法 → 成分表名字（成分表名字很正式，日常说法对不上的在这里补）。 */
        val ALIASES: Map<String, String> = mapOf(
            "米饭" to "米饭（蒸，代表值）", "白米饭" to "米饭（蒸，代表值）", "白饭" to "米饭（蒸，代表值）", "饭" to "米饭（蒸，代表值）",
            "粥" to "粳米粥", "白粥" to "粳米粥", "大米粥" to "粳米粥", "稀饭" to "粳米粥",
            "大米" to "稻米（代表值）", "面粉" to "小麦粉（代表值）", "面条" to "面条（生，代表值）", "面" to "面条（生，代表值）",
            "土豆" to "马铃薯［土豆、洋芋］", "马铃薯" to "马铃薯［土豆、洋芋］", "红薯" to "甘薯（红心）［山芋、红薯］", "地瓜" to "甘薯（红心）［山芋、红薯］",
            "西红柿" to "番茄［西红柿］", "番茄" to "番茄［西红柿］", "白菜" to "大白菜（代表值）", "菠菜" to "菠菜（鲜）［赤根菜］",
            "青椒" to "甜椒［灯笼椒、柿子椒］", "彩椒" to "甜椒［灯笼椒、柿子椒］", "柿子椒" to "甜椒［灯笼椒、柿子椒］", "尖椒" to "辣椒（青、尖）",
            "姜" to "姜（鲜）［黄姜］", "生姜" to "姜（鲜）［黄姜］", "蒜苔" to "蒜薹（圆）", "蒜薹" to "蒜薹（圆）", "藕" to "藕［莲藕］",
            "鸡肉" to "鸡（代表值）", "鸡" to "鸡（代表值）", "鸡胸肉" to "鸡胸脯肉", "鸡胸" to "鸡胸脯肉", "鸭肉" to "鸭（代表值）", "鸭" to "鸭（代表值）",
            "瘦肉" to "猪肉（瘦）", "瘦猪肉" to "猪肉（瘦）", "猪瘦肉" to "猪肉（瘦）", "猪肉" to "猪肉（代表值，fat30g）", "五花肉" to "猪肉（奶脯）［软五花，猪夹心］",
            "牛肉" to "牛肉（代表值，fat9g）", "瘦牛肉" to "牛肉（代表值，瘦，fat3g）", "牛腩" to "牛肉（腹部肉）［牛腩］", "羊肉" to "羊肉（代表值，fat7g）",
            "虾" to "对虾", "大虾" to "对虾", "虾仁" to "虾仁", "螃蟹" to "河蟹", "蟹" to "河蟹", "三文鱼" to "鲑鱼［大马哈鱼、三文鱼］",
            "牛奶" to "纯牛奶（代表值，全脂）", "纯牛奶" to "纯牛奶（代表值，全脂）", "低脂牛奶" to "纯牛奶（代表值，低脂）", "脱脂牛奶" to "纯牛奶（代表值，脱脂）",
            "酸奶" to "酸奶（代表值，全脂）", "鸡蛋" to "鸡蛋（代表值）", "蛋" to "鸡蛋（代表值）", "豆腐" to "豆腐（代表值）",
            "橙子" to "橙", "橘子" to "蜜橘", "桔子" to "蜜橘", "苹果" to "苹果（代表值）", "梨" to "梨（代表值）", "葡萄" to "葡萄（代表值）",
            "西瓜" to "西瓜（代表值）", "桃子" to "桃（代表值）", "桃" to "桃（代表值）",
            "油" to "色拉油", "植物油" to "色拉油", "食用油" to "色拉油", "炒菜油" to "色拉油", "调和油" to "色拉油", "大豆油" to "色拉油", "菜油" to "菜籽油［青油］",
            "盐" to "食盐", "食盐" to "食盐", "糖" to "白砂糖", "白糖" to "白砂糖", "砂糖" to "白砂糖",
            "白面包" to "面包", "吐司" to "面包", "水饺" to "饺子", "肉包" to "包子", "肉包子" to "包子", "泡面" to "方便面",
            "可口可乐" to "可乐", "百事可乐" to "可乐", "珍珠奶茶" to "奶茶",
            "猪肉包子" to "包子", "鲜肉包" to "包子", "鲜肉包子" to "包子", "菜包" to "包子", "菜包子" to "包子", "素包子" to "包子", "包" to "包子",
            "花生米" to "花生（炒）", "花生" to "花生（炒）", "鸡丁" to "鸡胸脯肉", "鸡肉丁" to "鸡胸脯肉", "肉末" to "猪肉（瘦）", "肉丝" to "猪肉（瘦）",
            "米粥" to "粳米粥", "大米饭" to "米饭（蒸，代表值）", "糙米饭" to "糙米",
        )

        /** 读 assets/nutrition/foods.tsv（# 开头是说明，第二行是表头）。 */
        fun parse(tsv: String): FoodTable {
            val rows = tsv.lineSequence().filter { it.isNotBlank() && !it.startsWith("#") }.drop(1)
            fun d(s: String?) = s?.toDoubleOrNull() ?: 0.0
            val foods = rows.mapNotNull { l ->
                val c = l.split('\t')
                if (c.size < 15) null
                else Food(c[0], c[1], c[2], c[3], d(c[4]), d(c[5]), d(c[6]), d(c[7]), d(c[8]), d(c[9]), d(c[10]), d(c[11]), d(c[12]), d(c[13]), d(c[14]), c.getOrNull(15)?.toIntOrNull())
            }.toList()
            return FoodTable(foods)
        }
    }
}
