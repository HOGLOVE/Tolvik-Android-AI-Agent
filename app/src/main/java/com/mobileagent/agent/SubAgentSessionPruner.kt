package com.mobileagent.agent

import com.mobileagent.data.db.MessageDao
import com.mobileagent.data.db.SessionDao
import com.mobileagent.data.db.ToolCallDao
import com.mobileagent.model.SESSION_KIND_SUBAGENT
import kotlinx.coroutines.CancellationException

/**
 * 子代理会话的保底清理（1.23.108）。
 *
 * ## 为什么需要它
 *
 * 子代理会话落库后，**每次** `spawn_agent` / `run_team` 成员都会新插一条 sessions 行。
 * 一个稍复杂的任务能派 5～10 个子代理，一天几十次就是几百条会话、上万条消息。
 * 这些记录只对「刚跑完想回看几步」和「近期想 resume」有价值，陈年堆积纯属占空间。
 *
 * ## 为什么保留最近 N 条而不是按时间
 *
 * 按时间（比如「删 7 天前」）会让「上周跑的那个长任务」突然不可 resume，
 * 而用户完全看不出规则。按条数保留则给出一个稳定的、可解释的承诺：
 * **最近 N 次子代理运行一定还能续跑**，更早的会被回收。
 *
 * ## 为什么显式删消息
 *
 * `messages` 表对 `sessions` 声明了 `ON DELETE CASCADE`，但 Room 默认不开启
 * `PRAGMA foreign_keys`（默认 OFF），所以删会话行**不会**带走消息。
 * 只删会话会留下一堆查不到的孤儿消息，越积越多且没有任何界面能清理。
 * 因此顺序是：先取要删的 id → 先删消息 → 再删会话行。
 *
 * ## 线程与失败语义
 *
 * 全部 suspend，由调用方在 IO 上下文执行。任何一步失败都**不抛**：
 * 清理是后台维护，失败了下一次运行还会再试，绝不能因为清理失败就让用户的任务失败。
 */
class SubAgentSessionPruner(
    private val sessionDao: SessionDao,
    private val messageDao: MessageDao,
    /** 保留最近多少条子代理会话。 */
    private val keep: Int = DEFAULT_KEEP,
    private val toolCallDao: ToolCallDao? = null
) {

    companion object {
        /**
         * 默认保留条数。
         *
         * 取 50 的理由：一个活跃用户一天派 10 个子代理，50 条 ≈ 5 天，
         * 足够覆盖「昨天那个任务我想接着跑」；再往上对 resume 没帮助，
         * 却会让 sessions 表持续变大（工具调用记录页的下拉也要遍历）。
         */
        const val DEFAULT_KEEP = 50
    }

    /**
     * 执行一次清理，返回 (删除的会话数, 删除的消息数)。
     *
     * 条数未超过 [keep] 时直接返回 (0, 0)，不查 id 列表——这是绝大多数调用的路径，
     * 用一次 COUNT 换掉两次全表查询。
     */
    suspend fun prune(): Pair<Int, Int> {
        return try {
            val total = sessionDao.countOfKind(SESSION_KIND_SUBAGENT)
            if (total <= keep) return 0 to 0

            // 从旧到新，保留末尾 keep 条
            val all = sessionDao.idsOfKind(SESSION_KIND_SUBAGENT)
            val doomed = all.dropLast(keep)
            if (doomed.isEmpty()) return 0 to 0

            // 先清 tool_calls（按 messages 反查），再删消息，最后删会话；按 500 分片避开 SQLite 999 变量上限
            var messages = 0
            var sessions = 0
            doomed.chunked(500).forEach { batch ->
                toolCallDao?.deleteBySessionIds(batch)
                messages += messageDao.deleteBySessionIds(batch)
                sessions += sessionDao.deleteByIds(batch)
            }
            sessions to messages
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            // 清理是维护性操作，失败不向上抛：下一次 spawn 会再试一次。
            0 to 0
        }
    }
}
