package com.mobileagent.agent

/**
 * 每个会话「本次 run 首轮注入的记忆行」槽位（1.21.41，P2-8）。
 *
 * 背景：这个数据原本是 `ServiceLocator.lastRunMemories` 一个进程级单槽。并发跑两个会话时
 * 后启动的那个直接覆盖前一个，于是 [AgentRunner] 第 2 轮起的重召回（memoryRecallProvider）
 * 会拿错基线：本该被去重的记忆又注入一遍（白烧预算），或本该补进来的条目被误滤掉。
 *
 * 改成 sessionId → 记忆行 的映射，并保留最近 [MAX_SESSIONS] 个会话：
 * 长期运行不会无界增长，同时不必在 run 结束时显式清理（并发场景下清理容易误删别人的）。
 *
 * 纯 JVM 类、无 Android 依赖，按插入顺序淘汰最旧，便于单测。
 */
class RunMemorySlots(private val maxSessions: Int = MAX_SESSIONS) {

    private val order = LinkedHashMap<Long, List<String>>()

    /** 写入某会话的首轮记忆行（覆盖旧值并刷新到最新）。sessionId <= 0 视为无会话，忽略。 */
    @Synchronized
    fun put(sessionId: Long, memories: List<String>) {
        if (sessionId <= 0L) return
        order.remove(sessionId)
        order[sessionId] = memories
        while (order.size > maxSessions) {
            val oldest = order.keys.firstOrNull() ?: break
            order.remove(oldest)
        }
    }

    /** 取某会话的首轮记忆行；无记录返回空表（= 重召回不做去重，全量放行）。 */
    @Synchronized
    fun get(sessionId: Long): List<String> =
        if (sessionId <= 0L) emptyList() else order[sessionId] ?: emptyList()

    /** 当前存活的会话数（诊断/测试用）。 */
    @Synchronized
    fun size(): Int = order.size

    companion object {
        /** 同时记住多少个会话的首轮记忆。正常使用同时最多两三个会话并行。 */
        const val MAX_SESSIONS = 8
    }
}
