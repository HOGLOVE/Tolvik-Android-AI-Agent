package com.mobileagent.model

import com.mobileagent.util.WireJson
import kotlinx.serialization.Serializable
import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import kotlinx.serialization.builtins.ListSerializer

/**
 * 会话标题治理状态（DB v35）。
 *
 * 以前「自动命名」只靠 `WHERE title = :expectedTitle` 的条件更新判断能不能改名，
 * 一旦标题被兜底文案（首句前 20 字）填过，就无法区分「这是机器填的、允许纠正」
 * 和「这是用户改的、不许覆盖」。改成显式状态机后：pending 才允许自动命名，
 * done/failed/user 都是终态（failed 不自动重试，避免每次对话都打一次模型）。
 */
const val SESSION_TITLE_STATE_PENDING = "pending"
const val SESSION_TITLE_STATE_DONE = "done"
const val SESSION_TITLE_STATE_FAILED = "failed"
const val SESSION_TITLE_STATE_USER = "user"

/**
 * 会话种类（DB v37）：用户主会话 / 子代理运行会话。
 *
 * 与 [SESSION_TITLE_STATE_USER] 的字面值同为 `"user"` 但**语义无关**——那个是标题状态，
 * 这个是会话归属。刻意不复用同一个常量，避免以后改一边误伤另一边。
 */
const val SESSION_KIND_USER = "user"
const val SESSION_KIND_SUBAGENT = "subagent"

/** 标题来源：默认文案 / AI 自动生成 / 首句兜底 / 用户手动命名。 */
const val SESSION_TITLE_SOURCE_DEFAULT = "default"
const val SESSION_TITLE_SOURCE_AUTO = "auto"
const val SESSION_TITLE_SOURCE_FALLBACK = "fallback"

@Entity(
    tableName = "sessions",
    indices = [
        Index(value = ["personaId", "kind", "updatedAt"]),
        Index(value = ["kind", "updatedAt"]),
        Index(value = ["parentSessionId"])
    ]
)
@Serializable
data class SessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    /** 更早对话的压缩摘要（超阈值时自动生成）。 */
    val contextSummary: String? = null,
    /** 摘要已覆盖到的消息 id（含）：该 id 及之前的消息不再逐条发给模型。 */
    val summaryUpToId: Long? = null,
    /** 若本会话是从另一个会话创建的分支，记录来源会话 id。 */
    val branchFromId: Long? = null,
    /**
     * 绑定的 AI 助手（人设）id。-1 表示「默认助手」——它没有实体行，是合法的无助手桶，
     * 不能留 NULL 也不能用 0（0 是 Room 自增主键未赋值的哨兵值）。
     * 刻意不做 ForeignKey：给 sessions 加外键约束会触发 Room 重建表迁移（数据搬运风险），
     * 级联删除改在 PersonaRepository 里用事务实现。
     */
    val personaId: Long = -1,
    /**
     * 记忆自动整理的增量游标：只把该 id 之后的消息交给整理模型，避免每次重读同一段上下文。
     * 0 表示尚未整理过（下次从头算起）。
     */
    @ColumnInfo(defaultValue = "0") val memoryCursorId: Long = 0L,

    // ---- 会话级运行配置覆盖（1.23.42，DB v30）。null = 继承全局 ----
    /** 覆盖的供应商 id；与 [modelOverride] 成对写入，避免拿错 Key 打错端点。 */
    val providerOverride: String? = null,
    val modelOverride: String? = null,
    /** [com.mobileagent.model.ThinkingLevel] 的 name；未知值按继承处理。 */
    val thinkingOverride: String? = null,
    /** [com.mobileagent.model.PerfMode] 的 name；未知值按继承处理。 */
    val perfOverride: String? = null,
    /**
     * 覆盖的图像模型（DB v34）。null = 继承全局图像模型。
     *
     * 只覆盖模型名，不覆盖图像供应商：图像模型与图像供应商的成对关系由工具层处理（P2②）。
     * 这个默认值不是可选项——旧备份缺该键时靠它补 null；漏掉会让恢复抛
     * MissingFieldException 并被 BackupCodec.decode 的 runCatching 吞成「整份备份损坏」。
     */
    val imageModelOverride: String? = null,
    /** 视频模型覆盖（DB v40）；空/null = 继承全局视频模型。 */
    val videoModelOverride: String? = null,

    // ---- 标题治理状态机（1.23.82，DB v35）----
    /**
     * 标题状态：[SESSION_TITLE_STATE_PENDING] 才允许自动命名；其余为终态。
     *
     * `@ColumnInfo(defaultValue = "'pending'")` 的单引号不能省：这是 SQL 字面量，
     * Room 会原样写进建表语句与 schema JSON。写成 `"pending"` 会生成
     * `DEFAULT pending`（SQLite 直接语法错），且与迁移 34→35 里的
     * `DEFAULT 'pending'` 不一致，启动校验报 "Migration didn't properly handle: sessions"。
     * 旧备份缺该键时也靠这个默认值补，避免恢复整份失败。
     */
    @ColumnInfo(defaultValue = "'pending'")
    val titleState: String = SESSION_TITLE_STATE_PENDING,
    /** 标题来源：default / auto / fallback / user。人工命名后永远不再被自动覆盖。 */
    @ColumnInfo(defaultValue = "'default'")
    val titleSource: String = SESSION_TITLE_SOURCE_DEFAULT,
    /** 已消耗的自动命名次数（CAS 用）：每次抢占成功 +1，防止失败反复重试烧模型额度。 */
    @ColumnInfo(defaultValue = "0") val titleAttempts: Int = 0,

    // ---- 会话归属（1.23.108，DB v37）----
    /**
     * 会话种类：[SESSION_KIND_USER] 用户主会话；[SESSION_KIND_SUBAGENT] 子代理运行会话。
     *
     * 子代理从「跑完即丢的内存 store」改成落库（批次 B-1/B-2）后，它的会话必须能
     * 和用户主会话区分开——否则用户会在抽屉里看到一堆「子代理会话」混在自己的列表里。
     * 抽屉查询（[com.mobileagent.data.repo.ChatRepository.observeSessions] →
     * `SessionDao.observeByPersona`）据此过滤。
     *
     * `@ColumnInfo(defaultValue = "'user'")` 的单引号不能省（同 titleState 的教训）：
     * 这是 SQL 字面量，写成 `"user"` 会生成 `DEFAULT user`（SQLite 语法错），
     * 且与迁移 36→37 里的 `DEFAULT 'user'` 不一致，启动校验报
     * "Migration didn't properly handle: sessions"。默认值 'user' 保证既有行
     * 全部视为用户会话——升级后抽屉内容不变。
     */
    @ColumnInfo(defaultValue = "'user'")
    val kind: String = SESSION_KIND_USER,

    // ---- 子代理归属（1.23.108，DB v38）----
    /**
     * 子代理会话所属的父会话 id；用户主会话恒为 null。
     *
     * ## 为什么不能靠 `kind` 反查
     *
     * [kind] 只说明「这是一条子代理会话」，不说明它是**哪次对话**派出来的。
     * 用户删掉某个会话时，必须连带清掉它名下的子代理会话——否则那些行会永久残留：
     * 抽屉按 `kind = 'user'` 过滤，它们不显示；`SubAgentSessionPruner` 只按条数保留
     * 最近 N 条，陈年的照样占着 sessions/messages 两表。等于删不掉的隐形垃圾。
     *
     * ## 为什么不用 ForeignKey
     *
     * 与 [personaId] 同一个理由：给 sessions 加外键会触发 Room 重建表迁移
     * （数据搬运风险），而 Room 默认又不开启 `PRAGMA foreign_keys`，
     * 级联删除本来就不会生效。所以级联一律在
     * [com.mobileagent.data.repo.ChatRepository.deleteSession] 里用事务显式实现。
     *
     * ## 为什么可空且不带 DEFAULT
     *
     * 可空列 ALTER TABLE 不需要 DEFAULT：既有行读出来就是 null，正是「用户主会话」
     * 的语义。若设 `DEFAULT 0` 会让所有老会话看起来都归属于 id=0 的会话。
     */
    val parentSessionId: Long? = null
)

@Entity(
    tableName = "messages",
    foreignKeys = [
        ForeignKey(
            entity = SessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    // (sessionId, createdAt, id) 复合索引：observeRecent 的 WHERE sessionId = ? 后接
    // ORDER BY createdAt DESC, id DESC，单列索引能过滤却不能供排序，翻页每次都建临时 B-Tree。
    // 最左前缀仍覆盖 countBySession / observeBySession 的 WHERE sessionId = ?，故替换而非叠加。
    indices = [
        Index(value = ["sessionId", "createdAt", "id"]),
        // 工具调用结果回填（1.23.46）：ToolCallDao 按 toolCallId 回查 tool 消息。
        // 没有这条索引，打开长会话时每条工具记录都要全表扫 messages，万级行会明显卡顿。
        Index("toolCallId")
    ]
)
@Serializable
data class MessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: Long,
    val role: String,
    val content: String,
    val toolCallsJson: String?,
    val toolCallId: String?,
    val name: String?,
    val model: String?,
    val status: String,
    val createdAt: Long,
    /** 附件列表的 JSON（用户消息与助手消息均可使用）。 */
    val attachmentsJson: String? = null,
    /** 该助手消息的思考过程（部分模型有）。 */
    val reasoningContent: String? = null,
    val promptTokens: Int? = null,
    val completionTokens: Int? = null,
    /** 命中缓存的输入 token（已含在 promptTokens 内），供应商不回时为 null。 */
    val cachedTokens: Int? = null,
    /** 本次请求总耗时（毫秒）。 */
    val durationMs: Long? = null,
    /** 首个正文 token 的延迟（毫秒），非流式时为 null。 */
    val firstTokenMs: Long? = null,
    /** 思考耗时（毫秒）。 */
    val reasoningMs: Long? = null,
    /** Opaque provider-native server tool trace (e.g. DeepSeek web search), JSON encoded. */
    val serverToolCallsJson: String? = null,
    /** Opaque provider citation annotations, JSON encoded. */
    val annotationsJson: String? = null
)

/** 一条消息的附件。图片走多模态发送，文本文件内容并入消息。 */
@Serializable
data class Attachment(
    /** 应用私有目录内的绝对路径。 */
    val path: String,
    val name: String,
    val mime: String,
    val kind: String
) {
    companion object {
        const val KIND_IMAGE = "image"
        const val KIND_VIDEO = "video"
        const val KIND_TEXT = "text"
        const val KIND_OTHER = "other"
    }
}

private val attachmentJson = WireJson.parsing

fun encodeAttachments(items: List<Attachment>): String? =
    items.takeIf { it.isNotEmpty() }
        ?.let { attachmentJson.encodeToString(ListSerializer(Attachment.serializer()), it) }

fun decodeAttachments(raw: String?): List<Attachment> {
    if (raw.isNullOrBlank()) return emptyList()
    return runCatching {
        attachmentJson.decodeFromString(ListSerializer(Attachment.serializer()), raw)
    }.getOrDefault(emptyList())
}

@Entity(
    tableName = "tool_calls",
    foreignKeys = [
        ForeignKey(
            entity = MessageEntity::class,
            parentColumns = ["id"],
            childColumns = ["messageId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("messageId")]
)
@Serializable
data class ToolCallEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val messageId: Long,
    val name: String,
    val argsJson: String,
    val resultText: String,
    val ok: Boolean,
    val elapsedMs: Long,
    val createdAt: Long,
    /**
     * 这次调用的权限决策来源，取值见 [TOOL_DECISION_AUTO_ALLOW] 等常量。
     *
     * 非空列必须带 DEFAULT：`MIGRATION_27_28` 用 `DEFAULT 'unknown'` 补列，
     * v27 及更早的历史行升级后一律是 unknown（当时没有记录，无从追溯），
     * 界面把它显示成「未记录」而不是猜一个值。
     */
    @ColumnInfo(defaultValue = "'unknown'") val decision: String = TOOL_DECISION_UNKNOWN,
    /**
     * 供应商协议里的调用 id（`call_xxx`），1.23.45 起用于关联同一次调用的 tool 消息。
     *
     * 之前整段结果文本被**同时**写进这里和 `messages.content`，工具输出往往是库里最大的
     * 文本，等于每轮多存一份。现在只存这半边键，正文只留在 messages 一处，
     * 读取时按本列回查（见 `ToolCallDao` 的 COALESCE 查询）。
     * 高版本升级上来的旧行本列为空串，正文仍从 resultText 读，历史记录不受影响。
     */
    @ColumnInfo(defaultValue = "''") val toolCallId: String = ""
)

/** 决策来源：全局「允许」且非高危工具，直接执行。 */
const val TOOL_DECISION_AUTO_ALLOW = "auto_allow"

/** 决策来源：弹了确认，用户点了「允许一次」。 */
const val TOOL_DECISION_USER_ALLOW = "user_allow"

/** 决策来源：用户点了「本次运行内总是允许」（或已在本次运行的允许集合里）。 */
const val TOOL_DECISION_SESSION_ALLOW = "session_allow"

/** 决策来源：弹了确认，用户点了「拒绝」。 */
const val TOOL_DECISION_USER_DENY = "user_deny"

/** 决策来源：无人值守（子代理/定时任务）自动拒绝，或全局「禁用工具」直接拦下。 */
const val TOOL_DECISION_AUTO_DENY = "auto_deny"

/** 决策来源：弹了确认但结果未记录时的兜底值。 */
const val TOOL_DECISION_ASK = "ask"

/** 决策来源：历史行（v27 及更早）与未知取值的兜底，迁移 DEFAULT 也是它。 */
const val TOOL_DECISION_UNKNOWN = "unknown"

@Entity(tableName = "personas")
@Serializable
data class PersonaEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val systemPrompt: String,
    val createdAt: Long,
    val updatedAt: Long,
    // 以下均为可空覆盖项：为空表示“跟随全局”
    val avatarPath: String? = null,
    val workspaceUri: String? = null,
    val model: String? = null,
    val temperature: Double? = null,
    val streamEnabled: Boolean? = null,
    val maxToolRounds: Int? = null,
    val thinkingLevel: String? = null,
    val enabledToolsJson: String? = null,
    // 子代理覆盖项：为空表示跟随全局
    val subAgentModel: String? = null,
    val subAgentToolsJson: String? = null,
    val subAgentMaxRounds: Int? = null,
    // 记忆策略：默认全部启用 + 允许自动提炼（兼容旧数据与备份）
    @ColumnInfo(defaultValue = "'all'") val memoryMode: String = PERSONA_MEMORY_ALL,
    @ColumnInfo(defaultValue = "1") val autoMemoryEnabled: Boolean = true
) {
    /** 归一化记忆策略值，未知值兜底回「全部启用」。 */
    fun normalizedMemoryMode(): String = when (memoryMode) {
        PERSONA_MEMORY_GLOBAL_ONLY -> PERSONA_MEMORY_GLOBAL_ONLY
        PERSONA_MEMORY_OFF -> PERSONA_MEMORY_OFF
        else -> PERSONA_MEMORY_ALL
    }

    /** 该助手是否允许对话后自动提炼新记忆（仅「全部启用」且开关打开时允许）。 */
    fun allowsAutoMemory(): Boolean =
        normalizedMemoryMode() == PERSONA_MEMORY_ALL && autoMemoryEnabled
}

/** 助手记忆策略：全部启用（专属 + 全局）。 */
const val PERSONA_MEMORY_ALL = "all"
/** 助手记忆策略：仅使用全局记忆（屏蔽本助手专属记忆与自动提炼）。 */
const val PERSONA_MEMORY_GLOBAL_ONLY = "global_only"
/** 助手记忆策略：完全关闭（不读取专属和全局记忆，也不自动提炼）。 */
const val PERSONA_MEMORY_OFF = "off"

@Entity(
    tableName = "memories",
    indices = [
        Index(value = ["personaId", "enabled"]),
        Index(value = ["enabled", "supersededBy", "expiresAt"]),
        // normalized 单列索引：add/update/insertAuto 每次去重都是
        // `SELECT COUNT(*) FROM memories WHERE normalized = ?`，无索引即全表扫，
        // 随记忆条数线性变慢。显式指定 name，避免 Room 自动命名与迁移 DDL 不一致。
        Index(value = ["normalized"], name = "index_memories_normalized")
    ]
)
@Serializable
data class MemoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val content: String,
    /**
     * 归一化影子列（P2-13②）：写入时由 Kotlin 侧 [com.mobileagent.data.repo.normalizeMemory]
     * 算好并落库，SQL 只做等值比较。这样去重口径**只有一个实现**，不再有
     * 「SQL 的 replace 集合」与「Kotlin 的 isWhitespace 集合」两侧不等的问题。
     *
     * 迁移前的旧行由 `MIGRATION_24_25` 逐行用同一个函数回填；备份恢复路径
     * （[com.mobileagent.data.backup.BackupManager]）也会在入库前重算，故任何来源
     * 的空白变体都不会绕过 add 去重。
     */
    @ColumnInfo(defaultValue = "''") val normalized: String = "",
    val category: String,
    val pinned: Boolean = false,
    val enabled: Boolean = true,
    /** 归属助手 id；null 表示全局（所有助手共享）。 */
    val personaId: Long? = null,
    val createdAt: Long,
    val updatedAt: Long,
    /**
     * 记忆来源，见 MEMORY_SOURCE_*：manual（用户手输）/ auto（摘要自动抽取）/
     * tool（模型调用 memory 工具写入）/ summary（上下文压缩沉淀）/ import（备份导入）。
     */
    @ColumnInfo(defaultValue = "'manual'") val source: String = MEMORY_SOURCE_MANUAL,
    /** 置信度 0..100：auto 抽取的默认低于 manual，命中即被使用会小幅上调。 */
    @ColumnInfo(defaultValue = "100") val confidence: Int = 100,
    /** 被检索注入的次数，参与轻加权（封顶 0.15 分）。 */
    @ColumnInfo(defaultValue = "0") val useCount: Int = 0,
    /** 最后一次被注入的时间戳（0 = 从未使用）。 */
    @ColumnInfo(defaultValue = "0") val lastUsedAt: Long = 0L,
    /** 关键词（逗号分隔），用于检索字段加权与冲突判定；空串表示未提取。 */
    @ColumnInfo(defaultValue = "''") val keywords: String = "",
    /** 过期时间戳（0/null = 永不过期），episodic 记忆用。 */
    val expiresAt: Long? = null,
    /** 已被哪条记忆取代：非空即视为「已推翻」，检索时排除，但保留原文可追溯。 */
    val supersededBy: Long? = null,
    /** 与哪条记忆冲突，待用户确认（「待确认」视图用）。 */
    val conflictWith: Long? = null,
    /**
     * 语义向量（P2-2 B）：该条记忆的嵌入向量，序列化成逗号分隔的小数存文本。
     *
     * 存文本而非 BLOB 是为了不引本地推理/向量库依赖，也不新增复杂列类型；
     * 维度一般只有几百到几千，单条几 KB 量级，可接受。
     */
    @ColumnInfo(defaultValue = "''") val embedding: String = "",
    /** 向量维度；0 = 没有向量。与 [embedding] 的长度一致才对得上。 */
    @ColumnInfo(defaultValue = "0") val embeddingDim: Int = 0,
    /** 生成该向量的模型名：换模型后旧向量作废（维度/语义空间都不兼容）。 */
    @ColumnInfo(defaultValue = "''") val embeddingModel: String = ""
)

/**
 * 「默认助手」的会话桶。默认助手没有 personas 实体行（id=-1 只是 AppSettings 里的哨兵），
 * 所以会话的 personaId = -1 表示「无助手/默认助手」，是合法值而不是空值。
 */
const val DEFAULT_PERSONA_ID = -1L

/** 记忆来源（1.21.18）：用户手动输入 / 记忆页新建。 */
const val MEMORY_SOURCE_MANUAL = "manual"

/** 记忆来源：摘要模型从对话里自动抽取。置信度默认低于 manual，便于后续被覆盖。 */
const val MEMORY_SOURCE_AUTO = "auto"

/** 记忆来源：模型主动调用 `memory` 工具写入（用户明确要求「记住」）。 */
const val MEMORY_SOURCE_TOOL = "tool"

/** 记忆来源：上下文压缩沉淀出的会话摘要。 */
const val MEMORY_SOURCE_SUMMARY = "summary"

/** 记忆来源：备份导入。 */
const val MEMORY_SOURCE_IMPORT = "import"

const val MEMORY_PREF = "pref"
const val MEMORY_FACT = "fact"
const val MEMORY_PROJECT = "project"
const val MEMORY_OTHER = "other"

const val TASK_TYPE_AI = "ai"
const val TASK_TYPE_SHELL = "shell"
const val SCHEDULE_DAILY = "daily"
const val SCHEDULE_INTERVAL = "interval"
const val SCHEDULE_WEEKLY = "weekly"

/** 定时任务：到点后执行一次 AI 提示词或 shell 命令。 */
@Entity(tableName = "scheduled_tasks")
@Serializable
data class ScheduledTaskEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val type: String,
    val payload: String,
    /** AI 任务使用的助手 id；null=默认助手。 */
    val personaId: Long? = null,
    val scheduleType: String,
    val hour: Int = 8,
    val minute: Int = 0,
    val intervalMinutes: Int = 60,
    /** 每周模式的星期几（1=周一 … 7=周日）。 */
    val weekday: Int = 1,
    /** AI 任务引用的 Skill id；null=不引用。Skill 的 SKILL.md 会作为提示词前缀注入。 */
    val skillId: String? = null,
    val enabled: Boolean = true,
    val lastRunAt: Long? = null,
    val lastResult: String? = null,
    val createdAt: Long,
    val updatedAt: Long
)

/**
 * 定时任务的一次执行历史（WP-3.3）。
 *
 * 与 [ScheduledTaskEntity] 分离：任务行只保留「最近一次」结果（lastRunAt/lastResult），
 * 历史另存一张表，避免任务行随执行次数膨胀。taskId 刻意**不做外键**——任务删除后
 * 历史仍要留着追溯，且加外键会触发 Room 重建表迁移。
 * [taskTitle] 是执行时的快照，任务后来改名也不影响历史可读性。
 */
@Entity(
    tableName = "scheduled_runs",
    indices = [Index("taskId"), Index("startedAt")]
)
@Serializable
data class ScheduledRunEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val taskId: Long,
    val taskTitle: String,
    val type: String,
    val startedAt: Long,
    val finishedAt: Long,
    val ok: Boolean,
    /** 结果摘要（成功为回复文本，失败为错误文本），与任务的 lastResult 同源。 */
    val result: String,
    /** 第几次尝试（WorkManager runAttemptCount，0 起）。 */
    val attempt: Int = 0
)

/** 执行历史保留多少天（WP-3.3）。超期的行在执行后异步清理，防止历史无限增长。 */
const val SCHEDULED_RUN_RETENTION_DAYS = 30

/** 执行历史最多保留多少条（双保险：即使短时间内高频执行也有上限）。 */
const val SCHEDULED_RUN_MAX_ROWS = 500

/** 历史保留窗口起点（毫秒）；纯函数便于单测。 */
fun scheduledRunRetentionStart(now: Long, days: Int = SCHEDULED_RUN_RETENTION_DAYS): Long =
    now - days * 24L * 60 * 60 * 1000

/** 一次对话请求的 token 用量（子代理、定时任务同样计入）。 */
@Entity(
    tableName = "token_stats",
    indices = [Index("createdAt"), Index("model")]
)
@Serializable
data class TokenStatEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val createdAt: Long,
    val providerId: String,
    /** 记录当时的供应商显示名，改设置不影响历史。 */
    val providerName: String,
    val model: String,
    /** 供应商不回 usage 时 token 为 0，仅次数有效。 */
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cachedTokens: Int = 0,
    val retries: Int = 0,
    val ok: Boolean = true,
    /** Anthropic 等协议返回的建缓存输入 token 数；默认 0 兼容旧记录与旧备份。 */
    @ColumnInfo(defaultValue = "0") val cacheCreationTokens: Int = 0,
    /** 是否为热轮（同一 run 内 round > 1 或命中会话前缀的后续请求）；默认 false 兼容旧记录。 */
    @ColumnInfo(defaultValue = "0") val isWarmRound: Boolean = false
)

/**
 * 已删除调用记录的「历史累计」存档行。
 *
 * 删除记录（单条 / 范围 / 清空）只清记录列表，汇总/趋势/分组要保留历史累计，
 * 所以删除前先把这些行的贡献累加进本表。主键 (dimension, timeBucket, groupKey)：
 *   - [DIM_DAY] / [DIM_HOUR]：timeBucket = 本地日 / 本地小时起始毫秒，groupKey 空 → 汇总与趋势
 *   - [DIM_PROVIDER] / [DIM_MODEL]：timeBucket = 所属本地日起始毫秒，groupKey = 分组名 → 分组统计
 * day 维度把每条记录完整划分一次，汇总与「按天」趋势都从它取数；
 * timeBucket 一律带时间，读取时按当前范围 `timeBucket >= rangeStart` 过滤，
 * 删掉的记录只会留在它原本所属的时间范围内，切范围时不会串到别处。
 */
@Entity(
    tableName = "token_stats_archive",
    primaryKeys = ["dimension", "timeBucket", "groupKey"]
)
@Serializable
data class TokenStatArchiveEntity(
    val dimension: String,
    /** 毫秒数的字符串（本地日 / 本地小时起点）。 */
    val timeBucket: String,
    /** 分组名；day/hour 维度为空串。模型名允许为空串，读取时再本地化。 */
    val groupKey: String,
    val promptTokens: Long = 0,
    val completionTokens: Long = 0,
    val cachedTokens: Long = 0,
    /** 调用次数。 */
    val calls: Int = 0,
    val retries: Int = 0,
    val okCount: Int = 0,
    @ColumnInfo(defaultValue = "0") val cacheCreationTokens: Long = 0,
    @ColumnInfo(defaultValue = "0") val warmPromptTokens: Long = 0,
    @ColumnInfo(defaultValue = "0") val warmCachedTokens: Long = 0,
    @ColumnInfo(defaultValue = "0") val coldPromptTokens: Long = 0,
    @ColumnInfo(defaultValue = "0") val coldCachedTokens: Long = 0
) {
    /** 同维度同桶的两行相加（数值累加，键不变）。 */
    operator fun plus(other: TokenStatArchiveEntity): TokenStatArchiveEntity = copy(
        promptTokens = promptTokens + other.promptTokens,
        completionTokens = completionTokens + other.completionTokens,
        cachedTokens = cachedTokens + other.cachedTokens,
        calls = calls + other.calls,
        retries = retries + other.retries,
        okCount = okCount + other.okCount,
        cacheCreationTokens = cacheCreationTokens + other.cacheCreationTokens,
        warmPromptTokens = warmPromptTokens + other.warmPromptTokens,
        warmCachedTokens = warmCachedTokens + other.warmCachedTokens,
        coldPromptTokens = coldPromptTokens + other.coldPromptTokens,
        coldCachedTokens = coldCachedTokens + other.coldCachedTokens
    )

    companion object {
        const val DIM_DAY = "day"
        const val DIM_HOUR = "hour"
        const val DIM_PROVIDER = "provider"
        const val DIM_MODEL = "model"
    }
}

/** 收藏的消息（跨会话）。 */
@Entity(tableName = "favorites")
@Serializable
data class FavoriteEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val content: String,
    val role: String,
    val model: String? = null,
    val createdAt: Long
)

/** 待办事项（全局单份清单）。 */
@Entity(tableName = "todos")
@Serializable
data class TodoEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val text: String,
    val done: Boolean = false,
    val createdAt: Long
)

/** 设备自动化脚本：一串可重放的界面操作步骤。 */
@Entity(tableName = "device_scripts")
@Serializable
data class DeviceScriptEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val stepsJson: String,
    val createdAt: Long
)

/** 任务状态：进行中（每轮上下文里的状态块与检查点都从它渲染）。 */
const val TASK_RUNNING = "RUNNING"

/** 任务状态：模型调 task(complete) 正常收尾。 */
const val TASK_COMPLETED = "COMPLETED"

/** 任务状态：强停/模型认输（task(fail) 或防空转 FORCE_STOP）。 */
const val TASK_FAILED = "FAILED"

/** 任务状态：用户停止、进程被杀对账、请求失败——可恢复语义。 */
const val TASK_INTERRUPTED = "INTERRUPTED"

/**
 * 任务状态记忆（RC1：任务状态显式化）。
 *
 * 目标/计划/约束/检查点全部放在消息流之外的持久化字段里——裁剪与摘要天然碰不到它。
 * 每轮上下文里的「任务状态块」、中断恢复注入、检查点都从这里渲染，见
 * [com.mobileagent.data.task.TaskStateBlock] 与 [com.mobileagent.data.task.TaskCheckpoint]。
 */
@Entity(tableName = "task_states", indices = [Index("sessionId", "status")])
@Serializable
data class TaskStateEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: Long,
    /** 任务目标（taskSeed 口径：userText 或 taskSeedOf 合成）。 */
    val goal: String,
    val status: String = TASK_RUNNING,
    /** 计划步骤 JSON：List<[com.mobileagent.data.task.TaskStep]>。 */
    val planJson: String? = null,
    /** 用户中途补充的关键约束（task(pin)），JSON 字符串数组，每条 ≤300 字符，最多 5 条。 */
    val constraintsJson: String? = null,
    /** 模型/系统写入的补充说明（环境、坑、产物位置），覆盖式。 */
    val notes: String? = null,
    /** 最近一次检查点 JSON（[com.mobileagent.data.task.TaskCheckpoint]）。 */
    val checkpointJson: String? = null,
    /** 触发这次任务的用户消息 id。 */
    val seedMessageId: Long? = null,
    val createdAt: Long,
    val updatedAt: Long
)

const val ROLE_USER = "user"
const val ROLE_ASSISTANT = "assistant"
const val ROLE_TOOL = "tool"
const val ROLE_SYSTEM = "system"

const val STATUS_OK = "ok"
const val STATUS_ERROR = "error"
const val STATUS_STREAMING = "streaming"

/**
 * 助手消息「中断态」（1.24.9）：模型只给出一段计划/说明，任务并未完成。
 *
 * 由 AgentRunner 在熔断命中 / 上下文预算耗尽时写入（[com.mobileagent.agent.AgentRunner]）。
 * UI 据此在气泡尾部显示「上下文耗尽，任务未完成」与「继续」按钮。
 * 不得与 [STATUS_ERROR] 混用：这条消息的正文是有效的进度说明，续推时仍要回灌给模型。
 */
const val STATUS_INTERRUPTED = "interrupted"
