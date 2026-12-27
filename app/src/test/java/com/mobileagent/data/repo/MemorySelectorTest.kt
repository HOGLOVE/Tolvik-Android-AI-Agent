package com.mobileagent.data.repo

import com.mobileagent.model.MemoryEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemorySelectorTest {

    private fun memory(
        id: Long,
        content: String,
        category: String = "pref",
        pinned: Boolean = false,
        enabled: Boolean = true,
        updatedAt: Long = id
    ) = MemoryEntity(
        id = id,
        content = content,
        category = category,
        pinned = pinned,
        enabled = enabled,
        personaId = null,
        createdAt = id,
        updatedAt = updatedAt
    )

    /** 带 1.21.18 结构化字段的构造器：confidence/useCount/keywords/supersededBy/expiresAt。 */
    private fun mem(
        id: Long,
        content: String,
        category: String = "pref",
        confidence: Int = 100,
        useCount: Int = 0,
        keywords: String = "",
        supersededBy: Long? = null,
        expiresAt: Long? = null
    ) = MemoryEntity(
        id = id,
        content = content,
        category = category,
        pinned = false,
        enabled = true,
        personaId = null,
        createdAt = id,
        updatedAt = id,
        confidence = confidence,
        useCount = useCount,
        keywords = keywords,
        supersededBy = supersededBy,
        expiresAt = expiresAt
    )

    @Test
    fun semanticVectorCanRecallMemoryWithoutLexicalOverlap() {
        val all = listOf(
            mem(1, "用户喜欢安静的工作环境").copy(
                embedding = "1.0,0.0", embeddingDim = 2, embeddingModel = "test-embed"
            ),
            mem(2, "项目使用 Kotlin 开发").copy(
                embedding = "0.0,1.0", embeddingDim = 2, embeddingModel = "test-embed"
            )
        )

        val picked = MemorySelector.selectDetailed(
            all = all,
            query = "quiet workspace preference",
            config = MemoryRecallConfig(),
            queryVector = floatArrayOf(1f, 0f),
            currentEmbeddingModel = "test-embed"
        )

        assertEquals(1L, picked.first().memory.id)
        assertTrue(picked.first().reasons.contains("vec"))
    }

    @Test
    fun emptyLexicalTermsStillUseSemanticVector() {
        val item = mem(1, "长期偏好").copy(
            embedding = "1.0,0.0", embeddingDim = 2, embeddingModel = "test-embed"
        )
        val picked = MemorySelector.selectDetailed(
            all = listOf(item),
            query = "中",
            config = MemoryRecallConfig(),
            queryVector = floatArrayOf(1f, 0f),
            currentEmbeddingModel = "test-embed"
        )
        assertTrue(picked.first().reasons.contains("vec"))
    }

    @Test
    fun chineseBigramRescuesUnspacedLongQuery() {
        // 整段无空格的中文查询会被 tokenize 当成一个词（不引中文分词依赖），
        // 只有相邻二元组能命中记忆里的「老张 / 发布 / 流程」。
        val all = listOf(
            memory(1, "老张负责发布流程", "项目事实"),
            memory(2, "项目用 Kotlin", "项目事实")
        )

        val picked = MemorySelector.select(all, "老张今天在发布流程上踩坑了", MemoryRecallConfig())

        assertEquals(1L, picked.first().id)
    }

    @Test
    fun cjkBigramsOnlyForRunsOfThreeOrMore() {
        assertEquals(emptyList<String>(), MemorySelector.cjkBigrams("环境"))
        assertEquals(listOf("环境", "境里"), MemorySelector.cjkBigrams("环境里"))
        assertEquals(emptyList<String>(), MemorySelector.cjkBigrams("busybox 1.36"))
    }

    @Test
    fun idfPrefersRareTermOverCommonTerm() {
        val all = listOf(
            memory(1, "项目要写周报", "项目事实"),
            memory(2, "项目用 BusyBox 打包", "项目事实")
        )

        val picked = MemorySelector.select(all, "项目 BusyBox", MemoryRecallConfig())

        assertEquals("满库都有的「项目」不该压过稀有的 BusyBox", 2L, picked.first().id)
    }

    @Test
    fun longQueryScoreIsCappedAtTermCeiling() {
        val many = "alpha beta gamma delta epsilon zeta eta theta iota kappa"
        val all = listOf(mem(1, many), mem(2, "alpha"))

        val detailed = MemorySelector.selectDetailed(all, many, MemoryRecallConfig())

        val hi = detailed.first { it.memory.id == 1L }.score
        assertTrue("词面分必须封顶 2.0，实际 $hi", hi <= 2.0 + 1e-9)
        assertTrue("十项全命中应逼近封顶值，实际 $hi", hi >= 1.99)
    }

    @Test
    fun confidenceLowersAutoExtractedMemory() {
        val all = listOf(
            mem(1, "部署用 Docker", "项目事实", confidence = 30),
            mem(2, "部署用 Docker", "项目事实", confidence = 100)
        )

        val picked = MemorySelector.select(all, "部署 Docker", MemoryRecallConfig())

        assertEquals("同文同分时高置信度在前", 2L, picked.first().id)
    }

    @Test
    fun usageBonusIsCappedAndNeverDominates() {
        val all = listOf(mem(1, "项目用 Kotlin", useCount = 0), mem(2, "项目用 Kotlin", useCount = 10_000))

        val detailed = MemorySelector.selectDetailed(all, "kotlin", MemoryRecallConfig())

        val diff = detailed.first { it.memory.id == 2L }.score - detailed.first { it.memory.id == 1L }.score
        assertTrue("使用次数加权必须为正，实际 $diff", diff > 0.0)
        assertTrue("使用次数加权必须封顶 0.15，实际 $diff", diff <= 0.15 + 1e-9)
    }

    @Test
    fun unlistedCategoryNeverOutranksListedOnTie() {
        val all = listOf(
            memory(1, "同一句话", "未列出"),
            memory(2, "同一句话", "已列出")
        )

        val picked = MemorySelector.select(all, "同一句话", MemoryRecallConfig(categoryOrder = listOf("已列出")))

        assertEquals("未列出的类别不能因 rank=-1 排到最前", 2L, picked.first().id)
    }

    @Test
    fun supersededAndExpiredMemoriesAreNotInjected() {
        val all = listOf(
            mem(1, "旧结论：用 Gradle 7", "项目事实", supersededBy = 2L),
            mem(2, "新结论：用 Gradle 8", "项目事实"),
            mem(3, "临时：明天用测试服", "项目事实", expiresAt = System.currentTimeMillis() - 1_000L),
            mem(4, "长期：用 Kotlin", "项目事实")
        )

        val ids = MemorySelector.select(all, "Gradle", MemoryRecallConfig()).map { it.id }

        assertFalse("被取代的记忆不能继续注入", ids.contains(1L))
        assertFalse("已过期的记忆不能继续注入", ids.contains(3L))
        assertTrue(ids.contains(2L))
    }

    @Test
    fun charBudgetStopsBeforeOverflow() {
        val long = "长".repeat(600)
        val all = listOf(mem(1, long, "pref"), mem(2, long + "B", "fact"))

        val picked = MemorySelector.select(all, "", MemoryRecallConfig(budgetChars = 800))

        assertEquals("两条 600 字放不进 800 字符预算", 1, picked.size)
    }

    @Test
    fun budgetAlwaysKeepsAtLeastOneItem() {
        val all = listOf(mem(1, "长".repeat(5_000), "pref"))

        val picked = MemorySelector.select(all, "", MemoryRecallConfig(budgetChars = 100))

        assertEquals("首条是超长记忆也要注入", 1, picked.size)
    }

    @Test
    fun selectDetailedKeepsProjectionInSyncWithSelect() {
        val all = listOf(memory(1, "项目用 Kotlin", "项目事实"), memory(2, "偏好简洁回答"))

        val plain = MemorySelector.select(all, "kotlin", MemoryRecallConfig()).map { it.id }
        val detailed = MemorySelector.selectDetailed(all, "kotlin", MemoryRecallConfig())

        assertEquals(plain, detailed.map { it.memory.id })
        assertTrue(
            "命中项的 reasons 应标出 term",
            detailed.first { it.memory.id == 1L }.reasons.any { it.startsWith("term:") }
        )
    }

    @Test
    fun triggerWordHitRanksFirst() {
        val all = listOf(
            memory(1, "用户偏好简洁回答", "pref"),
            memory(2, "BusyBox grep 不支持 --include", "环境兼容"),
            memory(3, "项目用 Kotlin", "项目事实")
        )
        val config = MemoryRecallConfig(
            categoryOrder = listOf("pref", "项目事实", "环境兼容"),
            triggers = mapOf("环境兼容" to listOf("--include"))
        )

        val picked = MemorySelector.select(all, "grep --include 报错了", config)

        assertEquals("触发词命中应排第一", 2L, picked.first().id)
    }

    @Test
    fun queryTermHitBeatsPinned() {
        val all = listOf(
            memory(1, "无关内容", "pref", pinned = true),
            memory(2, "Compose 状态提升要用 remember", "项目事实")
        )
        val picked = MemorySelector.select(all, "Compose 怎么写", MemoryRecallConfig())

        assertEquals(2L, picked.first().id)
    }

    @Test
    fun perCategoryQuotaCapsSameCategory() {
        // 同一类别 5 条，配额 3 → 只留 3 条，且后面其它类别仍能进来
        val all = (1L..5L).map { memory(it, "偏好$it", "pref") } +
            memory(9, "其它类别一条", "项目事实")
        val config = MemoryRecallConfig(
            categoryOrder = listOf("pref", "项目事实"),
            topK = 8,
            perCategoryQuota = 3
        )

        val picked = MemorySelector.select(all, "", config)

        assertEquals(3, picked.count { it.category == "pref" })
        assertTrue("其它类别不能被配额挤掉", picked.any { it.id == 9L })
    }

    @Test
    fun pinnedComesFirstWhenQueryBlank() {
        val all = listOf(
            memory(1, "普通", "pref", updatedAt = 100),
            memory(2, "置顶的", "pref", pinned = true, updatedAt = 1)
        )

        val picked = MemorySelector.select(all, "", MemoryRecallConfig())

        assertEquals(2L, picked.first().id)
    }

    @Test
    fun topKTruncates() {
        val all = (1L..20L).map { memory(it, "记忆$it", "c$it") }
        val picked = MemorySelector.select(all, "", MemoryRecallConfig(topK = 5, perCategoryQuota = 5))

        assertEquals(5, picked.size)
    }

    @Test
    fun disabledMemoriesAreExcluded() {
        val all = listOf(
            memory(1, "启用的", "pref"),
            memory(2, "关掉的", "pref", enabled = false)
        )

        val picked = MemorySelector.select(all, "", MemoryRecallConfig())

        assertEquals(listOf(1L), picked.map { it.id })
    }

    @Test
    fun emptyQueryFallsBackToCategoryOrderThenUpdatedAt() {
        val all = listOf(
            memory(1, "A", "c1", updatedAt = 10),
            memory(2, "B", "c2", updatedAt = 100),
            memory(3, "C", "c1", updatedAt = 50)
        )
        // c2 排第一，所以最新的 c2 先出；同类别内按 updatedAt 新→旧
        val picked = MemorySelector.select(all, "", MemoryRecallConfig(categoryOrder = listOf("c2", "c1")))

        assertEquals(listOf(2L, 3L, 1L), picked.map { it.id })
    }

    @Test
    fun emptyInputReturnsEmpty() {
        assertTrue(MemorySelector.select(emptyList(), "任意", MemoryRecallConfig()).isEmpty())
    }

    @Test
    fun tokenizeDropsStopWordsAndSingleChars() {
        val terms = MemorySelector.tokenize("请帮我 the BusyBox grep a --include")

        assertTrue(terms.contains("busybox"))
        assertTrue(terms.contains("grep"))
        assertFalse("单字符不该进分词", terms.contains("a"))
        assertFalse("虚词不该进分词", terms.contains("the"))
    }

    @Test
    fun categoryRankReturnsMinusOneWhenUnlisted() {
        assertEquals(-1, MemorySelector.categoryRank("zzz", listOf("a", "b")))
        assertEquals(1, MemorySelector.categoryRank("b", listOf("a", "b")))
    }
}
