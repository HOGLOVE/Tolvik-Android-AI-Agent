package com.mobileagent.agent

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * 「这批子代理是哪条助手消息发起的」——用协程上下文在工具执行期间传递。
 *
 * 为什么不改 [AgentTool.invoke] 签名：接口上有 40+ 内置工具，另有 MCP / 技能 / 设备
 * 三类 [ToolSource]，加一个参数就要全线跟着改，而真正需要它的只有 spawn_agent / run_team
 * 两个工具。协程上下文对 `async(Dispatchers.IO)` 会自动继承，并行分支不需要额外处理。
 *
 * [messageId] 是发起这次工具调用的 assistant 消息 id，[SubAgentRun.ownerMessageId] 由它填充，
 * 界面据此把子代理卡片渲染进对应气泡，而不是全部堆在列表尾部。
 */
data class SubAgentOwner(val messageId: Long) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SubAgentOwner>
}
