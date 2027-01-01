package com.hearth.core.data.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 模型路由判定（docs/shengji/UPGRADE_REQUIREMENTS.md C-2）：
 * 家里可达 → 网关；不可达 → 直连（预算内）→ 端侧 → 纯离线。
 */
class DeviceModelRouterTest {
    private val router = DeviceModelRouter()

    @Test
    fun homeReachableAlwaysWins() {
        assertEquals(
            AgentRoute.Home,
            router.decide(homeReachable = true, directUsable = true, directBudgetExceeded = false, onDeviceReady = true),
        )
        assertEquals(
            AgentRoute.Home,
            router.decide(homeReachable = true, directUsable = false, directBudgetExceeded = false, onDeviceReady = false),
        )
    }

    @Test
    fun directCloudWhenUsableAndWithinBudget() {
        assertEquals(
            AgentRoute.DirectCloud,
            router.decide(homeReachable = false, directUsable = true, directBudgetExceeded = false, onDeviceReady = false),
        )
    }

    @Test
    fun overBudgetFallsToOnDeviceThenOffline() {
        assertEquals(
            AgentRoute.OnDevice,
            router.decide(homeReachable = false, directUsable = true, directBudgetExceeded = true, onDeviceReady = true),
        )
        assertEquals(
            AgentRoute.OfflineOnly,
            router.decide(homeReachable = false, directUsable = true, directBudgetExceeded = true, onDeviceReady = false),
        )
    }

    @Test
    fun noDirectGoesOnDeviceOrOffline() {
        assertEquals(
            AgentRoute.OnDevice,
            router.decide(homeReachable = false, directUsable = false, directBudgetExceeded = false, onDeviceReady = true),
        )
        assertEquals(
            AgentRoute.OfflineOnly,
            router.decide(homeReachable = false, directUsable = false, directBudgetExceeded = false, onDeviceReady = false),
        )
    }

    @Test
    fun fallbackOnlyOnNetworkErrorWithUsableDirect() {
        assertTrue(router.shouldFallbackToDirect(homeError = true, directUsable = true, directBudgetExceeded = false))
        assertFalse(router.shouldFallbackToDirect(homeError = false, directUsable = true, directBudgetExceeded = false))
        assertFalse(router.shouldFallbackToDirect(homeError = true, directUsable = false, directBudgetExceeded = false))
        assertFalse(router.shouldFallbackToDirect(homeError = true, directUsable = true, directBudgetExceeded = true))
    }
}

class DeviceUsageBudgetTest {
    @Test
    fun exceededOnlyWhenBudgetSetAndReached() {
        assertFalse(DeviceUsageReporter.isExceeded(budgetTokens = null, used = 999_999_999))
        assertFalse(DeviceUsageReporter.isExceeded(budgetTokens = 20_000_000, used = 19_999_999))
        assertTrue(DeviceUsageReporter.isExceeded(budgetTokens = 20_000_000, used = 20_000_000))
        assertTrue(DeviceUsageReporter.isExceeded(budgetTokens = 20_000_000, used = 25_000_000))
        // 0 预算视为未配置（与 null 同义），不触发降级
        assertFalse(DeviceUsageReporter.isExceeded(budgetTokens = 0, used = 1))
    }
}
