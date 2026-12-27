package com.mobileagent.data.repo

import com.mobileagent.util.AppLog
import kotlinx.coroutines.CancellationException

import com.mobileagent.data.db.MemoryDao
import com.mobileagent.model.MEMORY_OTHER
import com.mobileagent.model.MEMORY_SOURCE_AUTO
import com.mobileagent.model.MemoryEntity
import com.mobileagent.model.PERSONA_MEMORY_GLOBAL_ONLY
import com.mobileagent.model.PERSONA_MEMORY_OFF
import com.mobileagent.model.PersonaEntity
import kotlinx.coroutines.flow.Flow
import kotlin.math.max

/** 「被长句包含」也算同一条的最低长度，避免短词吞掉长句。 */
internal const val SAME_MEMORY_MIN_OVERLAP = 8

/**
 * 两条记忆是否在说同一件事：归一化后相等，或较短的一条（≥ [SAME_MEMORY_MIN_OVERLAP] 字符）
 * 被较长的完整包含。
 */
internal fun isSameMemory(a: String, b: String): Boolean {
    val x = normalizeMemory(a)
    val y = normalizeMemory(b)
    if (x.isEmpty() || y.isEmpty()) return false
    if (x == y) return true
    val short = if (x.length <= y.length) x else y
    val long = if (x.length <= y.length) y else x
    return short.length >= SAME_MEMORY_MIN_OVERLAP && long.contains(short)
}

/**
 * 归一化：删掉全部空白再转小写，用于去重比对（P2-11①）。
 *
 * 口径与 [com.mobileagent.data.db.MemoryDao.countByNormalizedContent] 的 SQL 严格对齐：
 * 那边的 `replace(...)` 逐个删掉空格/TAB/LF/CR/全角空格后 `lower()`，这里用 [Char.isWhitespace]
 * 过滤后 `lowercase()`。「A B」「A  B」「AB」「a\tb」四种写法归一后同形，
 * 不再出现「『A B』与『AB』互相绕过 add 去重」的漏洞。
 *
 * 注意：NBSP(\u00A0) 的 [Char.isWhitespace] 为 false，但 SQL 侧 `replace(..., char(160), '')`
 * 明确删了它，所以这里也要显式删掉 NBSP，否则「a\u00A0b」在 Kotlin 侧归一成「a\u00A0b」、
 * 在 SQL 侧归一成「ab」，去重仍会漏判（两边必须同一集合）。
 *
 * [isSameMemory] 的「短句被长句包含」仍用它：删空白后包含关系只会更强（"ab" ⊂ "xaby"
 * 与 "a b" ⊂ "x a by" 同判定），没有语义回退；仅长度门槛 [SAME_MEMORY_MIN_OVERLAP]
 * 现在按去空白后的长度计算，比旧口径略短一点，属收紧侧（更容易命中去重），不会漏判重复。
 */
internal fun normalizeMemory(text: String): String =
    text.filterNot { it.isWhitespace() || it in INVISIBLE_SEPARATORS }.lowercase()

/**
 * [Char.isWhitespace] 判 false、但视觉上就是空白的码点，归一化时必须一并删掉。
 *
 * 这批码点是 P2-13 收尾时实测出来的：旧实现「SQL 侧 6 层 replace」根本不认识它们，
 * 而 Kotlin 侧的 `isWhitespace()` 也不认——两侧都不删，于是「a b」这类串
 * 与「ab」永远互相绕过去重。改成影子列后只有一个实现，这里把它补全。
 */
private val INVISIBLE_SEPARATORS: Set<Char> =
    setOf('\u00A0', '\u0085', '\u2007', '\u202F')

class MemoryRepository(
    private val dao: MemoryDao,
    private val vectorizer: MemoryVectorizer? = null,
    private val transactionRunner: TransactionRunner = TransactionRunner.Direct
) {

    fun observeAll(): Flow<List<MemoryEntity>> = dao.observeAll()

    suspend fun enabled(): List<MemoryEntity> = dao.enabled()

    /** 当前助手可用的启用记忆：全局 + 归属该助手的。 */
    suspend fun enabledFor(personaId: Long?): List<MemoryEntity> {
        val now = System.currentTimeMillis()
        return dao.enabled().filter { memory ->
            (memory.personaId == null || memory.personaId == personaId) &&
                memory.supersededBy == null &&
                (memory.expiresAt == null || memory.expiresAt <= 0L || memory.expiresAt > now)
        }
    }

    /** 按助手记忆策略过滤可用记忆：all = 全局 + 专属，global_only = 仅全局，off = 空列表。 */
    suspend fun enabledFor(personaId: Long?, memoryMode: String): List<MemoryEntity> {
        if (memoryMode == PERSONA_MEMORY_OFF) return emptyList()
        if (memoryMode == PERSONA_MEMORY_GLOBAL_ONLY) {
            val now = System.currentTimeMillis()
            return dao.enabled().filter { memory ->
                memory.personaId == null &&
                    memory.supersededBy == null &&
                    (memory.expiresAt == null || memory.expiresAt <= 0L || memory.expiresAt > now)
            }
        }
        return enabledFor(personaId)
    }

    /** 按完整助手实体过滤可用记忆；null 视作默认助手（全局池）。 */
    suspend fun enabledFor(persona: PersonaEntity?): List<MemoryEntity> =
        if (persona == null) enabledFor(null as Long?)
        else enabledFor(persona.id, persona.normalizedMemoryMode())

    /** 生产召回入口：Embedding 可用时先向量化 query，并按批次补齐旧记忆；失败自动退化为词面检索。 */
    suspend fun selectDetailed(
        all: List<MemoryEntity>,
        query: String,
        config: MemoryRecallConfig
    ): List<ScoredMemory> {
        if (all.isEmpty()) return emptyList()
        val activeVectorizer = vectorizer
        val model = activeVectorizer?.model?.takeIf { it.isNotBlank() }
            ?: return MemorySelector.selectDetailed(all, query, config)
        if (query.isBlank()) return MemorySelector.selectDetailed(all, query, config)

        val (vectorizedMemories, predecodedVectors) = backfillMissingVectors(all, activeVectorizer, model)
        val queryVector = activeVectorizer.embed(query)
        return MemorySelector.selectDetailed(
            vectorizedMemories,
            query,
            config,
            queryVector = queryVector,
            currentEmbeddingModel = model,
            predecodedVectors = predecodedVectors
        )
    }

    suspend fun select(
        all: List<MemoryEntity>,
        query: String,
        config: MemoryRecallConfig
    ): List<MemoryEntity> = selectDetailed(all, query, config).map { it.memory }

    /** 旧记忆首次进入语义检索时按 32 条/请求批量补向量，避免逐条产生大量 API 往返。 */
    private suspend fun backfillMissingVectors(
        all: List<MemoryEntity>,
        activeVectorizer: MemoryVectorizer,
        model: String
    ): Pair<List<MemoryEntity>, Map<Long, FloatArray>> {
        val now = System.currentTimeMillis()
        val decoded = HashMap<Long, FloatArray>(all.size)
        val missing = mutableListOf<MemoryEntity>()
        for (memory in all) {
            if (!memory.enabled || memory.supersededBy != null) continue
            if (memory.expiresAt != null && memory.expiresAt > 0L && memory.expiresAt <= now) continue
            val vec = MemoryVector.usableVector(memory, model)
            if (vec != null) {
                decoded[memory.id] = vec
            } else {
                missing += memory
            }
        }
        if (missing.isEmpty()) return all to decoded
        // 单轮最多同步回填 4 批（128 条），避免首次开启向量或切换模型时长时间卡死对话轮次。
        for (batch in missing.chunked(32).take(4)) {
            val vectors = activeVectorizer.embedAll(batch.map { it.content }) ?: break
            if (vectors.size != batch.size) break
            batch.zip(vectors).forEach { (memory, vector) ->
                if (vector.isNotEmpty()) {
                    val updated = memory.copy(
                        embedding = MemoryVector.encode(vector),
                        embeddingDim = vector.size,
                        embeddingModel = model
                    )
                    try {
                        dao.updateEmbeddingIfContentMatches(
                            id = memory.id,
                            content = memory.content,
                            embedding = updated.embedding,
                            embeddingDim = updated.embeddingDim,
                            embeddingModel = updated.embeddingModel,
                            now = System.currentTimeMillis()
                        )
                        decoded[memory.id] = vector
                        // 影响行数为 0 表示正文、启用状态或有效期已变化；保留数据库现状。
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        AppLog.error("memory-embed", "保存记忆向量失败（id=${memory.id}）：${error.message}")
                    }
                }
            }
        }
        // 请求期间用户可能编辑、停用或删除记忆；用数据库最新快照构造召回候选，
        // 已删除的条目不应继续以旧正文参与本轮检索。
        val refreshNow = System.currentTimeMillis()
        val latestById = dao.all().associateBy { it.id }
        val refreshed = all.mapNotNull { original ->
            latestById[original.id]?.takeIf { latest ->
                latest.personaId == original.personaId &&
                    latest.enabled &&
                    latest.supersededBy == null &&
                    (latest.expiresAt == null || latest.expiresAt <= 0L || latest.expiresAt > refreshNow)
            }
        }
        // 若正文在回填期间被并发修改，移除旧缓存向量，交由 MemorySelector 按最新条目重判。
        val originalContentById = all.associate { it.id to it.content }
        refreshed.forEach { latest ->
            if (originalContentById[latest.id] != latest.content) {
                decoded.remove(latest.id)
            }
        }
        return refreshed to decoded
    }

    /** 内容变动后重算向量；未启用 Embedding 时完全不发网络请求。 */
    private suspend fun withEmbedding(memory: MemoryEntity, force: Boolean = false): MemoryEntity {
        val activeVectorizer = vectorizer
        val model = activeVectorizer?.model?.takeIf { it.isNotBlank() }
        if (model == null) {
            // Embedding 关闭期间仍允许编辑正文，但不能把旧正文的向量留给新内容。
            return if (force) memory.copy(embedding = "", embeddingDim = 0, embeddingModel = "") else memory
        }
        if (!force && MemoryVector.usableVector(memory, model) != null) return memory
        val vector = activeVectorizer.embed(memory.content)
        return if (vector != null && vector.isNotEmpty()) {
            memory.copy(
                embedding = MemoryVector.encode(vector),
                embeddingDim = vector.size,
                embeddingModel = model
            )
        } else {
            // 内容已变化但嵌入请求失败时清掉旧向量，不能把旧正文的语义向量配给新正文。
            memory.copy(embedding = "", embeddingDim = 0, embeddingModel = "")
        }
    }

    /** 新增记忆；内容重复（归一化后）则跳过，返回 null。 */
    suspend fun add(content: String, category: String = MEMORY_OTHER, personaId: Long? = null): Long? {
        val value = content.trim()
        if (value.isEmpty()) return null
        val normalized = normalizeMemory(value)
        // 先快速查重避免无意义的向量计算；真正入库前仍在同一事务内复检，消除并发 TOCTOU 竞态。
        if (dao.countActiveByNormalizedContent(normalized, personaId) > 0) return null
        val now = System.currentTimeMillis()
        val prepared = withEmbedding(MemoryEntity(
            content = value,
            normalized = normalized,
            category = category,
            personaId = personaId,
            createdAt = now,
            updatedAt = now
        ))
        return transactionRunner.run {
            if (dao.countActiveByNormalizedContent(normalized, personaId) > 0) null
            else dao.insert(prepared)
        }
    }

    suspend fun update(memory: MemoryEntity) {
        val before = dao.findById(memory.id)
        val changedText = before?.content != memory.content
        val embedded = withEmbedding(
            memory.copy(updatedAt = System.currentTimeMillis(), normalized = normalizeMemory(memory.content)),
            force = changedText
        )
        transactionRunner.run {
            val latest = dao.findById(memory.id)
            val merged = if (before != null && latest != null) {
                latest.copy(
                    content = embedded.content,
                    normalized = embedded.normalized,
                    category = if (memory.category != before.category) memory.category else latest.category,
                    enabled = if (memory.enabled != before.enabled) memory.enabled else latest.enabled,
                    pinned = if (memory.pinned != before.pinned) memory.pinned else latest.pinned,
                    personaId = if (memory.personaId != before.personaId) memory.personaId else latest.personaId,
                    expiresAt = if (memory.expiresAt != before.expiresAt) memory.expiresAt else latest.expiresAt,
                    supersededBy = if (memory.supersededBy != before.supersededBy) memory.supersededBy else latest.supersededBy,
                    embedding = if (changedText || embedded.embedding.isNotBlank()) embedded.embedding else latest.embedding,
                    embeddingDim = if (changedText || embedded.embedding.isNotBlank()) embedded.embeddingDim else latest.embeddingDim,
                    embeddingModel = if (changedText || embedded.embedding.isNotBlank()) embedded.embeddingModel else latest.embeddingModel,
                    updatedAt = embedded.updatedAt
                )
            } else {
                embedded
            }
            dao.update(merged)
        }
    }

    /**
     * 写入一条记忆：已有语义重复（归一化相等 / 短句被长句完整包含）就原地覆盖那条并重新启用，
     * 否则新增。自动记忆维护靠它把「旧结论」改掉，而不是堆出两条互相矛盾的记忆。
     */
    suspend fun upsert(content: String, category: String? = null, personaId: Long? = null): Long? {
        val value = content.trim()
        if (value.isEmpty()) return null
        val now = System.currentTimeMillis()
        // 模糊匹配无法下推 SQL，只能读全表；记忆库规模是几十条，代价可接受。
        val existing = dao.all().firstOrNull {
            it.personaId == personaId && it.supersededBy == null && isSameMemory(it.content, value)
        }
        if (existing != null) {
            // category 为 null 表示调用方「未指定分类」：沿用原分类，别把偏好/项目降级成「其他」
            val embedded = withEmbedding(
                existing.copy(
                    content = value,
                    normalized = normalizeMemory(value),
                    category = category ?: existing.category,
                    enabled = true,
                    updatedAt = now
                ),
                force = existing.content != value
            )
            return transactionRunner.run {
                val latest = dao.all().firstOrNull { it.id == existing.id }
                if (latest != null && latest.supersededBy == null &&
                    latest.content == existing.content && latest.updatedAt == existing.updatedAt
                ) {
                    dao.update(
                        latest.copy(
                            content = embedded.content,
                            normalized = embedded.normalized,
                            category = category ?: latest.category,
                            enabled = true,
                            embedding = embedded.embedding,
                            embeddingDim = embedded.embeddingDim,
                            embeddingModel = embedded.embeddingModel,
                            updatedAt = now
                        )
                    )
                    existing.id
                } else {
                    if (dao.countActiveByNormalizedContent(embedded.normalized, personaId) > 0) {
                        dao.all().firstOrNull {
                            it.personaId == personaId && it.enabled && it.supersededBy == null &&
                                it.normalized == embedded.normalized
                        }?.id
                    } else {
                        dao.insert(
                            MemoryEntity(
                                content = embedded.content,
                                normalized = embedded.normalized,
                                category = embedded.category,
                                personaId = personaId,
                                embedding = embedded.embedding,
                                embeddingDim = embedded.embeddingDim,
                                embeddingModel = embedded.embeddingModel,
                                createdAt = now,
                                updatedAt = now
                            )
                        )
                    }
                }
            }
        }
        val normalized = normalizeMemory(value)
        val prepared = withEmbedding(MemoryEntity(
            content = value,
            normalized = normalized,
            category = category ?: MEMORY_OTHER,
            personaId = personaId,
            createdAt = now,
            updatedAt = now
        ))
        return transactionRunner.run {
            if (dao.countActiveByNormalizedContent(normalized, personaId) > 0) {
                dao.all().firstOrNull {
                    it.personaId == personaId && it.enabled && it.supersededBy == null &&
                        it.normalized == normalized
                }?.id
            } else {
                dao.insert(prepared)
            }
        }
    }

    /** 按 id 改写正文（可选同时改分类）；id 不存在或正文为空返回 false。 */
    suspend fun updateContent(id: Long, content: String, category: String? = null): Boolean {
        val value = content.trim()
        if (id <= 0 || value.isEmpty()) return false
        val target = dao.findById(id) ?: return false
        val now = System.currentTimeMillis()
        val prepared = withEmbedding(
            target.copy(
                content = value,
                normalized = normalizeMemory(value),
                category = category ?: target.category,
                updatedAt = now
            ),
            force = target.content != value
        )
        // 向量计算在事务外完成；事务内重读最新行再合并字段，避免覆盖并发对 enabled/pinned/expiresAt 的改动。
        return transactionRunner.run {
            val latest = dao.findById(id) ?: return@run false
            dao.update(
                latest.copy(
                    content = prepared.content,
                    normalized = prepared.normalized,
                    category = category ?: latest.category,
                    embedding = prepared.embedding,
                    embeddingDim = prepared.embeddingDim,
                    embeddingModel = prepared.embeddingModel,
                    updatedAt = now
                )
            )
            true
        }
    }

    /**
     * 软失效：自动维护判定「这条已过时」时只把 enabled 置 false，永不物理删除。
     * 用户仍能在记忆页看到它并手动重新启用 / 删除；模型侧不会再注入。
     */
    suspend fun disable(id: Long): Boolean {
        var disabled = false
        transactionRunner.run {
            val rows = dao.all()
            val target = rows.firstOrNull { it.id == id } ?: return@run
            if (!target.enabled) return@run
            val now = System.currentTimeMillis()
            // 两端指针同清（P2-9）：停用后自身不再指向新条，指向它的旧条也不再指向一条停用记录，
            // 否则追溯链会挂在一条模型侧永不再注入的记忆上。
            dao.update(target.copy(enabled = false, supersededBy = null, updatedAt = now))
            rows.filter { it.id != id && it.supersededBy == id }.forEach {
                // 指针要清（不留悬空引用），但旧结论不能因此复活：
                // 它本来就是被推翻的版本，停用目标时一并停用，否则会重新进入召回池。
                dao.update(it.copy(supersededBy = null, enabled = false, updatedAt = now))
            }
            disabled = true
        }
        return disabled
    }

    suspend fun delete(id: Long) {
        transactionRunner.run {
            val rows = dao.all()
            if (rows.none { it.id == id }) return@run
            val now = System.currentTimeMillis()
            // 先解除所有指向被删条目的版本/冲突关系，避免留下永久失效的悬空引用。
            rows.filter { it.id != id && (it.supersededBy == id || it.conflictWith == id) }.forEach { row ->
                // 被本条目取代过的旧结论：清指针的同时必须停用，否则删掉新版本会让
                // 旧结论（内容已被推翻）重新进入召回池。conflictWith 只清指针——
                // 冲突对端本身仍可能有效，不该连带停用。
                val wasSupersededByTarget = row.supersededBy == id
                dao.update(row.copy(
                    supersededBy = row.supersededBy.takeUnless { it == id },
                    conflictWith = row.conflictWith.takeUnless { it == id },
                    enabled = if (wasSupersededByTarget) false else row.enabled,
                    updatedAt = now
                ))
            }
            dao.delete(id)
        }
    }

    /**
     * 命中回写（1.21.18）：被注入给模型的记忆累加 useCount 与 lastUsedAt。
     *
     * 检索侧的「常用优先」靠它，所以必须和注入同一次调用里发生；
     * 失败不影响本轮回答，调用方负责吞异常。
     */
    suspend fun bumpUsage(ids: List<Long>, now: Long = System.currentTimeMillis()) {
        val valid = ids.filter { it > 0L }.distinct()
        if (valid.isEmpty()) return
        valid.chunked(500).forEach { batch -> dao.bumpUsage(batch, now) }
    }

    /**
     * 落库一次抽取决策（M3 写入闭环）。
     *
     * SKIP 直接返回 null；MERGE 覆盖目标正文（置信度取两者较高）；SUPERSEDE 新增一条并把旧条
     * 的 [MemoryEntity.supersededBy] 指向新条（旧正文保留，检索侧过滤、追溯链不断）。
     */
    suspend fun applyIngest(
        decision: IngestDecision,
        personaId: Long?,
    ): Long? {
        if (!decision.writesMemory) return null
        val now = System.currentTimeMillis()
        // 抽取请求可能在模型生成期间遇到用户停用、删除、过期或取代目标；旧快照不能反向复活它。
        val target = decision.targetId?.let { id ->
            dao.findById(id)?.takeIf { memory ->
                memory.enabled &&
                    memory.supersededBy == null &&
                    (memory.expiresAt == null || memory.expiresAt <= 0L || memory.expiresAt > now) &&
                    memory.personaId == personaId
            }
        }
        return when (decision.action) {
            IngestAction.SKIP -> null

            IngestAction.MERGE -> {
                if (target == null) {
                    insertAuto(decision, personaId, now)
                } else {
                    // 1.21.22：跨会话「支持度抬升」属计划外行为，已摘除；MERGE 只取较高置信度。
                    // 向量请求可能让出线程；落库时用 expectedContent + expectedUpdatedAt 原子复核，
                    // 若期间被编辑/停用/取代/迁移归属，则放弃覆盖并将新结论作为新增保存。
                    val merged = withEmbedding(
                        target.copy(
                            content = decision.content,
                            normalized = normalizeMemory(decision.content),
                            updatedAt = now,
                            confidence = max(target.confidence, decision.confidence),
                        ),
                        force = target.content != decision.content
                    )
                    val updated = dao.mergeIfCurrent(
                        id = target.id,
                        expectedContent = target.content,
                        expectedUpdatedAt = target.updatedAt,
                        content = merged.content,
                        normalized = merged.normalized,
                        updatedAt = merged.updatedAt,
                        confidence = merged.confidence,
                        embedding = merged.embedding,
                        embeddingDim = merged.embeddingDim,
                        embeddingModel = merged.embeddingModel,
                        // 合并＝这条结论被更新、仍然有效，auto 条目要按类别重算到期时间；
                        // manual/tool 等来源原样保留，不因被合并过就获得过期时间。
                        expiresAt = autoMemoryExpiresAtForMerge(
                            source = target.source,
                            category = target.category,
                            currentExpiresAt = target.expiresAt,
                            now = now,
                        ),
                        now = System.currentTimeMillis(),
                        personaId = personaId
                    )
                    if (updated > 0) target.id else insertAuto(decision, personaId, now)
                }
            }

            IngestAction.SUPERSEDE -> insertAuto(decision, personaId, now, supersedeTarget = target)

            IngestAction.ADD -> insertAuto(decision, personaId, now)
        }
    }

    /** 一键提升为全局：清空归属助手，所有助手共享（1.21.20 M4）。 */
    suspend fun promoteToGlobal(ids: List<Long>) {
        if (ids.isEmpty()) return
        val now = System.currentTimeMillis()
        transactionRunner.run {
            ids.chunked(500).forEach { batch -> dao.promoteToGlobal(batch, now) }
        }
    }

    /**
     * 批量设置过期时间（1.23.104 治理能力）。
     *
     * [expiresAt] 传 0 或负数 = 取消过期。不刷新 `updatedAt`——理由见
     * [com.mobileagent.data.db.MemoryDao.setExpiresAt] 的注释（否则条目会从「待清理」里消失）。
     */
    suspend fun setExpiresAt(ids: List<Long>, expiresAt: Long) {
        if (ids.isEmpty()) return
        transactionRunner.run {
            ids.chunked(500).forEach { batch -> dao.setExpiresAt(batch, expiresAt) }
        }
    }

    private suspend fun insertAuto(
        decision: IngestDecision,
        personaId: Long?,
        now: Long,
        supersedeTarget: MemoryEntity? = null,
    ): Long? {
        // 向量网络请求放在事务外，避免长耗时请求占住 Room 写锁。
        val prepared = withEmbedding(MemoryEntity(
            content = decision.content,
            normalized = normalizeMemory(decision.content),
            category = decision.category,
            personaId = personaId,
            createdAt = now,
            updatedAt = now,
            source = MEMORY_SOURCE_AUTO,
            confidence = decision.confidence,
            conflictWith = decision.conflictWithId,
            // 自动记忆按类别设存活期（L1）：project 30 天、fact 90 天、pref/other 永不过期。
            // 只在这一条 auto 写入路径上填，manual/tool 来源的条目一律保持 null（永不过期），
            // 用户手写的记忆不该被自动清理逻辑碰到。
            expiresAt = autoMemoryExpiresAt(decision.category, now),
        ))
        var insertedId = 0L
        transactionRunner.run {
            if (supersedeTarget == null && decision.conflictWithId == null &&
                dao.countActiveByNormalizedContent(prepared.normalized, personaId) > 0
            ) {
                insertedId = dao.all().firstOrNull {
                    it.personaId == personaId && it.enabled && it.supersededBy == null &&
                        it.normalized == prepared.normalized
                }?.id ?: 0L
                return@run
            }
            val id = dao.insert(prepared)
            insertedId = id
            // 冲突双向互指：旧条也记一笔指向新条，记忆页才能把两端都列进待确认队列。
            if (id > 0L && decision.conflictWithId != null) {
                dao.findById(decision.conflictWithId)?.let { other ->
                    dao.update(other.copy(conflictWith = id, updatedAt = now))
                }
            }
            if (supersedeTarget != null && id > 0L && id != supersedeTarget.id) {
                // 新增与标记旧版本取代放在同一事务内原子提交，防止中途崩溃留下双活记忆。
                dao.supersedeIfCurrent(
                    id = supersedeTarget.id,
                    expectedContent = supersedeTarget.content,
                    expectedUpdatedAt = supersedeTarget.updatedAt,
                    newId = id,
                    updatedAt = now,
                    now = System.currentTimeMillis(),
                    personaId = personaId
                )
            }
        }
        return insertedId
    }
}
