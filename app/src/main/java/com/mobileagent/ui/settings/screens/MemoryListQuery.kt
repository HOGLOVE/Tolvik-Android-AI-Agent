package com.mobileagent.ui.settings.screens

import com.mobileagent.model.MemoryEntity

/**
 * 记忆页的分档：当前在用 / 待确认冲突 / 已归档 / 待清理。
 *
 * 分档互斥且穷尽：任何一条记忆有且只有一个归属，避免同一条在两处重复出现。
 * [STALE] 是「当前在用」的子集里挑出来的可疑条目，因此它**优先于** [CURRENT] 判定 ——
 * 一条待清理的记忆不该同时出现在「当前」里，否则用户会以为它还在正常工作。
 */
enum class MemoryTab { CURRENT, PENDING, ARCHIVED, STALE }

/** 助手范围筛选：全部 / 只看全局 / 只看当前助手。 */
enum class MemoryScope { ALL, GLOBAL, MINE }

/**
 * 「待清理」的判定阈值：超过这个时长没被任何对话命中过，就认为它已经没用了。
 *
 * 取值与 L1 的 `MEMORY_TTL_PROJECT_MS` 保持一致（30 天），避免记忆页的「待清理」
 * 和自动过期给出两套互相矛盾的时间口径。
 */
const val STALE_AFTER_MS = 30L * 24L * 60L * 60L * 1000L

/**
 * 该记忆是否「疑似没用」：从未被命中过，且已经超过 [STALE_AFTER_MS] 没更新。
 *
 * 为什么以 `useCount == 0` 为主判据：召回侧是靠 `bumpUsage` 累加真实命中次数的，
 * 一条记忆只要被注入过一次，`useCount` 就会 > 0。所以「从未命中 + 长期未更新」
 * 是「这条记忆从写进来就没派上用场」的直接证据，比单看时间可靠得多。
 *
 * 刚写入的记忆不判 stale（给它被用到的机会），故要求 `updatedAt` 也足够旧。
 */
fun MemoryEntity.isStale(now: Long): Boolean =
    useCount <= 0 && now - updatedAt >= STALE_AFTER_MS

/**
 * 该记忆是否属于这个分档。判定顺序有讲究：`supersededBy` / `enabled` 优先于 `conflictWith`，
 * 因为被推翻或被停用的条目不该再出现在「待确认」里催用户处理。
 *
 * [MemoryTab.STALE] 放在 `conflictWith` 之前判：一条待清理的记忆即使有冲突，
 * 也更应该出现在「待清理」里而不是催用户去确认一个大概要删的条目。
 */
fun MemoryTab.accepts(memory: MemoryEntity, now: Long = System.currentTimeMillis()): Boolean = when (this) {
    MemoryTab.ARCHIVED -> memory.supersededBy != null || !memory.enabled
    MemoryTab.PENDING -> memory.supersededBy == null && memory.enabled && memory.conflictWith != null
    MemoryTab.STALE -> memory.supersededBy == null && memory.enabled &&
        memory.conflictWith == null && memory.isStale(now)
    MemoryTab.CURRENT -> memory.supersededBy == null && memory.enabled &&
        memory.conflictWith == null && !memory.isStale(now)
}

/**
 * 搜索命中：正文 / 关键词 / 类别任一包含即算，大小写不敏感，首尾空白忽略。
 * 空查询恒命中（＝不加搜索条件）。
 */
fun MemoryEntity.matchesSearch(query: String): Boolean {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return true
    val needle = trimmed.lowercase()
    return content.lowercase().contains(needle) ||
        keywords.lowercase().contains(needle) ||
        category.lowercase().contains(needle)
}

/**
 * 记忆页列表的完整数据管线：分档 → 助手范围 → 搜索 → 排序。
 *
 * 排序：置顶优先，其次最近更新。纯函数，便于单测；UI 只负责把结果渲染出来。
 *
 * @param now 判定「待清理」用的当前时间，默认取系统时间；单测传入固定值以保证可重复。
 * @param leastUsedFirst 在「待清理」页签下按使用次数升序（0 次的最靠前），
 *   让最该删的条目排在最上面，而不是按时间堆在一起。其他页签忽略此参数。
 */
fun queryMemories(
    memories: List<MemoryEntity>,
    tab: MemoryTab,
    scope: MemoryScope,
    query: String,
    activePersonaId: Long?,
    now: Long = System.currentTimeMillis(),
    leastUsedFirst: Boolean = tab == MemoryTab.STALE,
): List<MemoryEntity> = memories
    .asSequence()
    .filter { tab.accepts(it, now) }
    .filter { memory ->
        when (scope) {
            MemoryScope.ALL -> true
            MemoryScope.GLOBAL -> memory.personaId == null
            // 「我的」＝当前助手的专属记忆；没有激活助手时不存在「我的」，落空。
            MemoryScope.MINE -> activePersonaId != null && memory.personaId == activePersonaId
        }
    }
    .filter { it.matchesSearch(query) }
    .sortedWith(
        if (leastUsedFirst) {
            // 待清理：置顶仍然优先（用户显式钉住的不要被打乱），其次用得最少的在前。
            compareByDescending<MemoryEntity> { it.pinned }
                .thenBy { it.useCount }
                .thenBy { it.updatedAt }
        } else {
            compareByDescending<MemoryEntity> { it.pinned }.thenByDescending { it.updatedAt }
        }
    )
    .toList()

/**
 * 记忆库治理概览：把「该处理但埋在列表里」的三类条目数出来，供页面顶部治理条展示。
 *
 * 三类互相独立计数，不追求互斥 —— 一条记忆可以既「从未使用」又「已过期」，
 * 两者都是它该被清理的理由，分开显示比强行归并更有信息量。唯一的例外是
 * [conflicts]：它复用 [MemoryTab.PENDING] 的判定，因此不会与被推翻/被停用的条目混淆。
 *
 * 为什么 [expired] 与 [neverUsed] 都要求 `supersededBy == null`：被推翻的条目已归档，
 * 用户不需要再对它做任何决定，计进来只会虚增数字、催人去处理一堆不用管的东西。
 */
data class MemoryGovernanceSummary(
    val neverUsed: Int,
    val expired: Int,
    val conflicts: Int,
) {
    /** 三类都为 0 时整条治理建议不显示，避免常驻占位。 */
    val isEmpty: Boolean get() = neverUsed == 0 && expired == 0 && conflicts == 0
}

/**
 * 统计治理概览。纯函数，`now` 可注入以便单测可重复。
 *
 * @param now 判定「已过期」用的当前时间，默认取系统时间。
 */
fun summarizeGovernance(
    memories: List<MemoryEntity>,
    now: Long = System.currentTimeMillis(),
): MemoryGovernanceSummary {
    var neverUsed = 0
    var expired = 0
    var conflicts = 0
    memories.forEach { memory ->
        if (memory.supersededBy == null) {
            if (memory.useCount <= 0) neverUsed++
            // expiresAt 的口径与 MemorySelector / MemoryRepository 一致：
            // null、0 与负数都表示「没有设置过期时间」，只有严格早于 now 才算过期。
            val expiresAt = memory.expiresAt ?: 0L
            if (expiresAt > 0L && expiresAt <= now) expired++
        }
        if (MemoryTab.PENDING.accepts(memory, now)) conflicts++
    }
    return MemoryGovernanceSummary(neverUsed = neverUsed, expired = expired, conflicts = conflicts)
}

/**
 * 复制成 Markdown 列表：一行一条，带类别后缀，方便粘进笔记或给模型看。
 * 空列表返回空串（调用方据此禁用复制按钮）。
 */
fun memoriesToMarkdown(list: List<MemoryEntity>): String =
    list.joinToString(separator = "\n") { "- ${it.content} · ${it.category}" }
