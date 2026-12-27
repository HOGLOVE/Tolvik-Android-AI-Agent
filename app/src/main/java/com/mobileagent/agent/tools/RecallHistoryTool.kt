package com.mobileagent.agent.tools

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.ToolOutputClipMode
import com.mobileagent.agent.ToolOutputMetadata
import com.mobileagent.agent.ToolOutputPolicy
import com.mobileagent.agent.ToolOutputStrategy
import com.mobileagent.agent.ToolResultCursor
import com.mobileagent.agent.ToolResultMeta
import com.mobileagent.agent.ToolResultReader
import com.mobileagent.agent.ToolResultRefs
import com.mobileagent.agent.renderToolResultMetaBlock
import com.mobileagent.data.db.MessageDao
import com.mobileagent.data.db.MessageSearchHit
import com.mobileagent.data.db.likeContainsPattern
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import com.mobileagent.model.ToolResult

/**
 * recall_history：检索本会话可能已被压缩/裁剪出上下文的原文（RC2/RC4，借 Letta
 * 「换页 + 检索即工具」）。
 *
 * 摘要把旧消息从回灌窗口拿掉后，原文仍完整躺在 messages 表里——本工具就是模型的找回入口。
 * 与 search（搜工作区文件）不同：这里搜的是**对话记录本身**（含被压缩掉的完整工具输出）。
 * 只读、可并行；无向量依赖，LIKE 检索。
 * 搜索阶段只返回短预览；命中后可按 msg#编号 + offset 分块取回原文，避免一次把
 * 超长工具输出重新塞进上下文。每块带 total/next_offset，模型可按需续读。
 */
class RecallHistoryTool(
    private val messageDao: MessageDao,
    /** 当前会话 id 与摘要游标：由构造方注入（AgentRunner/ServiceLocator）。 */
    private val sessionIdProvider: suspend () -> Long = { 0L },
    /**
     * 摘要水位（summaryUpToId）。**不参与排序**：检索结果一律按时间倒序（createdAt DESC, id DESC），
     * 与 SQL 截断键同口径。这里只用于在预览行上标注 `[已出上下文]`：`id <= 水位` 的消息
     * 已被摘要路径裁出回灌窗口，但原文仍在 messages 表里，正是 recall_history 要找的东西。
     */
    private val summaryUpToIdProvider: suspend () -> Long? = { null }
) : AgentTool {

    override val name = "recall_history"
    override val description =
        "当用户询问还有什么没做、是否有遗漏、待办、承诺或进度时，先调用本工具按关键词检索会话历史，再回答。" +
            "查找本会话可能已被压缩出上下文的对话原文（含完整工具输出）。" +
            "先用 query 搜索；命中后用 message_id=msg#编号 分块读取原文，可用 offset 继续读取。" +
            "工具结果摘要（[tool_result_meta]）里的 full_result_ref 也可直接传入 full_result_ref 续读；" +
            "续读可用上一页返回的 next_offset 或 next_cursor。" +
            "每次只取需要的片段，不要一次性读取整段超长历史。"

    override val isReadOnly = true
    override val parallelSafe = true
    // 分块内容必须完整抵达模型；用工具自声明策略扩展内联额度，不在宿主按工具名特判。
    override val outputPolicy = ToolOutputPolicy(
        maxInlineChars = MAX_CHUNK_CHARS + 1_000,
        clipMode = ToolOutputClipMode.PREFIX,
        continuationHint = "请使用 message_id 与 next_offset 继续读取历史消息",
        // 恢复通道（1.23.38）：本工具是「内容取回」的唯一定向入口，上下文预算耗尽时
        // 必须仍能交付一页正文。否则交付提示里的「可用 recall_history 分页读取」
        // 指向一个同样被预算压成一句话的工具，模型会陷在换招循环里。
        // 额度与单页上限一致，保证本轮生成与下一轮回灌重建渲染同一段文本。
        recoveryChars = MAX_CHUNK_CHARS + 1_000
    )

    /**
     * 本工具确实实现了存储层分页（[ToolResultReader]），因此显式声明分页/偏移/游标能力。
     * 宿主据此选择 PAGED 策略——判定看能力声明，不看工具名。
     */
    override val outputMetadata = ToolOutputMetadata(
        supportsPaging = true,
        supportsOffset = true,
        supportsCursor = true,
        suggestedStrategy = ToolOutputStrategy.PAGED,
        maxPageChars = MAX_CHUNK_CHARS
    )

    /** 存储层范围读取器：不再把完整正文读进内存后切片。 */
    private val reader = ToolResultReader(messageDao)

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("query") {
            put("type", "string")
            put("description", "要找回的内容关键词（如文件路径、报错片段、函数名）")
        }
        putJsonObject("limit") {
            put("type", "integer")
            put("description", "搜索结果条数，默认 5，最大 10")
        }
        putJsonObject("message_id") {
            put("type", "integer")
            put("description", "读取指定消息的完整原文；使用搜索结果中的 msg#编号")
        }
        putJsonObject("offset") {
            put("type", "integer")
            put("description", "分块起始字符偏移，首次为 0，续读使用上次返回的 next_offset")
        }
        putJsonObject("max_chars") {
            put("type", "integer")
            put("description", "本次读取字符数，默认 6000，最大 12000")
        }
        putJsonObject("full_result_ref") {
            put("type", "string")
            put("description", "完整结果引用（msg#编号），来自工具结果摘要的 full_result_ref 字段；与 message_id 等价")
        }
        putJsonObject("cursor") {
            put("type", "string")
            put("description", "分页游标，使用上一页返回的 next_cursor；必须与同一引用配合使用")
        }
    }

    // query 搜索与 message_id 定位二选一，由 invoke 做条件校验。
    override val requiredArgs = emptyList<String>()

    override suspend fun invoke(args: JsonObject): ToolResult {
        val query = (args["query"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val messageIdParam = (args["message_id"] as? kotlinx.serialization.json.JsonPrimitive)?.longOrNull
        // 1.23.33：完整结果引用入口（与 message_id 等价，错误口径更明确）。
        val refRaw = (args["full_result_ref"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim()
        val refMessageId = refRaw?.let { ToolResultRefs.parse(it) }
        if (refRaw != null && refMessageId == null) {
            return ToolResult.error("完整结果引用格式非法：$refRaw（应为 msg#编号，取自工具结果摘要的 full_result_ref）")
        }
        if (refMessageId != null && messageIdParam != null && refMessageId != messageIdParam) {
            return ToolResult.error("full_result_ref 与 message_id 指向不同消息，请只提供一个")
        }
        val messageId = refMessageId ?: messageIdParam
        val viaRef = refMessageId != null
        val cursorRaw = (args["cursor"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim()
        if (messageId == null && query.isEmpty()) {
            return ToolResult.error("请提供 query 搜索关键词，或提供 message_id / full_result_ref 读取指定消息")
        }
        if (cursorRaw != null && messageId == null) {
            return ToolResult.error("cursor 必须与 full_result_ref 或 message_id 一起使用")
        }
        val offsetParam = (args["offset"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull
        if (offsetParam != null && offsetParam < 0) {
            return ToolResult.error("offset 不能为负（收到 $offsetParam）")
        }
        // maxPageChars 在读取执行层真正生效：请求值先按工具声明钳制，再按宿主硬上限钳制。
        val requestedChars = (args["max_chars"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull ?: DEFAULT_CHUNK_CHARS
        val maxChars = requestedChars.coerceIn(1, minOf(MAX_CHUNK_CHARS, outputMetadata.maxPageChars))
        val limit = ((args["limit"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        val sessionId = sessionIdProvider()
        if (sessionId <= 0L) return ToolResult.ok("(当前无会话上下文可检索)")
        return withContext(Dispatchers.IO) {
            if (messageId != null) {
                // 游标校验需要当前落库正文的内容版本（全文 SHA-256，有界分块计算）。
                // 读取器内部会先校验会话归属；这里先取一次元数据只用于游标绑定，不读正文。
                val meta = messageDao.contentMeta(messageId)
                var cursorOffset: Int? = null
                var currentHash: String? = null
                if (cursorRaw != null) {
                    if (meta == null || meta.sessionId != sessionId) {
                        return@withContext ToolResult.error(
                            if (viaRef) "完整结果引用已过期或不存在：msg#$messageId（对应消息可能已被删除）"
                            else "未找到当前会话中的 msg#$messageId"
                        )
                    }
                    currentHash = reader.contentHash(messageId, sessionId, meta)
                        ?: return@withContext ToolResult.error(
                            "完整结果引用已过期或不存在：msg#$messageId（对应消息可能已被删除）"
                        )
                    cursorOffset = ToolResultCursor.decode(cursorRaw, messageId, sessionId, currentHash)
                        ?: return@withContext ToolResult.error(
                            "cursor 非法、已过期或与当前内容版本不匹配（内容可能已被修改）；请使用上一页返回的 next_cursor，或改用 offset 续读"
                        )
                    if (offsetParam != null && offsetParam != cursorOffset) {
                        return@withContext ToolResult.error("offset 与 cursor 冲突（cursor 指向 $cursorOffset，offset=$offsetParam）；请只提供一个")
                    }
                }
                val offset = cursorOffset ?: (offsetParam ?: 0)

                when (val outcome = reader.read(messageId, sessionId, offset, maxChars, viaRef)) {
                    is ToolResultReader.Outcome.Rejected -> return@withContext ToolResult.error(outcome.reason)
                    is ToolResultReader.Outcome.Page -> {
                        val page = outcome
                        // 续读游标绑定当前内容版本；若读取期间内容被删改导致哈希不可得，
                        // 只给 next_offset（仍可用），不发不可验证的游标。
                        val nextCursor = if (page.nextOffset != null) {
                            (currentHash ?: reader.contentHash(messageId, sessionId, page.meta))?.let { hash ->
                                ToolResultCursor.encode(
                                    messageId = page.meta.id,
                                    offset = page.nextOffset,
                                    sessionId = sessionId,
                                    contentHash = hash
                                )
                            }
                        } else null
                        return@withContext ToolResult.ok(
                            buildString {
                                append("[msg#").append(page.meta.id).append(' ').append(page.meta.role)
                                page.meta.name?.takeIf { it.isNotBlank() }?.let { append(" ").append(it) }
                                append("] 原文片段（字符 ").append(page.start).append("–").append(page.end)
                                    .append('/').append(page.total).append("）：\n")
                                append(page.text)
                                if (page.nextOffset != null) {
                                    append("\n\n[尚有后续内容；使用 recall_history(message_id=")
                                        .append(page.meta.id).append(", offset=").append(page.nextOffset)
                                        .append(", max_chars=").append(maxChars).append(") 继续]")
                                } else {
                                    append("\n\n[该消息原文已读取完毕]")
                                }
                                // 1.23.33：结构化摘要块（当前范围/总量/续读参数），与工具输出信封同协议。
                                append('\n').append(
                                    renderToolResultMetaBlock(
                                        ToolResultMeta(
                                            totalCount = page.total,
                                            returnedCount = page.text.length,
                                            omittedCount = page.total - page.text.length,
                                            currentRange = "${page.start}–${page.end}",
                                            hasMore = page.nextOffset != null,
                                            fullResultRef = ToolResultRefs.of(page.meta.id),
                                            extensions = buildMap {
                                                put("strategy", "PAGED")
                                                put("resume_tool", "recall_history")
                                                put("page_chars", maxChars.toString())
                                                put("offset_unit", "utf16")
                                                if (page.nextOffset != null) {
                                                    put("next_offset", page.nextOffset.toString())
                                                    nextCursor?.let { put("next_cursor", it) }
                                                }
                                            }
                                        )
                                    )
                                )
                            }
                        )
                    }
                }
            }
            // 有界预览检索：SQL 侧只取命中位置附近的窗口，不把完整正文读进内存。
            // 候选池不再放大（原为 limit * 3）：三处排序口径统一为 createdAt DESC, id DESC 后，
            // SQL 返回的就是最新的 :limit 条，Kotlin 侧再取前 limit 条——多取的 2×limit 条永远用不到，
            // 只会多读 2×limit 个预览窗口。
            val hits = messageDao.searchSessionPreviews(
                sessionId = sessionId,
                pattern = likeContainsPattern(query),
                needle = query,
                backoff = PREVIEW_CHARS / 3,
                windowChars = PREVIEW_CHARS * 2,
                limit = limit
            )
            // 按时间倒序取最新 limit 条（与 SQL 截断键同口径：createdAt DESC, id DESC）。
            val ordered = hits
                .sortedWith(
                    compareByDescending<MessageSearchHit> { it.createdAt }
                        .thenByDescending { it.id }
                )
                .take(limit)
            if (ordered.isEmpty()) {
                val safeQuery = if (query.length > 50 && Character.isHighSurrogate(query[49])) query.substring(0, 49) else query.take(50)
                return@withContext ToolResult.ok("(未找到包含「$safeQuery」的历史消息)")
            }
            // 摘要水位只用于标注「已出上下文」，不参与排序：id <= 水位的消息已被摘要路径
            // 裁出回灌窗口（ContextCompressor 保留的是 id > summaryUpToId），但原文仍在库里。
            val summaryUpTo = summaryUpToIdProvider()
            val anyOutOfContext = summaryUpTo != null && ordered.any { it.id <= summaryUpTo }
            ToolResult.ok(
                buildString {
                    append("找到 ").append(ordered.size).append(" 条历史消息（含可能已被压缩出上下文的原文）：\n")
                    ordered.forEach { m ->
                        append("[msg#").append(m.id).append(" ").append(m.role).append("] ")
                        if (summaryUpTo != null && m.id <= summaryUpTo) append("[已出上下文] ")
                        append(previewOfWindow(m))
                        append('\n')
                    }
                    if (anyOutOfContext) {
                        append("标 [已出上下文] 的消息已被摘要压缩出当前上下文，原文仍可按 msg#编号 完整读回。\n")
                    }
                    append("需要完整原文时，调用 recall_history(message_id=对应编号, offset=0)；")
                    append("若返回 next_offset，使用该偏移继续分块读取。")
                }
            )
        }
    }

    /**
     * 渲染有界窗口预览：窗口已在 SQL 侧以命中位置为中心截取，
     * 这里只补首尾省略号，不再对完整正文做任何全量处理。
     */
    private fun previewOfWindow(hit: MessageSearchHit): String {
        val t = hit.window.trim()
        val head = if (t.length <= PREVIEW_CHARS) {
            t
        } else {
            val cut = if (Character.isHighSurrogate(t[PREVIEW_CHARS - 1])) PREVIEW_CHARS - 1 else PREVIEW_CHARS
            t.substring(0, cut)
        }
        val before = hit.windowStartCp > 1
        val windowCp = hit.window.codePointCount(0, hit.window.length)
        val after = hit.windowStartCp - 1 + windowCp < hit.codePointTotal ||
            t.length > PREVIEW_CHARS
        return (if (before) "…" else "") + head + (if (after) "…" else "")
    }

    companion object {
        private const val DEFAULT_LIMIT = 5
        private const val MAX_LIMIT = 10
        private const val PREVIEW_CHARS = 300
        private const val DEFAULT_CHUNK_CHARS = 6_000
        private const val MAX_CHUNK_CHARS = 12_000
    }
}

/** 纯函数：按 UTF-16 字符偏移读取一段历史正文；null 表示 offset 已越界。 */
internal data class HistoryContentChunk(
    val start: Int,
    val end: Int,
    val total: Int,
    val text: String,
    val nextOffset: Int?
)

internal fun chunkHistoryContent(text: String, offset: Int, maxChars: Int): HistoryContentChunk? {
    if (offset < 0 || maxChars <= 0 || offset > text.length) return null
    // 偏移不允许落在代理项中间；输出边界也不拆分 emoji 等补充平面字符。
    if (offset in 1 until text.length && text[offset - 1].isHighSurrogate() && text[offset].isLowSurrogate()) {
        return null
    }
    var end = (offset.toLong() + maxChars.toLong()).coerceAtMost(text.length.toLong()).toInt()
    if (end in 1 until text.length && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) {
        end += 1
    }
    return HistoryContentChunk(
        start = offset,
        end = end,
        total = text.length,
        text = text.substring(offset, end),
        nextOffset = end.takeIf { it < text.length }
    )
}
