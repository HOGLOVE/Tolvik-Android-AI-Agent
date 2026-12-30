package com.mobileagent.ui.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatKeepAliveStateTest {

    @Test
    fun `快速 start 后立即 stop 会清除保活意图，防止延迟到达的 onStartCommand 驻留僵尸服务`() {
        ChatKeepAliveService.markStopWanted()
        assertFalse(ChatKeepAliveService.keepAliveWanted)

        ChatKeepAliveService.markStartWanted()
        assertTrue(ChatKeepAliveService.keepAliveWanted)

        // 模拟任务在 onStartCommand 到达前瞬间结束或取消
        ChatKeepAliveService.markStopWanted()
        assertFalse(ChatKeepAliveService.keepAliveWanted)
    }
}
