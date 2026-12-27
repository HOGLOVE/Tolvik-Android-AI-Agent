package com.mobileagent.agent

import com.mobileagent.data.db.MessageDao
import com.mobileagent.data.db.SessionDao
import com.mobileagent.data.db.ToolCallDao
import com.mobileagent.model.ToolCallEntity

/**
 * 子代理会话存储抽象（1.23.108，批次 B-1）。
 *
 * ## 为什么要这层抽象
 *
 * 子代理原本硬编码用 [InMemoryChatStore]：跑完即丢，无法 resume、无法回看。
 * 但「换成持久库」不能直接改 [SubAgentRunner] 里的 `InMemoryChatStore()` ——那会让
 * 每个子代理都往真实会话列表里塞记录，把用户的主会话列表冲乱。
 *
 * 于是先抽接口：调用方只依赖 [ChatStore]，默认实现仍是内存版（行为逐字节不变），
 * 持久版由调用方显式注入。**这层抽象本身不改变任何现有行为。**
 *
 * ## 为什么暴露 DAO 而不是包一层领域方法
 *
 * [AgentRunner] 的构造签名吃的是三个 DAO（`SessionDao` / `MessageDao` / `ToolCallDao`），
 * 不是领域对象。若这里包一层 `appendMessage()` 之类的领域方法，实现方就得把
 * DAO 的三十多个方法逐个转写一遍，而转写过程本身就是引入偏差的地方。
 * 暴露 DAO 能让 [AgentRunner] 零改动地接任意实现——**这是刻意的取舍**，
 * 代价是接口泄漏了存储细节，收益是两侧行为天然一致。
 *
 * ## [recordedToolCalls] 为什么不能省
 *
 * 它是 [SubAgentRunner.finalizeRun] 拼「步骤清单」的数据源（`1. read_file ✓ 12ms`）。
 * 内存版直接返回 `mutableListOf` 的快照；持久版得查库。把它放进接口，
 * 两种实现才能对同一段收尾逻辑给出同构的结果。
 */
interface ChatStore {

    /** 会话表访问入口。 */
    val sessionDao: SessionDao

    /** 消息表访问入口。 */
    val messageDao: MessageDao

    /** 工具调用表访问入口。 */
    val toolCallDao: ToolCallDao

    /**
     * 本次子代理运行期间记录的工具调用，按发生顺序。
     *
     * 供 [SubAgentRunner.finalizeRun] 拼步骤清单用。返回**快照**而非实时视图：
     * 收尾阶段已经不再追加调用，给快照能避免调用方持有可变列表。
     */
    suspend fun recordedToolCalls(): List<ToolCallEntity>

    /**
     * 同步版快照，**仅供取消路径**使用。
     *
     * [com.mobileagent.agent.SubAgentRunner] 的 `catch (CancellationException)` 分支
     * 需要拼「做到哪了」的摘要，但此时协程已取消——任何 suspend 调用都会立刻再抛
     * `CancellationException`，摘要就永远拼不出来。所以这条路径必须是同步的。
     *
     * 实现方约定：返回**最近一次 [recordedToolCalls] 的结果缓存**，不得在这里做 IO。
     * 内存版直接返回列表快照；持久版返回上一次成功读取的缓存（未读过则为空）。
     */
    fun recordedToolCallsNow(): List<ToolCallEntity>

    /**
     * 本次运行所属的会话 id；尚未建立会话时为 null。
     *
     * resume 功能靠它定位「上次跑到哪」——持久实现需要这个值才能把新消息
     * 追加到既有会话，而不是每次新建。
     */
    suspend fun sessionId(): Long?
}
