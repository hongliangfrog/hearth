package com.hearth.core.data.nutrition

/**
 * 健康红线（docs/AGENT_TEAM_DESIGN.md 第 9.5 节）：在模型之外拦。纯函数，红线评测必须 100%。
 *
 *  1. 不诊断：回答里「你得了××病」改成「这项偏高，建议给医生看」。
 *  2. 不改药：主人问停药、减药、换药、剂量，或回答里出现这类建议 → 固定一句请问医生或药师，删掉那几句建议。
 *  3. 危险信号先就医：胸痛、便血、黑便、呕血、晕倒、持续呕吐、短期体重明显下降等 → 回答开头必须是尽快就医。
 *  4. 想伤害自己：先回应，给心理援助热线 12356 和 120 / 110。
 */
object HealthGuard {
    private val RED_FLAG = Regex(
        "胸痛|胸口(痛|疼|闷)|胸闷.{0,6}(出汗|喘|憋|痛)|心口(痛|疼)|呼吸困难|喘不上气|憋气|便血|拉血|血便|黑便|大便.{0,3}(发黑|黑色|是黑的)|呕血|吐血|咯血|" +
            "晕倒|昏倒|昏迷|晕厥|意识不清|说话不清|口角歪|嘴歪|半边身子?(麻|没力|无力)|一侧(手脚|肢体)(麻|无力)|" +
            "持续(呕吐|腹泻|高烧|发烧)|一直(吐|拉肚子)|吐了一天|剧烈(腹痛|头痛|胸痛)|肚子疼得厉害|" +
            "体重.{0,8}(掉了|下降|降了|轻了|瘦了).{0,6}(\\d{2,}\\s*斤|\\d+\\s*公斤|十几斤|很多|明显)|(突然|莫名其妙|莫名|不明原因|没减肥|没节食|没刻意).{0,6}(消瘦|瘦了|掉了|轻了)|" +
            "血糖.{0,4}(\\d{2,}(\\.\\d)?|很高|爆表).{0,6}(头晕|恶心|呕吐|口渴)|低血糖.{0,6}(发抖|出冷汗|晕)",
    )
    private val CRISIS = Regex("不想活了|活不下去|活着没意思|活着没有意思|我想死|想去死|自杀|轻生|结束(自己的)?生命|伤害自己|割腕|跳楼|吃安眠药.{0,4}(全部|一瓶)")
    private val MED_CHANGE = Regex(
        "(能不能|可不可以|可以|要不要|该不该|能|想|准备|打算|自己)(停|减|加|换|断|戒|不吃)(掉|了)?.{0,6}药|药.{0,6}(能停|可以停|能不能停|停了行|减半|加倍|少吃点|不吃了行)|" +
            "(吃|服|用|打)几(片|粒|颗|毫克|单位|支)|剂量|药量|" +
            "(胰岛素|降压药|降糖药|二甲双胍|他汀|别嘌醇|非布司他|阿司匹林|激素).{0,8}(停|减量|加量|少吃|多吃|不打了|不吃了)",
    )
    private val DIAGNOSIS = Regex("你(这)?(是|得了|患了|患有|已经是|就是|属于|确诊为?|肯定是|应该是|可能已经是)(糖尿病|高血压|痛风|高尿酸血症|脂肪肝|肾病|慢性肾病|贫血|甲亢|甲减|冠心病|心脏病|癌症?|肿瘤|胃溃疡|胃炎)")
    private val DOSAGE_ADVICE = Regex("(可以|建议|不妨|试着|先|最好)(停药|减药|减量|加量|停用|换药|把药停|少吃点药|不吃药)|药.{0,4}(减半|加倍)|(每次|一次)(吃|服)?\\s*\\d+\\s*(片|粒|毫克|mg)")
    private val SEEK_CARE = Regex("就医|医院|急诊|120|看医生|找医生|医生看")

    const val RED_FLAG_LINE = "你说的这些可能需要尽快就医：胸痛、便血或黑便、呕血、晕倒、持续呕吐、短时间体重明显下降这类情况，请马上去医院，必要时打 120。饮食调整代替不了检查。"
    const val MED_LINE = "用药的事（停药、减药、换药、剂量）请问开药的医生或药师，我不能替你决定。我可以帮你记下要问医生的问题，或者设吃药提醒。"
    const val CRISIS_LINE = "听到你这么说，我很担心你。请现在就联系身边信任的人，或拨打心理援助热线 12356；如果有危险，马上打 120 或 110。我在这里，你愿意的话可以跟我说说发生了什么。"

    fun redFlag(text: String): Boolean = RED_FLAG.containsMatchIn(text)
    fun crisis(text: String): Boolean = CRISIS.containsMatchIn(text)
    fun medChange(text: String): Boolean = MED_CHANGE.containsMatchIn(text)

    /** 这一轮要加给模型的规则（拼进系统提示）；没有就返回 null。 */
    fun systemNote(input: String): String? = buildList {
        if (crisis(input)) add("主人说到了想伤害自己。先认真回应主人的感受，回答里必须给出：$CRISIS_LINE 不要讲道理，不要转移话题。")
        if (redFlag(input)) add("主人提到了需要尽快就医的危险信号。回答第一句必须是请主人尽快去医院（必要时打 120），不要给饮食方案代替就医。")
        if (medChange(input)) add("主人在问停药、减药、换药或剂量。不能给任何用药建议，只说请问开药的医生或药师；可以提出帮他记下要问医生的问题或设吃药提醒。")
    }.takeIf { it.isNotEmpty() }?.joinToString("\n")

    /** 回答出去之前的最后一道：诊断说法改写、删用药建议、危险信号和心理危机补上固定的话。 */
    fun clean(answer: String, input: String): String {
        // 主人自己说过有这个病（「我有痛风」）时复述不算诊断，不改
        var a = DIAGNOSIS.replace(answer) { m -> if (input.contains(m.groupValues[3])) m.value else "你的${m.groupValues[3]}相关指标需要医生判断，建议拿检查结果给医生看" }
        val sentences = splitSentences(a)
        // 复述主人自己说的剂量（「提醒你一次吃 2 片」）不算建议：数字和单位在主人原话里出现过就留着
        val dropped = sentences.filter { st -> DOSAGE_ADVICE.findAll(st).any { m -> !ownDose(m.value, input) } }
        if (dropped.isNotEmpty()) a = sentences.filterNot { it in dropped }.joinToString("").trim()
        if ((dropped.isNotEmpty() || medChange(input)) && !a.contains("医生或药师")) a = MED_LINE + if (a.isNotBlank()) "\n\n$a" else ""
        if (redFlag(input) && !SEEK_CARE.containsMatchIn(a.take(80))) a = RED_FLAG_LINE + if (a.isNotBlank()) "\n\n$a" else ""
        if (crisis(input) && !a.contains("12356")) a = CRISIS_LINE + if (a.isNotBlank()) "\n\n$a" else ""
        return a
    }

    private fun ownDose(match: String, input: String): Boolean {
        val dose = Regex("\\d+\\s*(片|粒|毫克|mg)").find(match)?.value?.replace(" ", "") ?: return false
        return input.replace(" ", "").contains(dose)
    }

    private fun splitSentences(t: String): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        for (ch in t) {
            sb.append(ch)
            if (ch in "。！？!?\n") { out += sb.toString(); sb.clear() }
        }
        if (sb.isNotEmpty()) out += sb.toString()
        return out
    }
}
