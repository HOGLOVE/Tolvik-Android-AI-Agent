package com.mobileagent.data.db

/**
 * 工具结果 / 历史正文的**存储层范围读取** SQL（1.23.33 融合修订版，任务书 Batch 3）。
 *
 * 为什么需要这些查询：初版分页在接口层给了 offset/max_chars，底层却仍然
 * `findById` 把整条消息正文读进 Kotlin 再切片——一条 2MB 的工具输出续读一页
 * 也要先分配 2MB 字符串。这里把范围读取下沉到 SQLite，JVM 侧只拿到当前页。
 *
 * ## 偏移单位（已实测验证，不是推断）
 * 对外协议统一为 **UTF-16 码元**（与 Kotlin `String.length`、
 * [com.mobileagent.agent.tools.chunkHistoryContent] 一致）。
 * 但 SQLite 的 `substr`/`length` 按 **Unicode 码点** 计数：含 Emoji/补充平面字符时两者不等。
 * 换算关系：`utf16Len(前 p 个码点) = p + S(p)`，其中 `S(p)` 是该前缀里补充平面字符的个数。
 *
 * `S(p)` 可以在 SQL 侧直接算出来而不把正文传回 JVM：UTF-8 编码下补充平面字符的
 * 首字节必落在 `F0..F4`，而 BMP 字符首字节 ≤ `EF`、续字节落在 `80..BF`，
 * 因此「删掉 F0..F4 字节前后的字节数之差」就是补充平面字符数，无误判。
 * 已在真实 SQLite 上对随机中英/Emoji/组合字符文本逐偏移比对验证。
 *
 * 这些常量同时被 Room 的 `@Query` 与 JVM 侧真实 SQLite 测试引用，
 * 保证「测试跑的 SQL」与「App 跑的 SQL」是同一份，不存在两套口径。
 */
object ToolResultPagingSql {

    /**
     * 结果元数据：会话归属 + 码点总数 + 补充平面字符数。
     * **只返回标量**，不返回正文；会话校验因此发生在读取正文之前。
     */
    const val CONTENT_META =
        "SELECT id, sessionId, role, name, status, length(content) AS codePointTotal, " +
            "(length(CAST(content AS BLOB)) - length(CAST(" +
            "replace(replace(replace(replace(replace(CAST(content AS BLOB), x'F0', x''), x'F1', x''), x'F2', x''), x'F3', x''), x'F4', x'')" +
            " AS BLOB))) AS supplementaryTotal " +
            "FROM messages WHERE id = :id"

    /**
     * 前 cpCount 个码点的 UTF-16 长度（只返回一个整数，用于偏移换算的二分查找）。
     * **SQL 侧绑定会话**（二次完善 Batch 3，吸收 A 包做法）：即使应用层校验被绕过，
     * 跨会话读取也拿不到任何数据。
     */
    const val PREFIX_UTF16_LENGTH =
        "SELECT length(p) + (length(CAST(p AS BLOB)) - length(CAST(" +
        "replace(replace(replace(replace(replace(CAST(p AS BLOB), x'F0', x''), x'F1', x''), x'F2', x''), x'F3', x''), x'F4', x'')" +
        " AS BLOB))) FROM (SELECT substr(content, 1, :cpCount) AS p FROM messages WHERE id = :id AND sessionId = :sessionId)"

    /**
     * 范围读取：从第 startCp（1-based，SQLite 口径）个码点起取 cpCount 个码点。
     * 调用方按码点数请求、再在 Kotlin 侧按 UTF-16 精确裁边，读入量恒 ≤ 2×页大小。
     * **SQL 侧绑定会话**：校验与读取不依赖应用层的先后顺序，跨会话恒返回空。
     */
    const val CONTENT_RANGE =
        "SELECT substr(content, :startCp, :cpCount) FROM messages WHERE id = :id AND sessionId = :sessionId"

    /**
     * JDBC 测试用：把命名参数按**出现顺序**换成 `?`。
     * 绑定顺序即 [CONTENT_META] = (id)、[PREFIX_UTF16_LENGTH] = (cpCount, id, sessionId)、
     * [CONTENT_RANGE] = (startCp, cpCount, id, sessionId)。
     */
    fun positional(sql: String): String = sql.replace(Regex(":\\w+"), "?")

    /**
     * 会话内检索的**有界预览**（任务书 Batch 8「无限制读取大型工具结果的路径」）。
     *
     * 原实现 `SELECT *` 会把命中的整条正文（可能是几 MB 的工具输出）读进内存，
     * 只为渲染 300 字符预览。这里在 SQL 侧以命中位置为中心取一个固定窗口，
     * JVM 侧每条命中最多拿到 windowChars 个码点。
     *
     * `instr(lower(...))` 与原预览的 ignoreCase 定位口径一致（SQLite lower 只处理
     * ASCII，中日韩文本无大小写概念，行为等价）。命中为空/未命中时窗口从 1 开始。
     *
     * **排序/截断**：`ORDER BY createdAt DESC, id DESC` —— 取时间上最新的 `:limit` 条候选，
     * 与 Kotlin 侧排序键（`MessageContentPaging.previews`、`RecallHistoryTool`）逐字对齐。
     * 不可改回 `ORDER BY id ASC`：id 是自增代理键，与 createdAt 可能逆序（时钟回拨等），
     * 按 id 升序截断会把最新的命中直接丢出候选集。该排序直接命中
     * `index_messages_sessionId_createdAt_id` 索引，无需临时 B-Tree。
     */
    const val SESSION_SEARCH_PREVIEW =
        "SELECT id, role, name, createdAt, length(content) AS codePointTotal, " +
            "max(1, instr(lower(content), lower(:needle)) - :backoff) AS windowStartCp, " +
            "substr(content, max(1, instr(lower(content), lower(:needle)) - :backoff), :windowChars) AS window " +
            "FROM messages WHERE sessionId = :sessionId AND content LIKE :pattern ESCAPE '\\' " +
            "ORDER BY createdAt DESC, id DESC LIMIT :limit"
}

/** 会话检索命中：只带有界预览窗口，不含完整正文。 */
data class MessageSearchHit(
    val id: Long,
    val role: String,
    val name: String?,
    val createdAt: Long,
    val codePointTotal: Int,
    /** 窗口起点（1-based 码点）；>1 说明正文前面还有内容。 */
    val windowStartCp: Int,
    val window: String
)

/**
 * 结果正文元数据（不含正文本身）。
 * [utf16Total] 为对外协议口径的总长度；[codePointTotal] 为 SQLite 口径。
 */
data class MessageContentMeta(
    val id: Long,
    val sessionId: Long,
    val role: String,
    val name: String?,
    val status: String,
    val codePointTotal: Int,
    val supplementaryTotal: Int
) {
    val utf16Total: Int get() = codePointTotal + supplementaryTotal
}