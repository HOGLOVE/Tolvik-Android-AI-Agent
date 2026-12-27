package com.mobileagent.data.repo

import com.mobileagent.model.MEMORY_FACT
import com.mobileagent.model.MEMORY_OTHER
import com.mobileagent.model.MEMORY_PREF
import com.mobileagent.model.MEMORY_PROJECT
import com.mobileagent.model.MEMORY_SOURCE_AUTO
import com.mobileagent.model.MEMORY_SOURCE_MANUAL
import com.mobileagent.model.MemoryEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M3 写入闭环的第二段（本地决策）单测。
 *
 * 只测纯函数：解析、类别归一、词面相似度、四种落点。落库动作在
 * [MemoryRepository.applyIngest] 里，依赖 DAO，不在本文件覆盖。
 */
class MemoryIngestTest {

    private fun mem(
        id: Long,
        content: String,
        category: String = MEMORY_OTHER,
        enabled: Boolean = true,
        supersededBy: Long? = null,
        confidence: Int = 100,
    ) = MemoryEntity(
        id = id,
        content = content,
        category = category,
        enabled = enabled,
        createdAt = 0L,
        updatedAt = 0L,
        supersededBy = supersededBy,
        confidence = confidence,
    )

    @Test
    fun parseSplitsCategoryAndContent() {
        val list = parseMemoryCandidates("pref | 喜欢深色主题\nfact | 项目是 Kotlin 单模块")
        assertEquals(2, list.size)
        assertEquals(MEMORY_PREF, list[0].category)
        assertEquals("喜欢深色主题", list[0].content)
        assertEquals(MEMORY_FACT, list[1].category)
    }

    @Test
    fun parseAcceptsColonBulletsAndFullWidthPipe() {
        val list = parseMemoryCandidates("- 偏好：回答简短\n* 项目｜Tolvik")
        assertEquals(2, list.size)
        assertEquals(MEMORY_PREF, list[0].category)
        assertEquals("回答简短", list[0].content)
        assertEquals("Tolvik", list[1].content)
    }

    @Test
    fun parseReturnsEmptyForNone() {
        assertTrue(parseMemoryCandidates("NONE").isEmpty())
        assertTrue(parseMemoryCandidates("").isEmpty())
        assertTrue(parseMemoryCandidates("   \n  ").isEmpty())
    }

    @Test
    fun parseCapsAtMaxAndDedupes() {
        val raw = (1..6).joinToString("\n") { "fact | 事实$it" } + "\nfact | 事实1"
        assertEquals(MEMORY_MAX_CANDIDATES, parseMemoryCandidates(raw).size)
        assertEquals(1, parseMemoryCandidates("fact | 同一个\nfact | 同一个", max = 10).size)
    }

    @Test
    fun normalizeCategoryMapsAliasesAndUnknownToOther() {
        assertEquals(MEMORY_FACT, normalizeMemoryCategory("FACT"))
        assertEquals(MEMORY_PREF, normalizeMemoryCategory("偏好"))
        assertEquals("project", normalizeMemoryCategory("Project"))
        assertEquals(MEMORY_OTHER, normalizeMemoryCategory("乱七八糟"))
    }

    @Test
    fun similarityIsZeroWhenEitherSideHasNoTokens() {
        assertEquals(0.0, memorySimilarity("", "喜欢深色主题"), 1e-9)
        assertEquals(1.0, memorySimilarity("喜欢深色主题", "喜欢深色主题"), 1e-9)
    }

    @Test
    fun addsWhenNothingSimilar() {
        val decision = decideIngest(
            MemoryCandidate("会议改到周五", MEMORY_FACT),
            listOf(mem(1, "喜欢深色主题", MEMORY_PREF)),
        )
        assertEquals(IngestAction.ADD, decision.action)
        assertNull(decision.conflictWithId)
        assertEquals(AUTO_MEMORY_CONFIDENCE, decision.confidence)
        assertEquals(MEMORY_FACT, decision.category)
    }

    @Test
    fun skipsWhenIdenticalOrShorter() {
        val decision = decideIngest(
            MemoryCandidate("喜欢深色主题"),
            listOf(mem(7, "喜欢深色主题", MEMORY_PREF)),
        )
        assertEquals(IngestAction.SKIP, decision.action)
        assertEquals(7L, decision.targetId)
        assertEquals(MEMORY_PREF, decision.category)
        assertTrue(!decision.writesMemory)
    }

    @Test
    fun mergesWhenLongerVersionOfSameThing() {
        val decision = decideIngest(
            MemoryCandidate("用户喜欢深色主题尤其是写作的时候"),
            listOf(mem(3, "用户喜欢深色主题", MEMORY_PREF)),
        )
        assertEquals(IngestAction.MERGE, decision.action)
        assertEquals(3L, decision.targetId)
        assertEquals(MEMORY_PREF, decision.category)
    }

    @Test
    fun supersedesWhenSimilarButNotSame() {
        val decision = decideIngest(
            MemoryCandidate("deploy uses gradle and room"),
            listOf(mem(5, "deploy uses gradle and ksp", MEMORY_FACT)),
        )
        assertEquals(IngestAction.SUPERSEDE, decision.action)
        assertEquals(5L, decision.targetId)
    }

    @Test
    fun marksConflictInMiddleBandWithLowerConfidence() {
        val decision = decideIngest(
            MemoryCandidate("dark theme mail"),
            listOf(mem(9, "dark theme notes", MEMORY_FACT)),
        )
        assertEquals(IngestAction.ADD, decision.action)
        assertEquals(9L, decision.conflictWithId)
        assertEquals(CONFLICT_MEMORY_CONFIDENCE, decision.confidence)
    }

    @Test
    fun ignoresDisabledAndSupersededEntries() {
        val stale = listOf(
            mem(1, "喜欢深色主题", enabled = false),
            mem(2, "喜欢深色主题", supersededBy = 3),
        )
        val decision = decideIngest(MemoryCandidate("喜欢深色主题"), stale)
        assertEquals(IngestAction.ADD, decision.action)
        assertNull(decision.targetId)
    }

    @Test
    fun rejectsTooShortContent() {
        val decision = decideIngest(MemoryCandidate("好", MEMORY_PREF), emptyList())
        assertEquals(IngestAction.SKIP, decision.action)
        assertEquals(0, decision.confidence)
    }

    // ---- L1：自动记忆按类别 TTL ----

    private val dayMs = 24L * 60L * 60L * 1000L

    @Test
    fun projectTtlIsThirtyDays() {
        assertEquals(30L * dayMs, autoMemoryTtlMs(MEMORY_PROJECT))
    }

    @Test
    fun factTtlIsNinetyDays() {
        assertEquals(90L * dayMs, autoMemoryTtlMs(MEMORY_FACT))
    }

    /** 用户偏好是长期属性，过期会误删，必须永不过期。 */
    @Test
    fun prefAndOtherNeverExpire() {
        assertEquals(0L, autoMemoryTtlMs(MEMORY_PREF))
        assertEquals(0L, autoMemoryTtlMs(MEMORY_OTHER))
        // 未知类别同样落永不过期，避免拼错类别名把记忆静默清掉。
        assertEquals(0L, autoMemoryTtlMs("no-such-category"))
    }

    @Test
    fun expiresAtIsNowPlusTtl() {
        val now = 1_700_000_000_000L
        assertEquals(now + 30L * dayMs, autoMemoryExpiresAt(MEMORY_PROJECT, now))
        assertEquals(now + 90L * dayMs, autoMemoryExpiresAt(MEMORY_FACT, now))
    }

    /** 永不过期的类别必须返回 null（而非 0），保留「从未设过 TTL」的原生语义。 */
    @Test
    fun neverExpiringCategoriesReturnNull() {
        val now = 1_700_000_000_000L
        assertNull(autoMemoryExpiresAt(MEMORY_PREF, now))
        assertNull(autoMemoryExpiresAt(MEMORY_OTHER, now))
    }

    // ---- P0：MERGE 必须刷新 TTL，否则刚更新的记忆反而更早过期 ----

    /** auto 条目被合并＝结论被更新、仍然有效，到期时间必须按类别重算。 */
    @Test
    fun mergeRefreshesTtlForAutoSource() {
        val now = 1_700_000_000_000L
        val stale = now - 1_000_000L
        assertEquals(
            now + 30L * dayMs,
            autoMemoryExpiresAtForMerge(
                source = MEMORY_SOURCE_AUTO,
                category = MEMORY_PROJECT,
                currentExpiresAt = stale,
                now = now,
            ),
        )
        assertEquals(
            now + 90L * dayMs,
            autoMemoryExpiresAtForMerge(
                source = MEMORY_SOURCE_AUTO,
                category = MEMORY_FACT,
                currentExpiresAt = stale,
                now = now,
            ),
        )
    }

    /** 用户手写的记忆不该因为被自动抽取合并过一次就获得过期时间。 */
    @Test
    fun mergeKeepsExpiryForNonAutoSource() {
        val now = 1_700_000_000_000L
        assertNull(
            "manual 来源永不过期，合并后仍须为 null",
            autoMemoryExpiresAtForMerge(
                source = MEMORY_SOURCE_MANUAL,
                category = MEMORY_PROJECT,
                currentExpiresAt = null,
                now = now,
            ),
        )
        // 非 auto 但历史上已带到期时间（如 import 带进来的）：原样保留，不重算也不清空。
        val kept = 1_800_000_000_000L
        assertEquals(
            kept,
            autoMemoryExpiresAtForMerge(
                source = MEMORY_SOURCE_MANUAL,
                category = MEMORY_PROJECT,
                currentExpiresAt = kept,
                now = now,
            ),
        )
    }

    /** 合并后到期时间必须严格前移，否则等于没续期。 */
    @Test
    fun mergeExtendsExpiryBeyondPreviousValue() {
        val now = 1_700_000_000_000L
        val previous = now + 5L * dayMs
        val refreshed = autoMemoryExpiresAtForMerge(
            source = MEMORY_SOURCE_AUTO,
            category = MEMORY_PROJECT,
            currentExpiresAt = previous,
            now = now,
        )
        assertTrue(
            "合并应把到期时间推到 now+30天（$previous → $refreshed）",
            refreshed != null && refreshed > previous
        )
    }

}
