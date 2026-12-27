package com.mobileagent.agent

import com.mobileagent.data.db.MessageDao
import com.mobileagent.data.db.SessionDao
import com.mobileagent.data.db.ToolCallDao
import com.mobileagent.model.ToolCallEntity
import kotlinx.coroutines.flow.first

/**
 * 子代理会话的持久化存储（1.23.108，批次 B-1）。
 *
 * ## 零 Room 迁移
 *
 * [InMemoryChatStore] 内部用的就是真实实体（`SessionEntity` / `MessageEntity` /
 * `ToolCallEntity`），只是把它们塞进 `mutableListOf`。所以「换成持久库」不需要
 * 新增表、不需要迁移——直接把真实的三个 DAO 接进来即可。
 *
 * ## 与内存版的行为差异（刻意保留，不是缺陷）
 *
 * | 方面 | 内存版 | 持久版 |
 * |---|---|---|
 * | 会话可见性 | 不落库、不刷会话列表 | **会**出现在会话列表里 |
 * | 进程重启 | 全丢 | 保留 |
 * | `sessionId()` | 首个内存会话 | 本次 run 实际写入的会话 |
 *
 * 第二行正是批次 B-2/B-3 要处理的：子代理会话需要类型标识才能和用户主会话区分开
 * （否则用户会看到一堆「子代理会话」混在自己的列表里）。**在 B-2 落地前，
 * 调用方不应无条件启用持久版**——[com.mobileagent.ServiceLocator] 当前仍走内存版。
 *
 * ## 为什么 [recordedToolCalls] 要查库
 *
 * 内存版直接返回列表快照。持久版没有「本次 run」的内存缓冲，只能按会话查——
 * 这也是接口把它定义成 suspend 方法而非属性的原因。
 */
class PersistentChatStore(
    override val sessionDao: SessionDao,
    override val messageDao: MessageDao,
    override val toolCallDao: ToolCallDao,
    /** 本次 run 的会话 id。resume 时传入既有 id；全新运行时传 null，建完会话再 [bind]。 */
    initialSessionId: Long? = null
) : ChatStore {

    /**
     * 当前绑定的会话 id。可变：子代理是先 [sessionDao.insert] 建会话、再知道 id 的，
     * 构造时不可能拿到。`@Volatile` 是因为取消路径（[recordedToolCallsNow]）可能
     * 在另一个线程读它。
     */
    @Volatile
    private var boundSessionId: Long? = initialSessionId

    /** 最近一次 [recordedToolCalls] 的结果缓存；取消路径不能做 IO，只能读它。 */
    @Volatile
    private var lastSnapshot: List<ToolCallEntity> = emptyList()

    /**
     * 会话建立后绑定。**只允许从 null 绑到非 null**：已绑定再改会让
     * 「查会话 A 的调用」变成「查会话 B 的」，静默串数据。
     */
    fun bind(sessionId: Long) {
        if (boundSessionId == null) boundSessionId = sessionId
    }

    override suspend fun recordedToolCalls(): List<ToolCallEntity> {
        val id = boundSessionId ?: return emptyList()
        // observeBySession 是 Flow，这里只需要一次性快照（收尾阶段不再追加）
        return toolCallDao.observeBySession(id).first().also { lastSnapshot = it }
    }

    override fun recordedToolCallsNow(): List<ToolCallEntity> = lastSnapshot

    override suspend fun sessionId(): Long? = boundSessionId
}
