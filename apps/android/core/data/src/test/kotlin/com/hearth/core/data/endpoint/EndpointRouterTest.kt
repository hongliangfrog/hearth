package com.hearth.core.data.endpoint

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 端点路由的穷举表（docs/R05_PLAN.md W11.1，Property 6 / 需求 17.3）。
 *
 * 维度全乘一遍：3 档 pref × 家里可达 × 本机可达 × 是否同意 × 要不要家庭数据 × 家里出不出网 = 96 格。
 * 每一格都验两条不变式：
 *   一、隐私约束恒成立 —— 要用家庭数据又没同意时，绝不返回「会把内容送出网」的端点；
 *   二、不许静默失败 —— 要么给出端点，要么给一句能直接给主人看的原因。
 * 另外逐条钉住四条规则（指定家里不换本机、指定本机、自动先家里、纯闲聊不受限）。
 */
class EndpointRouterTest {

    private val booleans = listOf(false, true)

    /** 只写要改的维度，其余取默认值，测试表读起来像人话。 */
    private fun input(
        pref: RunLocation = RunLocation.Auto,
        consent: Boolean = false,
        homeReachable: Boolean = false,
        localReachable: Boolean = false,
        needsHouseholdData: Boolean = true,
        homeSendsToCloud: Boolean = false,
    ): RouteInput = RouteInput(
        pref = pref,
        cloudForHouseholdData = consent,
        homeReachable = homeReachable,
        localReachable = localReachable,
        needsHouseholdData = needsHouseholdData,
        homeSendsToCloud = homeSendsToCloud,
        localSendsToCloud = true, // 本机的模型在云端，这一维不参与组合
    )

    private val all: List<RouteInput> by lazy {
        buildList {
            for (pref in RunLocation.entries) {
                for (homeReachable in booleans) {
                    for (localReachable in booleans) {
                        for (consent in booleans) {
                            for (needs in booleans) {
                                for (homeCloud in booleans) {
                                    add(
                                        input(
                                            pref = pref,
                                            homeReachable = homeReachable,
                                            localReachable = localReachable,
                                            consent = consent,
                                            needsHouseholdData = needs,
                                            homeSendsToCloud = homeCloud,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun 全表是九十六格() {
        assertEquals(96, all.size)
    }

    @Test
    fun 隐私不变式在任何一格都成立() {
        for (i in all) {
            val r = route(i)
            if (i.needsHouseholdData && !i.cloudForHouseholdData && r is RouteResult.Use) {
                val sendsCloud = if (r.kind == EndpointKind.Local) i.localSendsToCloud else i.homeSendsToCloud
                assertTrue("这一格要把家庭数据送去云端却没同意：$i -> $r", !sendsCloud)
            }
        }
    }

    @Test
    fun 任何一格要么给出端点要么给出一句原因() {
        for (i in all) {
            when (val r = route(i)) {
                is RouteResult.Use -> Unit
                is RouteResult.Blocked -> assertTrue("这一格原因为空：$i", r.reason.isNotBlank())
            }
        }
    }

    @Test
    fun 规则一指定家里时家里连不上就如实说明绝不换到本机() {
        val r = route(input(pref = RunLocation.Home, homeReachable = false, localReachable = true))
        assertEquals(RouteResult.Blocked("连不上家里，你要的是只在家里办，所以没有发出这个问题"), r)
    }

    @Test
    fun 规则一家里可达就用家里() {
        assertEquals(RouteResult.Use(EndpointKind.Home), route(input(pref = RunLocation.Home, homeReachable = true)))
    }

    @Test
    fun 规则二指定本机时本机连不上说明本机没有运行() {
        val r = route(input(pref = RunLocation.Local, homeReachable = true, localReachable = false))
        assertEquals(RouteResult.Blocked("手机上的 Hearth 没有运行（本机端点连不上），可以改选「家里」"), r)
    }

    @Test
    fun 规则三自动档优先家里家里不行再本机两个都不通报两个都不通() {
        assertEquals(RouteResult.Use(EndpointKind.Home), route(input(homeReachable = true, localReachable = true, consent = true)))
        assertEquals(
            RouteResult.Use(EndpointKind.Local),
            route(input(homeReachable = false, localReachable = true, consent = true)),
        )
        assertEquals(RouteResult.Blocked("现在既连不上家里，手机上也没有运行"), route(input()))
    }

    @Test
    fun 规则四没同意时本机的家庭数据事务被挡() {
        val r = route(input(pref = RunLocation.Local, localReachable = true, consent = false))
        assertEquals(RouteResult.Blocked("这件事要用家里的数据，而你还没同意把数据交给云端模型处理"), r)
    }

    @Test
    fun 规则四自动档两个都会出网时报原因而不是换个端点做() {
        val r = route(input(homeReachable = true, localReachable = true, homeSendsToCloud = true))
        assertEquals(RouteResult.Blocked("这件事要用家里的数据，而你还没同意把数据交给云端模型处理"), r)
    }

    @Test
    fun 纯闲聊不涉及家庭数据时不受云端开关限制() {
        val r = route(input(pref = RunLocation.Local, localReachable = true, needsHouseholdData = false))
        assertEquals(RouteResult.Use(EndpointKind.Local), r)
    }

    @Test
    fun 家里模型不出网时即便没同意也能在家里办() {
        val r = route(input(pref = RunLocation.Home, homeReachable = true, homeSendsToCloud = false))
        assertEquals(RouteResult.Use(EndpointKind.Home), r)
    }

    @Test
    fun 同意之后本机能办家庭数据的事() {
        val r = route(input(pref = RunLocation.Local, localReachable = true, consent = true))
        assertEquals(RouteResult.Use(EndpointKind.Local), r)
    }
}
