package com.mobileagent.ui.chat

import com.mobileagent.ui.chat.components.shouldShowMessageActions
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.21.14 修复 #2 的回归：单条气泡动作行的门控口径。
 *
 * 历史 bug：ChatScreen 单条路径没传 runningMessageId，流式期间普通回复也会露出动作行；
 * 反过来若把 runningMessageId 当成「永久隐藏」的开关，流式结束后动作行就再也不出现。
 */
class MessageActionsGateTest {

    @Test
    fun `流式中的那条不显示动作行`() {
        assertFalse(
            shouldShowMessageActions(
                isIntermediate = false,
                runningTool = null,
                messageId = 7L,
                runningMessageId = 7L
            )
        )
    }

    @Test
    fun `流式结束后动作行恢复显示`() {
        // ChatScreen 用 `if (state.running) message.id else null` 计算，
        // 流式结束后 runningMessageId 回落 null —— 动作行必须重新出现
        assertTrue(
            shouldShowMessageActions(
                isIntermediate = false,
                runningTool = null,
                messageId = 7L,
                runningMessageId = null
            )
        )
    }

    @Test
    fun `工具运行中不显示动作行`() {
        assertFalse(
            shouldShowMessageActions(
                isIntermediate = false,
                runningTool = "web_search",
                messageId = 7L,
                runningMessageId = null
            )
        )
    }

    @Test
    fun `非流式的历史消息不受影响`() {
        // 同一屏里更早的消息在别的消息流式时，动作行照常显示
        assertTrue(
            shouldShowMessageActions(
                isIntermediate = false,
                runningTool = null,
                messageId = 3L,
                runningMessageId = 7L
            )
        )
        // intermediate（工具中间态）永远不显示
        assertFalse(
            shouldShowMessageActions(
                isIntermediate = true,
                runningTool = null,
                messageId = 3L,
                runningMessageId = null
            )
        )
    }
}
