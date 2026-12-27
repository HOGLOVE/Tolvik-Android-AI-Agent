package com.mobileagent.agent

/**
 * 中间轮占位符：模型只发工具调用、没吐正文时落进消息体的内部标记。
 *
 * 定义在 agent 层是因为**生产者在这里**（`AgentRunner` 写库），消费者在 ui 层
 * （`MessageGrouping.narrationText` 判它「这一步没说话」）。原先两处各写一份字面量，
 * 靠人工对齐——改一处忘另一处就会把内部状态显示给用户，或让渲染把正文吞掉。
 */
const val RUN_PLACEHOLDER_CONTENT = "(调用工具中)"
