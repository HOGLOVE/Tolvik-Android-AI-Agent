package com.mobileagent.data.repo

import com.mobileagent.model.MEMORY_FACT
import com.mobileagent.model.MEMORY_OTHER
import com.mobileagent.model.MEMORY_PREF
import com.mobileagent.model.MEMORY_PROJECT
import com.mobileagent.model.MEMORY_SOURCE_AUTO
import com.mobileagent.model.MemoryEntity
import kotlin.math.max

/** 一次抽取最多接受几条候选（模型偶尔多写，多余的丢掉）。 */
const val MEMORY_MAX_CANDIDATES = 3

/** 喂给抽取模型做比对时最多列出多少条已有记忆（控制 token）。原在 MemoryDirective.kt，随死代码清理迁入。 */
const val MEMORY_MAX_PROMPT_ITEMS = 60

/** 判定「同一件事的新版本」的最低词面相似度。 */
const val SUPERSEDE_MIN_SIMILARITY = 0.60

/** 相似度落在 [CONFLICT_MIN_SIMILARITY, SUPERSEDE_MIN_SIMILARITY)：疑似冲突，记 conflictWith 并降置信度。 */
const val CONFLICT_MIN_SIMILARITY = 0.42

/** 自动抽取条目的默认置信度。 */
const val AUTO_MEMORY_CONFIDENCE = 80

/** 与已有条目疑似冲突时下调后的置信度。 */
const val CONFLICT_MEMORY_CONFIDENCE = 60

/** 抽取阶段的一条候选：正文 + 归一化后的类别。 */
data class MemoryCandidate(val content: String, val category: String = MEMORY_OTHER)

/** 一天毫秒数，TTL 换算用。 */
private const val DAY_MS = 24L * 60L * 60L * 1000L

/**
 * 自动抽取记忆的存活期（毫秒），按类别区分；`0` 表示永不过期。
 *
 * 为什么必须给 auto 记忆设 TTL：实测 1260 条有效记忆里 1240 条（98.4%）是 auto 抽取，
 * 其中 `expiresAt` 非空的是 **0 条** —— 字段、索引、召回侧过滤全都在，就是没人写值，
 * 过期机制长期空转，库只增不减。这里补上写入侧。
 *
 * 分档依据是「结论多久会失效」：
 * - [MEMORY_PROJECT]：项目状态变得最快（版本号、进行中的任务），30 天足够覆盖一个迭代周期；
 * - [MEMORY_FACT]：客观事实相对稳定，90 天；
 * - [MEMORY_PREF]：用户偏好是长期属性，过期会误删，永不过期；
 * - [MEMORY_OTHER]：分不清类别，保守起见永不过期。
 *
 * 只作用于 `source = auto` 的条目；用户手输（manual）与工具写入（tool）的永不过期，
 * 见 [autoMemoryTtlMs] 的调用点 [MemoryRepository.insertAuto]。
 */
const val MEMORY_TTL_PROJECT_MS = 30L * DAY_MS
const val MEMORY_TTL_FACT_MS = 90L * DAY_MS
const val MEMORY_TTL_PREF_MS = 0L
const val MEMORY_TTL_OTHER_MS = 0L

/**
 * 该类别自动记忆的存活期（毫秒）；`0` = 永不过期。
 *
 * 纯函数、无 Android 依赖，便于 JVM 单测直接断言分档口径。
 */
fun autoMemoryTtlMs(category: String): Long = when (category) {
    MEMORY_PROJECT -> MEMORY_TTL_PROJECT_MS
    MEMORY_FACT -> MEMORY_TTL_FACT_MS
    MEMORY_PREF -> MEMORY_TTL_PREF_MS
    else -> MEMORY_TTL_OTHER_MS
}

/**
 * 算出写入时的 [MemoryEntity.expiresAt]：`null` 表示永不过期。
 *
 * 返回 `null` 而非 `0`：`expiresAt` 是 `Long?`，`null` 是「从未设过」的原生语义，
 * 而 `0` 在召回侧虽同样被当作永不过期，却会让「有没有设过 TTL」无法区分。
 */
fun autoMemoryExpiresAt(category: String, now: Long): Long? {
    val ttl = autoMemoryTtlMs(category)
    return if (ttl <= 0L) null else now + ttl
}

/**
 * MERGE 覆盖已有条目时应写入的 [MemoryEntity.expiresAt]。
 *
 * 合并＝「这条结论被更新、仍然有效」，所以 auto 条目要按类别**重算**到期时间；
 * 否则 `updatedAt` 前进而 `expiresAt` 停在旧值，刚更新过的记忆会比不更新时更早被清掉。
 *
 * 非 auto 来源（manual / tool / summary / import）一律**原样保留**当前值：
 * 用户手写的记忆不该因为被自动抽取合并过一次就突然获得过期时间。
 *
 * @param source 目标条目当前的 [MemoryEntity.source]。
 * @param currentExpiresAt 目标条目当前的到期时间，非 auto 时原样返回。
 */
fun autoMemoryExpiresAtForMerge(
    source: String,
    category: String,
    currentExpiresAt: Long?,
    now: Long,
): Long? = if (source == MEMORY_SOURCE_AUTO) {
    autoMemoryExpiresAt(category, now)
} else {
    currentExpiresAt
}

/** 写入决策的四种落点。 */
enum class IngestAction { ADD, MERGE, SUPERSEDE, SKIP }

/**
 * 一条候选最终怎么落库。
 *
 * - [IngestAction.ADD]：新增（[conflictWithId] 非空表示与某条已有记忆疑似冲突，双向互指）
 * - [IngestAction.MERGE]：覆盖 [targetId] 的正文（同一件事说得更全）
 * - [IngestAction.SUPERSEDE]：新增一条并把 [targetId] 标记 [MemoryEntity.supersededBy]（版本更替，旧条目保留可追溯）
 * - [IngestAction.SKIP]：库里已有同样或更全的说法，不写
 */
data class IngestDecision(
    val action: IngestAction,
    val content: String,
    val category: String = MEMORY_OTHER,
    val targetId: Long? = null,
    val conflictWithId: Long? = null,
    val confidence: Int = AUTO_MEMORY_CONFIDENCE,
) {
    val writesMemory: Boolean get() = action != IngestAction.SKIP
}

private val CATEGORY_ALIASES: Map<String, String> = mapOf(
    "fact" to MEMORY_FACT, "事实" to MEMORY_FACT,
    "pref" to MEMORY_PREF, "preference" to MEMORY_PREF, "偏好" to MEMORY_PREF,
    "project" to MEMORY_PROJECT, "项目" to MEMORY_PROJECT,
    "other" to MEMORY_OTHER, "其他" to MEMORY_OTHER,
)

/** 把模型写的类别（中英文、大小写各异）收敛到四值域，认不出的一律 other。 */
fun normalizeMemoryCategory(raw: String): String =
    CATEGORY_ALIASES[raw.trim().lowercase()] ?: MEMORY_OTHER

/**
 * 解析抽取模型的输出：每行 `类别 | 内容`，也容忍 `类别: 内容`、前导 `- ` 与「NONE」。
 * 行数超 [max] 截断，内容重复的去重。
 */
fun parseMemoryCandidates(raw: String, max: Int = MEMORY_MAX_CANDIDATES): List<MemoryCandidate> {
    if (raw.isBlank()) return emptyList()
    return raw.lineSequence()
        .map { it.trim().removePrefix("- ").removePrefix("* ").trim() }
        .filter { it.isNotEmpty() && !it.equals("NONE", ignoreCase = true) }
        .mapNotNull { line ->
            val cut = line.indexOfFirst { it == '|' || it == '｜' || it == ':' || it == '：' }
            val category = if (cut > 0) normalizeMemoryCategory(line.substring(0, cut)) else MEMORY_OTHER
            val body = if (cut > 0) line.substring(cut + 1).trim() else line
            if (body.length < 2) null else MemoryCandidate(body, category)
        }
        .distinctBy { it.content }
        .take(max)
        .toList()
}

/** 抽 token：非中文连续字母数字串（小写）+ 连续中文片段的 2-gram，避免跨英文/标点拼出伪词。 */
private fun ingestTokens(text: String): Set<String> {
    val out = HashSet<String>()
    val word = StringBuilder()
    val cjkRun = StringBuilder()
    fun flushWord() {
        if (word.length >= 2) out.add(word.toString().lowercase())
        word.setLength(0)
    }
    fun flushCjk() {
        if (cjkRun.length == 2) {
            out.add(cjkRun.toString())
        } else if (cjkRun.length >= 3) {
            for (i in 0 until cjkRun.length - 1) {
                out.add(cjkRun.substring(i, i + 2))
            }
        }
        cjkRun.setLength(0)
    }
    for (ch in text) {
        when {
            ch.code in 0x4E00..0x9FFF -> {
                flushWord()
                cjkRun.append(ch)
            }
            ch.isLetterOrDigit() -> {
                flushCjk()
                word.append(ch)
            }
            else -> {
                flushWord()
                flushCjk()
            }
        }
    }
    flushWord()
    flushCjk()
    return out
}

/** 词面 Jaccard：两条记忆 token 交集 / 并集；任一为空返回 0。 */
fun memorySimilarity(a: String, b: String): Double =
    jaccardSimilarity(ingestTokens(a), ingestTokens(b))

private fun jaccardSimilarity(ta: Set<String>, tb: Set<String>): Double {
    if (ta.isEmpty() || tb.isEmpty()) return 0.0
    val inter = ta.count { it in tb }
    return inter.toDouble() / (ta.size + tb.size - inter)
}

/**
 * 抽取 → 决策的第二段（本地规则，不耗一次模型调用，可单测）。
 *
 * 顺序很重要：先看「是不是同一件事」（[isSameMemory]，归一化相等或短句被长句包含），
 * 再看词面相似度够不够覆盖（SUPERSEDE），最后才落到 ADD。
 * 已被取代（supersededBy 非空）或已停用的条目一律不参与比较 —— 否则同一条会被反复覆盖出链。
 */
fun decideIngest(candidate: MemoryCandidate, existing: List<MemoryEntity>): IngestDecision {
    val content = candidate.content.trim()
    if (content.length < 2) {
        return IngestDecision(IngestAction.SKIP, content, candidate.category, confidence = 0)
    }
    val active = existing.filter { it.supersededBy == null && it.enabled }

    val duplicate = active.firstOrNull { isSameMemory(it.content, content) }
    if (duplicate != null) {
        return if (content.length > duplicate.content.trim().length + 4) {
            IngestDecision(
                action = IngestAction.MERGE,
                content = content,
                category = duplicate.category,
                targetId = duplicate.id,
                confidence = max(duplicate.confidence, AUTO_MEMORY_CONFIDENCE),
            )
        } else {
            IngestDecision(
                action = IngestAction.SKIP,
                content = duplicate.content,
                category = duplicate.category,
                targetId = duplicate.id,
                confidence = duplicate.confidence,
            )
        }
    }

    val candidateTokens = ingestTokens(content)
    val nearest = active
        .map { it to jaccardSimilarity(ingestTokens(it.content), candidateTokens) }
        .maxByOrNull { it.second }

    if (nearest != null && nearest.second >= SUPERSEDE_MIN_SIMILARITY) {
        return IngestDecision(
            action = IngestAction.SUPERSEDE,
            content = content,
            category = candidate.category,
            targetId = nearest.first.id,
        )
    }

    val conflict = nearest?.takeIf { it.second >= CONFLICT_MIN_SIMILARITY }?.first
    return IngestDecision(
        action = IngestAction.ADD,
        content = content,
        category = candidate.category,
        conflictWithId = conflict?.id,
        confidence = if (conflict != null) CONFLICT_MEMORY_CONFIDENCE else AUTO_MEMORY_CONFIDENCE,
    )
}
