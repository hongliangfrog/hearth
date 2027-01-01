package com.hearth.feature.chat

import com.hearth.core.model.HearthException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「手机直连云端」的对话在家里连不上时该不该本机兜底（docs/rounds/R05.md W13.8）。
 *
 * 起因是真机跑出来的：主人手机上装了包，点「手机直连云端对话」，结果整屏是「暂时连不上」，
 * 发送键是灰的——那条路本来就不该依赖家里主机。
 */
class ShouldOpenLocalDeviceChatTest {
    private val unreachable = HearthException.network(java.io.IOException("connect refused"))

    @Test
    fun directCloudChatOpensLocallyWhenHomeIsUnreachable() {
        assertTrue(shouldOpenLocalDeviceChat(onDeviceRoute = true, harness = false, error = unreachable))
    }

    @Test
    fun harnessRouteNeverSilentlyBecomesQwenChat() {
        // Harness 依赖手机上的 Termux；静默降级成千问直连会「说的和做的不一样」
        assertFalse(shouldOpenLocalDeviceChat(onDeviceRoute = true, harness = true, error = unreachable))
    }

    @Test
    fun ordinaryHomeChatStillShowsTheError() {
        assertFalse(shouldOpenLocalDeviceChat(onDeviceRoute = false, harness = false, error = unreachable))
    }

    @Test
    fun homeRefusingTheRequestIsNotRetriedLocally() {
        // 家里活着但明确拒绝（403）：换个端点自己干是错的，得让主人看见原因
        val forbidden = HearthException("forbidden", "没有权限", status = 403)
        assertFalse(shouldOpenLocalDeviceChat(onDeviceRoute = true, harness = false, error = forbidden))
    }

    @Test
    fun unexpectedExceptionIsNotSwallowed() {
        assertFalse(shouldOpenLocalDeviceChat(onDeviceRoute = true, harness = false, error = IllegalStateException("bug")))
    }
}
