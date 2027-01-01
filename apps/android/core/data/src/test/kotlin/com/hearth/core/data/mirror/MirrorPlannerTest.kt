package com.hearth.core.data.mirror

import com.hearth.core.network.MirrorItemDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import kotlin.random.Random

/**
 * 对齐逻辑（需求 15.2）。最后一条是本机与服务端集合恒等的性质测试（Property 10 的 JUnit 版，伪随机固定种子）。
 */
class MirrorPlannerTest {

    private val now = 1_800_000_000_000L // 2027-01-15T08:00:00Z 之后，够远好写相对时间
    private val HOUR = 3_600_000L
    private val DAY = 86_400_000L

    private fun item(id: String, atMillis: Long, kind: String = "reminder", stage: String? = null) = MirrorItemDto(
        key = if (kind == "deadline") AlarmKeys.deadline(id, stage ?: "due") else AlarmKeys.reminder(id, iso(atMillis)),
        kind = kind,
        id = id,
        title = "t_$id",
        at = iso(atMillis),
        stage = stage,
    )

    private fun iso(ms: Long): String = Instant.ofEpochMilli(ms).toString()

    /** 把一次 plan 应用到「本机已排」表上——执行层就是照这个顺序做的。 */
    private fun apply(scheduled: MutableMap<String, Long>, plan: MirrorPlan) {
        (plan.cancel + plan.dropped).forEach { scheduled.remove(it) }
        (plan.add + plan.update).forEach { s -> scheduled[s.key] = requireNotNull(AlarmKeys.parseMillis(s.at)) }
    }

    @Test
    fun `服务端没有的键撤掉本机闹钟`() {
        // scheduled 的键必须用真实算出来的 AlarmKeys（带 rem: 前缀与时刻），
        // 直接写个“a”就与服务端条目的键永远对不上，整条会被当成“该撤”。
        val a = item("a", now + HOUR)
        val server = listOf(a)
        val scheduled = mutableMapOf(a.key to now + HOUR, "b" to now + DAY)
        val plan = MirrorPlanner.plan(server, scheduled, fired = emptySet(), nowMillis = now)
        assertEquals(listOf("b"), plan.cancel)
        assertEquals(emptyList<String>(), plan.dropped)
        assertTrue(plan.add.isEmpty())
        assertEquals(listOf(a.key), plan.keep)
    }

    @Test
    fun `时间变了算重排 不算新增`() {
        // 提醒的键里带了时刻（改时间就是换键 → 一撤一增）；截止节点的键按 stage 算，
        // 事务的 due 改了但 stage 还是 1d → 同一个键换了时刻，这才叫「重排」。
        val i = item("m1", now + 2 * HOUR, kind = "deadline", stage = "1d")
        val scheduled = mutableMapOf(i.key to now + HOUR)
        val plan = MirrorPlanner.plan(listOf(i), scheduled, emptySet(), now)
        assertEquals(1, plan.update.size)
        assertTrue(plan.add.isEmpty())
        assertEquals(i.at, plan.update.first().at)
        assertTrue(plan.cancel.isEmpty())
    }

    @Test
    fun `已经响过的键不再排 并且撤掉残留`() {
        val i = item("a", now + HOUR)
        val plan = MirrorPlanner.plan(listOf(i), mapOf(i.key to now + HOUR), fired = setOf(i.key), nowMillis = now)
        assertTrue(plan.add.isEmpty())
        assertEquals(listOf(i.key), plan.dropped)
        // cancel 里不该再出现它（dropped 已处理，且它仍在服务端清单里）
        assertFalse(plan.cancel.contains(i.key))
    }

    @Test
    fun `已经过去的条目不排 残留要撤`() {
        val past = item("a", now - 60_000)
        val plan = MirrorPlanner.plan(listOf(past), mapOf(past.key to now - 60_000), emptySet(), now)
        assertTrue(plan.add.isEmpty())
        assertEquals(listOf(past.key), plan.dropped)
    }

    @Test
    fun `时间认不出来的条目不排`() {
        val junk = MirrorItemDto(key = "rem:rem_j:后天", kind = "reminder", id = "rem_j", title = "x", at = "后天")
        val plan = MirrorPlanner.plan(listOf(junk), mapOf(junk.key to 1L), emptySet(), now)
        assertEquals(listOf(junk.key), plan.dropped)
        assertTrue(plan.add.isEmpty())
    }

    @Test
    fun `截止节点按 stage 建键`() {
        val items = listOf(item("m1", now + DAY, "deadline", "1d"), item("m1", now + 7 * DAY, "deadline", "7d"))
        assertEquals(setOf("mat:m1:1d", "mat:m1:7d"), items.map { it.key }.toSet())
        val plan = MirrorPlanner.plan(items, emptyMap(), emptySet(), now)
        assertEquals(2, plan.add.size)
    }

    @Test
    fun `空清单把本机全部撤干净`() {
        val plan = MirrorPlanner.plan(emptyList(), mapOf("x" to now + HOUR), emptySet(), now)
        assertEquals(listOf("x"), plan.cancel)
    }

    /**
     * Property 10：任意顺序的新增 / 改时间 / 删除 / 触发之后，
     * 本机闹钟集合必须等于「服务端未来且未触发」的键集合。固定种子，可复现。
     */
    @Test
    fun `随机增删改后本机集合等于服务端集合`() {
        val rnd = Random(20261007)
        val scheduled = mutableMapOf<String, Long>()
        val fired = mutableSetOf<String>()
        var server = List(6) { item("r$it", now + (it + 1) * HOUR) }

        repeat(200) {
            // 每轮随机扰动服务端：改一条的时间、删一条、加一条
            when (rnd.nextInt(3)) {
                0 -> if (server.isNotEmpty()) {
                    val i = rnd.nextInt(server.size)
                    server = server.toMutableList().apply { this[i] = item("r$i", now + (rnd.nextInt(48) + 1) * HOUR) }
                }
                1 -> if (server.isNotEmpty()) server = server.filterIndexed { idx, _ -> idx != rnd.nextInt(server.size) }
                else -> server = server + item("n${rnd.nextInt(1000)}", now + (rnd.nextInt(72) + 1) * HOUR)
            }
            // 偶尔让某条「已经响过」（清单可能已被删空，先判空）
            if (server.isNotEmpty() && rnd.nextInt(5) == 0) fired += server[rnd.nextInt(server.size)].key
            apply(scheduled, MirrorPlanner.plan(server, scheduled, fired, nowMillis = now))

            val want = server
                .mapNotNull { i -> AlarmKeys.parseMillis(i.at)?.let { i.key to it } }
                .filter { (_, at) -> at > now }
                .filter { (k, _) -> k !in fired }
                .map { it.first }
                .toSet()
            assertEquals("第 $it 轮没对齐", want, scheduled.keys)
        }
    }

    @Test
    fun `漏发检测按宽限期`() {
        val due = now - 6 * 60_000L
        val items = listOf(item("a", due), item("b", due))
        assertEquals(2, MissDetector.misses(items, emptySet(), now).size)
        assertEquals(listOf(items[1].key), MissDetector.misses(items, setOf(items[0].key), now).map { it.key })
        assertTrue(MissDetector.misses(listOf(item("c", now - 4 * 60_000L)), emptySet(), now).isEmpty())
        assertTrue(MissDetector.misses(listOf(item("c", now + HOUR)), emptySet(), now).isEmpty())
        // 宽限可以放宽（补发扫描用更长窗口）
        assertTrue(MissDetector.misses(listOf(item("d", now - 6 * 60_000L)), emptySet(), now, graceMs = 10 * 60_000L).isEmpty())
    }

    @Test
    fun `账本一致就不重排_所以冷启动那次必须把账本当空`() {
        // R15 真机测出的坑：重启 / force-stop / 厂商清理会把本应用的闹钟整批抹掉，
        // 系统侧一条不剩，本机账本却还写着「已排」。反例——账本照旧传给 plan：
        val a = item("m9", now + 2 * DAY, kind = "deadline", stage = "due")
        val stale = MirrorPlanner.plan(listOf(a), mapOf(a.key to now + 2 * DAY), emptySet(), now)
        assertTrue("账本一致时不该新增", stale.add.isEmpty() && stale.update.isEmpty())
        assertEquals(listOf(a.key), stale.keep)
        // 正解——进程第一次对齐把「已排」当空表，未来节点全部重排
        val cold = MirrorPlanner.plan(listOf(a), emptyMap(), emptySet(), now)
        assertEquals(listOf(a.key), cold.add.map { it.key })
        // 已经响过的那一声不补，免得重启后重放旧提醒
        assertTrue(MirrorPlanner.plan(listOf(a), emptyMap(), setOf(a.key), now).add.isEmpty())
        // 已经过去的节点也不补（归漏发统计管）
        val past = item("m8", now - HOUR, kind = "deadline", stage = "due")
        assertTrue(MirrorPlanner.plan(listOf(past), emptyMap(), emptySet(), now).add.isEmpty())
    }
}
