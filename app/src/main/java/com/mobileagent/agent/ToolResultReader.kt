package com.mobileagent.agent

import com.mobileagent.agent.tools.chunkHistoryContent
import com.mobileagent.data.db.MessageContentMeta
import com.mobileagent.data.db.MessageDao

/**
 * 完整结果 / 历史正文的**存储层分页读取器**（1.23.33 融合修订版，任务书 Batch 3 / Batch 4）。
 *
 * 与初版的关键差别：不再 `findById` 把整条正文读进内存再切片。
 * 读取路径固定为三步，且顺序不可交换：
 * 1. 只查元数据（会话 id、码点总数、补充平面字符数）→ **先校验会话归属**；
 * 2. 把对外的 UTF-16 偏移换算成 SQLite 的码点偏移（纯 SQL 二分，只回传整数）；
 * 3. `substr` 范围读取当前页，读入量恒 ≤ 2×页大小，再按 UTF-16 精确裁边。
 *
 * 结果引用协议保持通用：`msg#<消息id>`（[ToolResultRefs]），不针对任何插件；
 * 旧 `message_id` 入口与新 `full_result_ref` 入口共用这一条读取路径。
 *
 * 拒绝语义统一为 [Rejected]，文案只描述调用方自己的引用，
 * 绝不回显其他会话的正文、长度或存在性细节（任务书 Batch 4.8）。
 */
internal class ToolResultReader(private val messageDao: MessageDao) {

    internal sealed class Outcome {
        data class Page(
            val meta: MessageContentMeta,
            val start: Int,
            val end: Int,
            val total: Int,
            val text: String,
            val nextOffset: Int?
        ) : Outcome()

        data class Rejected(val reason: String) : Outcome()
    }

    /**
     * @param viaRef true = 新式 full_result_ref 入口（错误文案更明确）；
     *               false = 旧式 message_id 入口（保留原有兼容文案）。
     */
    suspend fun read(
        messageId: Long,
        sessionId: Long,
        offset: Int,
        maxChars: Int,
        viaRef: Boolean
    ): Outcome {
        if (sessionId <= 0L) return Outcome.Rejected("当前无会话上下文，已拒绝读取")
        if (offset < 0) return Outcome.Rejected("offset 不能为负（收到 $offset）")
        if (maxChars <= 0) return Outcome.Rejected("max_chars 必须为正（收到 $maxChars）")
        val pageChars = maxChars.coerceAtMost(MAX_TOOL_PAGE_CHARS)

        // 1. 元数据先行：正文一个字符都还没读。
        // 跨会话与不存在返回**同一文案**：外部无法借错误信息探测他会话消息是否存在。
        val meta = messageDao.contentMeta(messageId) ?: return Outcome.Rejected(notFound(viaRef, messageId))
        if (meta.sessionId != sessionId) return Outcome.Rejected(notFound(viaRef, messageId))

        val total = meta.utf16Total
        if (offset > total) {
            return Outcome.Rejected("offset 超出消息长度；该消息共 $total 个字符")
        }

        // 2. UTF-16 偏移 → 码点偏移（SQL 侧同样绑定会话）。
        val startCp = resolveCodePointStart(messageId, sessionId, meta, offset)
            ?: return Outcome.Rejected("offset 落在 Emoji/补充平面字符中间（$offset）；请改用上一页返回的 next_offset 或 next_cursor")

        // 3. 范围读取：SQL 带 sessionId 约束，读入量 ≤ 2×pageChars 个 UTF-16 码元。
        val fetched = messageDao.contentRange(messageId, sessionId, startCp + 1, pageChars)
            ?: return Outcome.Rejected(notFound(viaRef, messageId))
        val chunk = chunkHistoryContent(fetched, 0, pageChars)
            ?: return Outcome.Rejected("offset 落在 Emoji/补充平面字符中间（$offset）；请改用上一页返回的 next_offset 或 next_cursor")
        val end = offset + chunk.end
        return Outcome.Page(
            meta = meta,
            start = offset,
            end = end,
            total = total,
            text = chunk.text,
            nextOffset = end.takeIf { it < total }
        )
    }

    /**
     * UTF-16 偏移 → 码点偏移。
     *
     * `utf16Len(前 p 个码点) = p + S(p)` 单调递增，故可二分。
     * 无补充平面字符时（绝大多数文本）两者恒等，零次额外查询。
     * 落在代理对中间的偏移不存在原像 → 返回 null，由调用方明确拒绝。
     */
    private suspend fun resolveCodePointStart(messageId: Long, sessionId: Long, meta: MessageContentMeta, offset: Int): Int? {
        if (offset == 0) return 0
        if (meta.supplementaryTotal == 0) return offset
        var lo = (offset - meta.supplementaryTotal).coerceAtLeast(0)
        var hi = offset
        while (lo < hi) {
            val mid = lo + (hi - lo) / 2
            val len = messageDao.prefixUtf16Length(messageId, sessionId, mid) ?: return null
            if (len < offset) lo = mid + 1 else hi = mid
        }
        val exact = messageDao.prefixUtf16Length(messageId, sessionId, lo) ?: return null
        return lo.takeIf { exact == offset }
    }

    /**
     * 当前落库正文的内容版本（全文 SHA-256），用于游标绑定校验。
     *
     * **有界计算**：按 [HASH_CHUNK_CP] 码点分块走会话绑定的范围读取，增量喂给
     * MessageDigest——任何时刻 JVM 侧只持有一个块，绝不物化完整正文。
     * 码点分块不会拆开代理对，逐块 UTF-8 拼接与全文 UTF-8 完全一致，哈希等价。
     * 读取期间消息被删除/改写导致块缺失时返回 null（调用方按过期拒绝）。
     *
     * 代价说明：每次游标续读为 O(n) 的有界 SQL 读取（n 为全文码点数）。
     * 这是「不加载全文到内存」与「真内容哈希」同时成立的必然开销，已如实记录。
     */
    suspend fun contentHash(messageId: Long, sessionId: Long, meta: MessageContentMeta): String? {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        var startCp = 1
        val totalCp = meta.codePointTotal
        while (startCp <= totalCp) {
            val chunk = messageDao.contentRange(messageId, sessionId, startCp, HASH_CHUNK_CP) ?: return null
            if (chunk.isEmpty()) return null
            digest.update(chunk.toByteArray(Charsets.UTF_8))
            startCp += chunk.codePointCount(0, chunk.length)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun notFound(viaRef: Boolean, messageId: Long): String =
        if (viaRef) "完整结果引用已过期或不存在：msg#$messageId（对应消息可能已被删除）"
        else "未找到当前会话中的 msg#$messageId"

    companion object {
        /** 哈希分块大小（码点）：单块 UTF-16 上限约 128K 码元，内存占用有界。 */
        private const val HASH_CHUNK_CP = 65_536
    }
}