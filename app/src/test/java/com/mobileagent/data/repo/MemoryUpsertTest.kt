package com.mobileagent.data.repo

import com.mobileagent.data.db.MemoryDao
import com.mobileagent.model.MEMORY_FACT
import com.mobileagent.model.MEMORY_OTHER
import com.mobileagent.model.MEMORY_PREF
import com.mobileagent.model.MEMORY_PROJECT
import com.mobileagent.model.MemoryEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 内存版 MemoryDao：只实现 MemoryRepository 会走到的路径。 */
private class FakeMemoryDao(seed: List<MemoryEntity> = emptyList()) : MemoryDao {
    private val rows = seed.toMutableList()
    private var nextId = (seed.maxOfOrNull { it.id } ?: 0L) + 1L

    fun snapshot(): List<MemoryEntity> = rows.toList()

    override fun observeAll(): Flow<List<MemoryEntity>> =
        flowOf(rows.sortedByDescending { it.updatedAt })

    override suspend fun all(): List<MemoryEntity> = rows.toList()

    override suspend fun countByNormalizedContent(key: String): Int =
        rows.count { it.normalized == key }

    override suspend fun countActiveByNormalizedContent(key: String, personaId: Long?): Int =
        rows.count { it.normalized == key && it.enabled && it.supersededBy == null && it.personaId == personaId }

    override suspend fun clear() = rows.clear()

    override suspend fun enabled(): List<MemoryEntity> = rows.filter { it.enabled }

    override suspend fun insert(memory: MemoryEntity): Long {
        val id = if (memory.id > 0L) memory.id else nextId++
        rows.add(memory.copy(id = id))
        return id
    }

    override suspend fun insertAll(memories: List<MemoryEntity>) {
        memories.forEach { insert(it) }
    }

    override suspend fun update(memory: MemoryEntity) = unit@ run {
        val i = rows.indexOfFirst { it.id == memory.id }
        if (i >= 0) rows[i] = memory else rows.add(memory)
        Unit
    }

    override suspend fun bumpUsage(ids: List<Long>, now: Long) {
        ids.forEach { id ->
            val i = rows.indexOfFirst { it.id == id }
            if (i >= 0) {
                rows[i] = rows[i].copy(useCount = rows[i].useCount + 1, lastUsedAt = now)
            }
        }
    }

    override suspend fun promoteToGlobal(ids: List<Long>, now: Long) {
        val target = ids.toSet()
        for (k in rows.indices) {
            if (rows[k].id in target) rows[k] = rows[k].copy(personaId = null, updatedAt = now)
        }
    }

    // 与真实 DAO 对齐：只改 expiresAt，不碰 updatedAt（否则「待清理」判据会失真）。
    override suspend fun setExpiresAt(ids: List<Long>, expiresAt: Long) {
        val target = ids.toSet()
        for (k in rows.indices) {
            if (rows[k].id in target) rows[k] = rows[k].copy(expiresAt = expiresAt)
        }
    }

    override suspend fun updateEmbeddingIfContentMatches(
        id: Long, content: String, embedding: String, embeddingDim: Int, embeddingModel: String, now: Long
    ): Int {
        val index = rows.indexOfFirst { it.id == id }
        if (index < 0) return 0
        val current = rows[index]
        if (current.content != content || !current.enabled || current.supersededBy != null ||
            (current.expiresAt != null && current.expiresAt > 0L && current.expiresAt <= now)
        ) return 0
        rows[index] = current.copy(
            embedding = embedding,
            embeddingDim = embeddingDim,
            embeddingModel = embeddingModel
        )
        return 1
    }

    override suspend fun mergeIfCurrent(
        id: Long, expectedContent: String, expectedUpdatedAt: Long, content: String, normalized: String,
        updatedAt: Long, confidence: Int, embedding: String, embeddingDim: Int, embeddingModel: String,
        expiresAt: Long?, now: Long, personaId: Long?
    ): Int {
        val index = rows.indexOfFirst { it.id == id }
        if (index < 0) return 0
        val current = rows[index]
        if (current.content != expectedContent || current.updatedAt != expectedUpdatedAt ||
            !current.enabled || current.supersededBy != null ||
            (current.expiresAt != null && current.expiresAt > 0L && current.expiresAt <= now) ||
            (current.personaId != personaId)
        ) return 0
        rows[index] = current.copy(
            content = content, normalized = normalized, updatedAt = updatedAt, confidence = confidence,
            embedding = embedding, embeddingDim = embeddingDim, embeddingModel = embeddingModel,
            expiresAt = expiresAt
        )
        return 1
    }

    override suspend fun supersedeIfCurrent(
        id: Long, expectedContent: String, expectedUpdatedAt: Long, newId: Long,
        updatedAt: Long, now: Long, personaId: Long?
    ): Int {
        val index = rows.indexOfFirst { it.id == id }
        if (index < 0) return 0
        val current = rows[index]
        if (current.content != expectedContent || current.updatedAt != expectedUpdatedAt ||
            !current.enabled || current.supersededBy != null ||
            (current.expiresAt != null && current.expiresAt > 0L && current.expiresAt <= now) ||
            (current.personaId != personaId)
        ) return 0
        rows[index] = current.copy(supersededBy = newId, updatedAt = updatedAt)
        return 1
    }

    override suspend fun findById(id: Long): MemoryEntity? = all().firstOrNull { it.id == id }

    override suspend fun delete(id: Long) {
        rows.removeAll { it.id == id }
    }

}

private fun entity(
    id: Long,
    content: String,
    category: String = MEMORY_FACT,
    enabled: Boolean = true,
    personaId: Long? = null,
    updatedAt: Long = 1000L
) = MemoryEntity(
    id = id,
    content = content,
    normalized = normalizeMemory(content),
    category = category,
    enabled = enabled,
    personaId = personaId,
    createdAt = updatedAt,
    updatedAt = updatedAt
)

class MemoryUpsertTest {

    @Test
    fun `bumpUsage increments useCount and stamps lastUsedAt`() = runTest {
        val dao = FakeMemoryDao(listOf(entity(1, "项目用 Kotlin 编写"), entity(2, "用户偏好深色主题")))
        val repo = MemoryRepository(dao)

        repo.bumpUsage(listOf(1L, 2L, 2L), now = 777L)

        val rows = dao.snapshot()
        val one = rows.first { it.id == 1L }
        val two = rows.first { it.id == 2L }
        assertEquals("重复 id 只算一次", 1, one.useCount)
        assertEquals(777L, one.lastUsedAt)
        assertEquals(1, two.useCount)
        assertEquals(777L, two.lastUsedAt)
    }

    @Test
    fun `bumpUsage ignores non-positive ids`() = runTest {
        val dao = FakeMemoryDao(listOf(entity(1, "项目用 Kotlin 编写")))
        val repo = MemoryRepository(dao)

        repo.bumpUsage(listOf(0L, -3L), now = 1L)

        assertEquals(0, dao.snapshot().first().useCount)
    }

    @Test
    fun `isSameMemory treats normalized equality as same`() {
        assertTrue(isSameMemory("用户喜欢简洁回答", "  用户喜欢简洁回答  "))
        // P2-11①：归一化改为「删掉全部空白」，故中间空白差异也算同一条
        // （与 SQL 侧 countByNormalizedContent 同口径，防「a b」/「ab」绕过去重）。
        assertTrue(isSameMemory("用户 喜欢 长回答", "用户喜欢长回答"))
    }

    @Test
    fun `isSameMemory treats short sentence contained in long one as same`() {
        assertTrue(isSameMemory("用户偏好深色主题", "用户偏好深色主题，尤其 OLED 屏"))
    }

    @Test
    fun `isSameMemory rejects unrelated and too-short fragments`() {
        assertFalse(isSameMemory("用户喜欢 Kotlin", "项目已交付"))
        // 短于阈值的中文片段不算同一条，避免「用中文」吞掉整段记忆
        assertFalse(isSameMemory("中文", "用户要求所有回答用中文"))
        assertFalse(isSameMemory("", "任意内容"))
    }

    @Test
    fun `upsert inserts when nothing similar exists`() = runTest {
        val dao = FakeMemoryDao()
        val repo = MemoryRepository(dao)

        val id = repo.upsert("用户偏好深色主题", personaId = null)

        assertNotNull(id)
        assertEquals(1, dao.snapshot().size)
        assertEquals("用户偏好深色主题", dao.snapshot().single().content)
    }

    @Test
    fun `upsert overwrites near duplicate instead of appending`() = runTest {
        val dao = FakeMemoryDao(listOf(entity(1, "用户偏好深色主题", updatedAt = 500L)))
        val repo = MemoryRepository(dao)

        val id = repo.upsert("用户偏好深色主题，尤其 OLED 屏", category = MEMORY_FACT)

        assertEquals(1L, id)
        assertEquals(1, dao.snapshot().size)
        val row = dao.snapshot().single()
        assertEquals("用户偏好深色主题，尤其 OLED 屏", row.content)
        assertEquals(normalizeMemory(row.content), row.normalized)
        assertTrue("覆盖时应刷新 updatedAt", row.updatedAt > 500L)
    }

    @Test
    fun `upsert re-enables a soft-disabled duplicate`() = runTest {
        val dao = FakeMemoryDao(listOf(entity(2, "项目使用 Kotlin 编写", enabled = false)))
        val repo = MemoryRepository(dao)

        repo.upsert("项目使用 Kotlin 编写")

        assertTrue(dao.snapshot().single().enabled)
    }

    @Test
    fun `upsert keeps personas apart`() = runTest {
        val dao = FakeMemoryDao(listOf(entity(1, "用户偏好深色主题", personaId = 7L)))
        val repo = MemoryRepository(dao)

        repo.upsert("用户偏好深色主题", personaId = 8L)

        assertEquals(2, dao.snapshot().size)
    }

    @Test
    fun `upsert ignores blank content`() = runTest {
        val dao = FakeMemoryDao()
        val repo = MemoryRepository(dao)

        assertNull(repo.upsert("   "))
        assertTrue(dao.snapshot().isEmpty())
    }

    @Test
    fun `updateContent rewrites by id and keeps category by default`() = runTest {
        val dao = FakeMemoryDao(listOf(entity(3, "旧结论", category = MEMORY_PROJECT)))
        val repo = MemoryRepository(dao)

        assertTrue(repo.updateContent(3, "新结论"))

        val row = dao.snapshot().single()
        assertEquals("新结论", row.content)
        assertEquals(MEMORY_PROJECT, row.category)
    }

    @Test
    fun `updateContent reports missing id and rejects blank`() = runTest {
        val dao = FakeMemoryDao(listOf(entity(3, "旧结论")))
        val repo = MemoryRepository(dao)

        assertFalse(repo.updateContent(99, "新结论"))
        assertFalse(repo.updateContent(3, "  "))
        assertFalse(repo.updateContent(0, "新结论"))
        assertEquals("旧结论", dao.snapshot().single().content)
    }

    @Test
    fun `disable soft-deletes instead of removing the row`() = runTest {
        val dao = FakeMemoryDao(listOf(entity(4, "项目已迁移到 Room", updatedAt = 500L)))
        val repo = MemoryRepository(dao)

        assertTrue(repo.disable(4))

        val row = dao.snapshot().single()
        assertFalse("自动维护只能软失效，不能物理删", row.enabled)
        assertEquals("项目已迁移到 Room", row.content)
        assertTrue("软失效要刷新 updatedAt", row.updatedAt > 500L)
        // 已经失效的再 disable 返回 false，不重复写
        assertFalse(repo.disable(4))
        assertFalse(repo.disable(999))
    }

    @Test
    fun `updateContent can switch category`() = runTest {
        val dao = FakeMemoryDao(listOf(entity(3, "旧结论", category = MEMORY_OTHER)))
        val repo = MemoryRepository(dao)

        repo.updateContent(3, "新结论", MEMORY_FACT)

        assertEquals(MEMORY_FACT, dao.snapshot().single().category)
    }

    // ---- 1.21.14 修复 #1：分类不再被「未指定」的调用方静默覆盖 ----

    @Test
    fun `upsert keeps existing category when caller passes null`() = runTest {
        val dao = FakeMemoryDao(listOf(entity(1, "用户偏好深色主题", category = MEMORY_PREF)))
        val repo = MemoryRepository(dao)

        // ADD 指令分支只传 personaId，等价于 category = null
        repo.upsert("用户偏好深色主题，尤其 OLED 屏")

        assertEquals(1, dao.snapshot().size)
        assertEquals(MEMORY_PREF, dao.snapshot().single().category)
    }

    @Test
    fun `upsert still switches category when caller passes one explicitly`() = runTest {
        val dao = FakeMemoryDao(listOf(entity(1, "用户偏好深色主题", category = MEMORY_PREF)))
        val repo = MemoryRepository(dao)

        repo.upsert("用户偏好深色主题，尤其 OLED 屏", category = MEMORY_PROJECT)

        assertEquals(MEMORY_PROJECT, dao.snapshot().single().category)
    }

    @Test
    fun `upsert new memory with null category falls back to other`() = runTest {
        val dao = FakeMemoryDao()
        val repo = MemoryRepository(dao)

        repo.upsert("用户偏好深色主题")

        assertEquals(1, dao.snapshot().size)
        assertEquals(MEMORY_OTHER, dao.snapshot().single().category)
    }

    @Test
    fun `promoteToGlobal clears persona only for named rows`() = runTest {
        val dao = FakeMemoryDao(
            listOf(
                entity(1, "项目使用 Kotlin 单模块构建", category = MEMORY_PROJECT, personaId = 7),
                entity(2, "偏好深色主题", category = MEMORY_PREF, personaId = 7),
            )
        )
        MemoryRepository(dao).promoteToGlobal(listOf(1))

        val rows = dao.snapshot()
        assertNull("被点名的行应变成全局", rows.first { it.id == 1L }.personaId)
        assertNotNull("没点名的行不能被顺手清掉", rows.first { it.id == 2L }.personaId)
    }

    @Test
    fun `upsert does not revive superseded history`() = runTest {
        val old = entity(1, "项目使用旧架构", updatedAt = 100L).copy(supersededBy = 2L)
        val current = entity(2, "项目已经迁移到新架构", updatedAt = 200L)
        val dao = FakeMemoryDao(listOf(old, current))

        val newId = MemoryRepository(dao).upsert("项目使用旧架构")

        assertTrue(newId != 1L)
        assertEquals(3, dao.snapshot().size)
        assertEquals(2L, dao.snapshot().first { it.id == 1L }.supersededBy)
    }

    @Test
    fun `content updates keep normalized shadow column in sync`() = runTest {
        val dao = FakeMemoryDao(listOf(entity(1, "旧正文")))
        val repo = MemoryRepository(dao)

        assertTrue(repo.updateContent(1, "新 正文"))

        val updated = dao.snapshot().single()
        assertEquals("新正文", updated.normalized)
        assertEquals(1, dao.countByNormalizedContent("新正文"))
        assertEquals(0, dao.countByNormalizedContent("旧正文"))
    }

    @Test
    fun `merge keeps normalized shadow column in sync`() = runTest {
        val dao = FakeMemoryDao(listOf(entity(1, "旧版本内容")))
        val repo = MemoryRepository(dao)

        repo.applyIngest(
            IngestDecision(
                action = IngestAction.MERGE,
                content = "最新版本 内容",
                targetId = 1L
            ),
            personaId = null
        )

        val updated = dao.snapshot().single()
        assertEquals("最新版本内容", updated.normalized)
        assertEquals(1, dao.countByNormalizedContent("最新版本内容"))
    }

    @Test
    fun `content change clears stale vector while embedding is disabled`() = runTest {
        val old = entity(1, "旧正文").copy(
            embedding = "0.1,0.2",
            embeddingDim = 2,
            embeddingModel = "old-model"
        )
        val dao = FakeMemoryDao(listOf(old))

        MemoryRepository(dao, vectorizer = null).updateContent(1, "全新正文")

        val updated = dao.snapshot().single()
        assertEquals("", updated.embedding)
        assertEquals(0, updated.embeddingDim)
        assertEquals("", updated.embeddingModel)
    }

    @Test
    fun `enabledFor filters superseded and expired rows`() = runTest {
        val now = System.currentTimeMillis()
        val dao = FakeMemoryDao(
            listOf(
                entity(1, "有效全局记忆"),
                entity(2, "已被取代", personaId = null).copy(supersededBy = 3L),
                entity(3, "已过期", personaId = null).copy(expiresAt = now - 1L),
                entity(4, "其它助手的记忆", personaId = 99L),
                entity(5, "当前助手记忆", personaId = 7L)
            )
        )

        val ids = MemoryRepository(dao).enabledFor(7L).map { it.id }.toSet()

        assertEquals(setOf(1L, 5L), ids)
    }

    @Test
    fun `delete removes dangling supersede and conflict references`() = runTest {
        val dao = FakeMemoryDao(
            listOf(
                entity(1, "旧版本").copy(supersededBy = 3L),
                entity(2, "冲突版本").copy(conflictWith = 3L),
                entity(3, "待删除的版本")
            )
        )

        MemoryRepository(dao).delete(3L)

        assertTrue(dao.snapshot().none { it.id == 3L })
        assertNull(dao.snapshot().first { it.id == 1L }.supersededBy)
        assertNull(dao.snapshot().first { it.id == 2L }.conflictWith)
    }

    @Test
    fun `vector backfill does not overwrite a concurrent content edit`() = runTest {
        val original = entity(1, "请求开始时的旧正文")
        val dao = FakeMemoryDao(listOf(original))
        var changedDuringEmbedding = false
        val vectorizer = object : MemoryVectorizer {
            override val model: String = "test-embedding"
            override suspend fun embed(text: String): FloatArray? = floatArrayOf(1f, 0f)
            override suspend fun embedAll(texts: List<String>): List<FloatArray>? {
                if (!changedDuringEmbedding) {
                    changedDuringEmbedding = true
                    val current = dao.snapshot().single()
                    dao.update(current.copy(
                        content = "用户请求期间编辑的新正文",
                        normalized = normalizeMemory("用户请求期间编辑的新正文"),
                        updatedAt = current.updatedAt + 1L
                    ))
                }
                return texts.map { floatArrayOf(0f, 1f) }
            }
        }

        val selected = MemoryRepository(dao, vectorizer).selectDetailed(
            all = listOf(original),
            query = "本轮查询内容",
            config = MemoryRecallConfig(triggers = mapOf(MEMORY_FACT to listOf("本轮查询内容")))
        )

        val stored = dao.snapshot().single()
        assertEquals("用户请求期间编辑的新正文", stored.content)
        assertEquals("用户请求期间编辑的新正文", selected.single().memory.content)
        assertEquals("", stored.embedding)
    }


    @Test
    fun `vector backfill does not write into a memory disabled during request`() = runTest {
        val original = entity(1, "请求开始时的正文")
        val dao = FakeMemoryDao(listOf(original))
        var disabledDuringEmbedding = false
        val vectorizer = object : MemoryVectorizer {
            override val model: String = "test-embedding"
            override suspend fun embed(text: String): FloatArray? = floatArrayOf(1f, 0f)
            override suspend fun embedAll(texts: List<String>): List<FloatArray>? {
                if (!disabledDuringEmbedding) {
                    disabledDuringEmbedding = true
                    val current = dao.snapshot().single()
                    dao.update(current.copy(enabled = false, updatedAt = current.updatedAt + 1L))
                }
                return texts.map { floatArrayOf(0f, 1f) }
            }
        }

        val selected = MemoryRepository(dao, vectorizer).selectDetailed(
            all = listOf(original),
            query = "本轮查询内容",
            config = MemoryRecallConfig(triggers = mapOf(MEMORY_FACT to listOf("本轮查询内容")))
        )

        val stored = dao.snapshot().single()
        assertFalse(stored.enabled)
        assertEquals("", stored.embedding)
        assertTrue(selected.isEmpty())
    }


    @Test
    fun `merge does not overwrite a target disabled during embedding`() = runTest {
        val original = entity(1, "待合并的旧正文")
        val dao = FakeMemoryDao(listOf(original))
        val vectorizer = object : MemoryVectorizer {
            override val model: String = "test-embedding"
            override suspend fun embed(text: String): FloatArray? {
                val current = dao.snapshot().single { it.id == 1L }
                dao.update(current.copy(enabled = false, updatedAt = current.updatedAt + 1L))
                return floatArrayOf(1f, 0f)
            }
            override suspend fun embedAll(texts: List<String>): List<FloatArray>? =
                texts.map { floatArrayOf(1f, 0f) }
        }

        val id = MemoryRepository(dao, vectorizer).applyIngest(
            IngestDecision(action = IngestAction.MERGE, content = "新的合并结论", targetId = 1L),
            personaId = null
        )

        val old = dao.snapshot().first { it.id == 1L }
        assertTrue(id != 1L)
        assertFalse(old.enabled)
        assertEquals("待合并的旧正文", old.content)
        assertTrue(dao.snapshot().any { it.id == id && it.content == "新的合并结论" })
    }

    @Test
    fun `supersede does not mark a target disabled during embedding`() = runTest {
        val original = entity(1, "待取代的旧正文")
        val dao = FakeMemoryDao(listOf(original))
        val vectorizer = object : MemoryVectorizer {
            override val model: String = "test-embedding"
            override suspend fun embed(text: String): FloatArray? {
                val current = dao.snapshot().single { it.id == 1L }
                dao.update(current.copy(enabled = false, updatedAt = current.updatedAt + 1L))
                return floatArrayOf(1f, 0f)
            }
            override suspend fun embedAll(texts: List<String>): List<FloatArray>? =
                texts.map { floatArrayOf(1f, 0f) }
        }

        val id = MemoryRepository(dao, vectorizer).applyIngest(
            IngestDecision(action = IngestAction.SUPERSEDE, content = "替代后的新正文", targetId = 1L),
            personaId = null
        )

        val old = dao.snapshot().first { it.id == 1L }
        assertTrue(id != 1L)
        assertFalse(old.enabled)
        assertNull(old.supersededBy)
        assertEquals("待取代的旧正文", old.content)
        assertTrue(dao.snapshot().any { it.id == id && it.content == "替代后的新正文" })
    }

    @Test
    fun `merge falls back to a new row when target became superseded`() = runTest {
        val old = entity(1, "旧结论").copy(supersededBy = 2L)
        val newer = entity(2, "新结论")
        val dao = FakeMemoryDao(listOf(old, newer))

        val id = MemoryRepository(dao).applyIngest(
            IngestDecision(
                action = IngestAction.MERGE,
                content = "抽取期间的新结论",
                targetId = 1L
            ),
            personaId = null
        )

        assertTrue(id != 1L)
        assertEquals("旧结论", dao.snapshot().first { it.id == 1L }.content)
        assertEquals(2L, dao.snapshot().first { it.id == 1L }.supersededBy)
        assertTrue(dao.snapshot().any { it.id == id && it.content == "抽取期间的新结论" && it.enabled })
    }

    /**
     * 旧记忆补向量按 32 条一批走，避免逐条产生大量 API 往返。
     * 这里只断言「分批形状」——65 条应切成 32/32/1 三批，不能是 65 批或 2 批。
     */
    @Test
    fun `backfill batches missing vectors by 32`() = runTest {
        val memories = (1..65).map { entity(it.toLong(), "第${it}条记忆正文") }
        val dao = FakeMemoryDao(memories)
        val batchSizes = mutableListOf<Int>()
        val vectorizer = object : MemoryVectorizer {
            override val model: String = "test-embedding"
            override suspend fun embed(text: String): FloatArray? = floatArrayOf(1f, 0f)
            override suspend fun embedAll(texts: List<String>): List<FloatArray>? {
                batchSizes += texts.size
                return texts.map { floatArrayOf(1f, 0f) }
            }
        }

        MemoryRepository(dao, vectorizer).selectDetailed(
            all = memories,
            query = "查询内容",
            config = MemoryRecallConfig(triggers = mapOf(MEMORY_FACT to listOf("查询内容")))
        )

        assertEquals(listOf(32, 32, 1), batchSizes)
        // 65 条全部补上向量。
        assertEquals(65, dao.snapshot().count { it.embedding.isNotEmpty() })
    }

    /**
     * 服务端少返回向量时必须**中止整批**，不能把「返回 N 个」当成「前 N 条有向量」错配下去。
     * 错配会让 A 的语义向量挂到 B 的正文上，且不会报错——属于静默数据损坏。
     */
    @Test
    fun `backfill stops when embedAll returns wrong count`() = runTest {
        val memories = (1..5).map { entity(it.toLong(), "正文${it}") }
        val dao = FakeMemoryDao(memories)
        var calls = 0
        val vectorizer = object : MemoryVectorizer {
            override val model: String = "test-embedding"
            override suspend fun embed(text: String): FloatArray? = floatArrayOf(1f, 0f)
            override suspend fun embedAll(texts: List<String>): List<FloatArray>? {
                calls += 1
                // 故意少返回一个。
                return texts.dropLast(1).map { floatArrayOf(1f, 0f) }
            }
        }

        MemoryRepository(dao, vectorizer).selectDetailed(
            all = memories,
            query = "查询内容",
            config = MemoryRecallConfig(triggers = mapOf(MEMORY_FACT to listOf("查询内容")))
        )

        // 一条都不该写入：数量不符说明这批响应不可信。
        assertEquals(0, dao.snapshot().count { it.embedding.isNotEmpty() })
        assertEquals("数量不符应立即中止，不该重试下一批", 1, calls)
    }

    /** embedAll 整体返回 null（请求失败）时同样中止，且不影响本次检索本身。 */
    @Test
    fun `backfill stops when embedAll returns null`() = runTest {
        val memories = (1..3).map { entity(it.toLong(), "正文${it}") }
        val dao = FakeMemoryDao(memories)
        var calls = 0
        val vectorizer = object : MemoryVectorizer {
            override val model: String = "test-embedding"
            override suspend fun embed(text: String): FloatArray? = floatArrayOf(1f, 0f)
            override suspend fun embedAll(texts: List<String>): List<FloatArray>? {
                calls += 1
                return null
            }
        }

        val selected = MemoryRepository(dao, vectorizer).selectDetailed(
            all = memories,
            query = "正文1",
            config = MemoryRecallConfig(triggers = mapOf(MEMORY_FACT to listOf("正文1")))
        )

        assertEquals(0, dao.snapshot().count { it.embedding.isNotEmpty() })
        assertEquals(1, calls)
        // 补向量失败不能把检索本身搞挂：仍要按词面返回结果。
        assertTrue(selected.isNotEmpty())
    }

    /** 空向量元素不写库（保留原样），避免把 0 维向量当成有效向量。 */
    @Test
    fun `backfill skips empty vectors`() = runTest {
        val memories = (1..2).map { entity(it.toLong(), "正文${it}") }
        val dao = FakeMemoryDao(memories)
        val vectorizer = object : MemoryVectorizer {
            override val model: String = "test-embedding"
            override suspend fun embed(text: String): FloatArray? = floatArrayOf(1f, 0f)
            override suspend fun embedAll(texts: List<String>): List<FloatArray>? =
                texts.map { FloatArray(0) }
        }

        MemoryRepository(dao, vectorizer).selectDetailed(
            all = memories,
            query = "正文1",
            config = MemoryRecallConfig(triggers = mapOf(MEMORY_FACT to listOf("正文1")))
        )

        assertEquals(0, dao.snapshot().count { it.embedding.isNotEmpty() })
        assertEquals(0, dao.snapshot().count { it.embeddingDim != 0 })
    }

    /** 已经带当前模型向量的记忆不该再进批次：不能对同一条反复请求。 */
    @Test
    fun `backfill skips memories that already have a usable vector`() = runTest {
        val vec = floatArrayOf(1f, 0f)
        val withVector = entity(1, "已有向量的正文").copy(
            embedding = MemoryVector.encode(vec),
            embeddingDim = vec.size,
            embeddingModel = "test-embedding"
        )
        val withoutVector = entity(2, "缺向量的正文")
        val dao = FakeMemoryDao(listOf(withVector, withoutVector))
        var embeddedTexts = mutableListOf<String>()
        val vectorizer = object : MemoryVectorizer {
            override val model: String = "test-embedding"
            override suspend fun embed(text: String): FloatArray? = floatArrayOf(1f, 0f)
            override suspend fun embedAll(texts: List<String>): List<FloatArray>? {
                embeddedTexts += texts
                return texts.map { floatArrayOf(0f, 1f) }
            }
        }

        MemoryRepository(dao, vectorizer).selectDetailed(
            all = listOf(withVector, withoutVector),
            query = "正文",
            config = MemoryRecallConfig(triggers = mapOf(MEMORY_FACT to listOf("正文")))
        )

        assertEquals(listOf("缺向量的正文"), embeddedTexts)
    }

    /** 换了嵌入模型后，旧模型的向量必须重算（语义空间不兼容）。 */
    @Test
    fun `backfill recomputes vectors when model changed`() = runTest {
        val oldVec = floatArrayOf(1f, 0f)
        val stale = entity(1, "旧模型算过的正文").copy(
            embedding = MemoryVector.encode(oldVec),
            embeddingDim = oldVec.size,
            embeddingModel = "old-model"
        )
        val dao = FakeMemoryDao(listOf(stale))
        var embeddedTexts = mutableListOf<String>()
        val vectorizer = object : MemoryVectorizer {
            override val model: String = "new-model"
            override suspend fun embed(text: String): FloatArray? = floatArrayOf(1f, 0f)
            override suspend fun embedAll(texts: List<String>): List<FloatArray>? {
                embeddedTexts += texts
                return texts.map { floatArrayOf(0f, 1f) }
            }
        }

        MemoryRepository(dao, vectorizer).selectDetailed(
            all = listOf(stale),
            query = "正文",
            config = MemoryRecallConfig(triggers = mapOf(MEMORY_FACT to listOf("正文")))
        )

        assertEquals(listOf("旧模型算过的正文"), embeddedTexts)
        assertEquals("new-model", dao.snapshot().single().embeddingModel)
    }

    /** 未启用嵌入模型时一个网络请求都不该发。 */
    @Test
    fun `no embedding requests when model is blank`() = runTest {
        val memories = (1..3).map { entity(it.toLong(), "正文${it}") }
        val dao = FakeMemoryDao(memories)
        var calls = 0
        val vectorizer = object : MemoryVectorizer {
            override val model: String = ""
            override suspend fun embed(text: String): FloatArray? { calls += 1; return floatArrayOf(1f) }
            override suspend fun embedAll(texts: List<String>): List<FloatArray>? {
                calls += 1
                return texts.map { floatArrayOf(1f) }
            }
        }

        MemoryRepository(dao, vectorizer).selectDetailed(
            all = memories,
            query = "正文1",
            config = MemoryRecallConfig(triggers = mapOf(MEMORY_FACT to listOf("正文1")))
        )

        assertEquals("未配置模型时不许发请求", 0, calls)
    }

}
