package com.hearth.core.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * R06 B-1（修 DELIVERY_PLAN B-P0-1）：kind 为空时，没发生过第一轮显示「待命」，
 * 只有真的发起过轮次还没端点才显示「还没连上」。纯逻辑，不起 Compose。
 */
class EndpointViewTest {
    @Test
    fun `空端点且没轮次显示待命`() {
        val v = EndpointView(kind = "", hasTurn = false)
        assertEquals("待命", v.label)
        assertEquals("待命", v.shortLabel)
    }

    @Test
    fun `空端点但有轮次显示还没连上`() {
        val v = EndpointView(kind = "", hasTurn = true)
        assertEquals("还没连上", v.label)
        assertEquals("离线", v.shortLabel)
    }

    @Test
    fun `有端点时忽略 hasTurn`() {
        assertEquals("在家里办", EndpointView(kind = "home").label)
        assertEquals("本机", EndpointView(kind = "local", hasTurn = true).shortLabel)
    }
}
