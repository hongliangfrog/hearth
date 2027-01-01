package com.hearth.feature.chat

import com.hearth.core.model.ActionCard
import com.hearth.core.model.ResultCardDto

/*
 * 结果卡（需求 11.3、11.4）在界面上的纯逻辑：去重、可操作键、要不要渲染。
 * 单独成文件，便于 JUnit 覆盖（不依赖 Compose）。
 */

/** 已办条目的界面键：有日志 ID 才能撤销，用「u:<日志ID>」。 */
fun doneKey(item: ResultCardDto.DoneItem): String? = item.undo?.let { "u:$it" }

/** 等你决定条目的界面键：待确认用「p:<编号>」，决定题用「m:<事务ID>」。 */
fun decideKey(item: ResultCardDto.DecideItem): String? =
    item.pendingId?.let { "p:$it" } ?: item.matterId?.let { "m:$it" }

/** 去重结果：卡本身（去掉重复项）+ 已经被卡展示过的 ActionCard 标识。 */
data class CardDedupe(val card: ResultCardDto, val hiddenActions: Set<String>)

/**
 * 同一件事如果在结果卡里已经展示过，就不再在动作卡里重复一遍（结果卡是主展示位）。
 * 卡内部也去重：同一个日志 ID / 同一个待确认编号只留第一次，标题相同的已办项只留一条。
 */
fun dedupeDone(card: ResultCardDto, actionCards: List<ActionCard>): CardDedupe {
    val seenDone = mutableSetOf<String>()
    val done = card.done.filter { item ->
        val key = doneKey(item) ?: "t:${item.kind}:${item.title}"
        seenDone.add(key)
    }
    val seenDecide = mutableSetOf<String>()
    val decide = card.decide.filter { item ->
        val key = decideKey(item) ?: "t:${item.title}"
        seenDecide.add(key)
    }
    // 卡里展示过的撤销日志与待确认编号：动作卡据此隐藏自己那几行
    val hidden = buildSet {
        done.mapNotNullTo(this) { doneKey(it) }
        decide.mapNotNullTo(this) { decideKey(it) }
    }
    val next = card.copy(done = done, decide = decide)
    // 动作卡与结果卡指向同一件事时以结果卡为准；这里只回传标识，由界面过滤动作卡
    val overlap = hidden + actionCards.mapNotNull { c ->
        when {
            c.undo != null && hidden.contains("u:${c.undo}") -> "u:${c.undo}"
            c.pendingId != null && hidden.contains("p:${c.pendingId}") -> "p:${c.pendingId}"
            else -> null
        }
    }
    return CardDedupe(next, overlap)
}

/** 动作卡在界面上的可操作键：与结果卡的命名一致（u:日志 / p:待确认编号）。 */
fun actionKey(card: ActionCard): String? = card.undo?.let { "u:$it" } ?: card.pendingId?.let { "p:$it" }

/**
 * 过滤掉结果卡已经展示过的动作卡行，同时保留原来的下标：
 * ViewModel 里的撤销 / 确认状态按下标回写，下标错了就会改到别的卡上。
 */
fun <T> keepVisibleActions(states: List<T>, keyOf: (T) -> String?, hidden: Set<String>): List<Pair<Int, T>> =
    // withIndex() 给的是 IndexedValue，不转成 Pair 就与声明的返回类型对不上（编译器直接报错）
    states.withIndex()
        .filterNot { (_, s) -> keyOf(s)?.let { hidden.contains(it) } == true }
        .map { it.index to it.value }

/** 空卡不渲染；只有 issues 也算有内容（要如实说明没做成的事）。 */
fun shouldRender(card: ResultCardDto?): Boolean = card != null && !card.isEmpty

/** 「记忆已更新」那一行要显示的标题：本轮写进记忆的动作，去重后最多 2 条。 */
fun memoryUpdates(cards: List<ActionCard>, card: ResultCardDto?): List<String> {
    val fromActions = cards.filter { it.kind == "memory" }.map { it.title }
    val fromResult = card?.done.orEmpty().filter { it.kind == "memory" }.map { it.title }
    return (fromActions + fromResult).filter { it.isNotBlank() }.distinct().take(2)
}
