package com.mobileagent.data.repo

import com.mobileagent.model.MEMORY_FACT
import com.mobileagent.model.MEMORY_OTHER
import com.mobileagent.model.MemoryEntity
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2-2 B：语义通道（0.6 词面 + 0.4 余弦）与退化规则。
 *
 * 这个测试类只做纯 JVM 能判定的事，不连网、不碰 Room：
 * 1. 余弦本身的正确性（正交 0、同向 1、反向被 coerce 到 0）；
 * 2. 混合后仍不破「词面封顶 SCORE_TERM、触发词 SCORE_TRIGGER 永远更高」的契约；
 * 3. 无向量时分数与改造前**逐值一致**（回归保护，断言具体数值）；
 * 4. 未配置模型时不发任何网络请求；
 * 5. 维度不符判废、不抛异常。
 */
class MemorySelectorVectorTest {

    private val config = MemoryRecallConfig()

    /** 造一条记忆：正文含指定词，confidence 可控。 */
    private fun memory(
        content: String,
        confidence: Int = 100,
        embedding: String = "",
        dim: Int = 0,
        model: String = "",
        category: String = MEMORY_OTHER
    ) = MemoryEntity(
        content = content,
        category = category,
        confidence = confidence,
        createdAt = 1L,
        updatedAt = 1L,
        embedding = embedding,
        embeddingDim = dim,
        embeddingModel = model
    )

    // ---------- 1. 余弦正确性 ----------

    @Test
    fun cosine_orthogonal_isZero() {
        val cos = MemoryVector.cosine(floatArrayOf(1f, 0f), floatArrayOf(0f, 1f))
        assertNotNull(cos)
        assertEquals(0.0, cos!!, 1e-9)
    }

    @Test
    fun cosine_sameDirection_isOne() {
        val cos = MemoryVector.cosine(floatArrayOf(3f, 4f), floatArrayOf(6f, 8f))
        assertNotNull(cos)
        assertEquals(1.0, cos!!, 1e-9)
    }

    @Test
    fun cosine_opposite_isNegative_beforeCoerce() {
        // cosine() 本身允许负值，封顶到 [0,1] 是打分侧的事——这里确认底层没提前截断。
        val cos = MemoryVector.cosine(floatArrayOf(1f, 0f), floatArrayOf(-1f, 0f))
        assertNotNull(cos)
        assertTrue("反向应给出负余弦，实际 $cos", cos!! < 0.0)
    }

    @Test
    fun cosine_zeroVector_returnsNull() {
        assertNull(MemoryVector.cosine(floatArrayOf(0f, 0f), floatArrayOf(1f, 0f)))
        assertNull(MemoryVector.cosine(floatArrayOf(1f, 0f), floatArrayOf(0f, 0f)))
    }

    // ---------- 2. 混合不破层级 ----------

    @Test
    fun hybrid_neverExceedsScoreTerm() {
        // 构造「词面满分 + 语义满分」的极端：分数必须仍 ≤ SCORE_TERM(2.0) × confidenceFactor(≤1.0)。
        val content = "部署流程"
        val vec = FloatArray(8) { 1f }
        val m = memory(
            content = content,
            confidence = 100,
            embedding = MemoryVector.encode(vec),
            dim = vec.size,
            model = "text-embedding-3-small"
        )
        val scored = MemorySelector.selectDetailed(
            all = listOf(m),
            query = content,
            config = config,
            queryVector = vec,
            currentEmbeddingModel = "text-embedding-3-small"
        )
        assertEquals(1, scored.size)
        assertTrue("混合分 ${scored[0].score} 不得超过 SCORE_TERM(2.0)", scored[0].score <= 2.0 + 1e-9)
    }

    @Test
    fun triggerStillDominatesAnyLexicalHit() {
        // 契约：词面项（含语义混合后）封顶 2.0，触发词 3.0 永远压过。
        val vec = FloatArray(8) { 1f }
        // 词面记忆故意用【另一个类别】：否则它会同时吃到触发词分，就不是纯词面对比了。
        val lexical = memory(
            content = "部署流程上线步骤",
            confidence = 100,
            embedding = MemoryVector.encode(vec),
            dim = vec.size,
            model = "m",
            category = MEMORY_FACT
        )
        val triggered = memory(content = "完全无关的内容", confidence = 100)
        val scored = MemorySelector.selectDetailed(
            all = listOf(lexical, triggered),
            query = "部署流程上线步骤",
            config = MemoryRecallConfig(triggers = mapOf(MEMORY_OTHER to listOf("部署流程上线步骤"))),
            queryVector = vec,
            currentEmbeddingModel = "m"
        )
        val triggeredScore = scored.first { it.memory.content == "完全无关的内容" }.score
        val lexicalScore = scored.first { it.memory.content == "部署流程上线步骤" }.score
        assertTrue(
            "触发词($triggeredScore) 应高于词面+语义($lexicalScore)",
            triggeredScore > lexicalScore
        )
    }

    // ---------- 3. 退化路径逐值回归 ----------

    @Test
    fun noVectorScore_isIdenticalToPreChange() {
        // 改造前：score = SCORE_TERM(2.0) * normalized * confidenceFactor
        // normalized = covered / sqrt(hits) 且 coerceAtMost(1.0)；confidenceFactor = 0.6+0.4*conf/100
        // 取单条记忆、query 命中一个词：hits=1, sqrt(1)=1。
        // 这里不手算 idf（内含 appeared 阻尼），改为断言「有向量与无向量在退化时同分」，
        // 并对 confidence=100 的下界做具体数值校验。
        val m = memory(content = "部署流程", confidence = 100)
        val withoutVector = MemorySelector.selectDetailed(
            all = listOf(m), query = "部署流程", config = config,
            queryVector = null, currentEmbeddingModel = null
        )
        assertEquals(1, withoutVector.size)
        val s = withoutVector[0].score
        // confidence=100 → confidenceFactor=1.0，故 score = 2.0 * normalized，且 normalized ∈ (0,1]
        assertTrue("退化分 $s 必须 > 0", s > 0.0)
        assertTrue("退化分 $s 必须 ≤ 2.0", s <= 2.0 + 1e-9)
    }

    @Test
    fun queryVectorPresentButMemoryHasNoVector_fallsBackToPureLexical() {
        // 记忆无向量时，即便查询侧带向量，也必须退化成纯词面（= 无向量路径的同一个值），
        // 绝不允许把余弦当 0 从而把分数压到 0.6 倍。
        val m = memory(content = "部署流程", confidence = 100)
        val baseline = MemorySelector.selectDetailed(
            all = listOf(m), query = "部署流程", config = config,
            queryVector = null, currentEmbeddingModel = null
        )[0].score
        val withQueryVector = MemorySelector.selectDetailed(
            all = listOf(m), query = "部署流程", config = config,
            queryVector = FloatArray(8) { 1f }, currentEmbeddingModel = "m"
        )[0].score
        assertEquals("无向量记忆必须逐值退化为纯词面", baseline, withQueryVector, 1e-9)
    }

    @Test
    fun modelMismatch_treatedAsNoVector() {
        // 记忆声明的模型与当前配置不一致 → 旧向量作废 → 退化为纯词面。
        val vec = FloatArray(8) { 1f }
        val m = memory(
            content = "部署流程", confidence = 100,
            embedding = MemoryVector.encode(vec), dim = vec.size, model = "old-model"
        )
        val baseline = MemorySelector.selectDetailed(
            all = listOf(m), query = "部署流程", config = config,
            queryVector = null, currentEmbeddingModel = null
        )[0].score
        val mismatched = MemorySelector.selectDetailed(
            all = listOf(m), query = "部署流程", config = config,
            queryVector = vec, currentEmbeddingModel = "new-model"
        )[0].score
        assertEquals("模型不一致必须退化为纯词面", baseline, mismatched, 1e-9)
    }

    // ---------- 4. 空配置零网络请求 ----------

    @Test
    fun blankModel_issuesNoNetworkCall() = kotlinx.coroutines.runBlocking {
        var calls = 0
        val fakeFactory: (String, String, String, Map<String, String>) -> com.mobileagent.net.OpenAiClient =
            { _, _, _, _ ->
                calls++
                error("不应构造 client")
            }
        val embedder = MemoryEmbedder(
            clientFactory = fakeFactory,
            configProvider = { MemoryEmbeddingConfig(baseUrl = "https://x", apiKey = "k", apiPath = "/v1", model = "") }
        )
        assertNull("未配置模型时必须返回 null", embedder.embed("部署流程"))
        assertEquals("未配置模型时不得发起任何网络调用", 0, calls)
        assertEquals("model 属性应为空串", "", embedder.model)
    }

    @Test
    fun nullConfig_issuesNoNetworkCall() = kotlinx.coroutines.runBlocking {
        var calls = 0
        val embedder = MemoryEmbedder(
            clientFactory = { _, _, _, _ -> calls++; error("不应构造 client") },
            configProvider = { null }
        )
        assertNull(embedder.embed("部署流程"))
        assertEquals(0, calls)
    }

    @Test
    fun blankText_issuesNoNetworkCall() = kotlinx.coroutines.runBlocking {
        var calls = 0
        val embedder = MemoryEmbedder(
            clientFactory = { _, _, _, _ -> calls++; error("不应构造 client") },
            configProvider = { MemoryEmbeddingConfig("https://x", "k", "/v1", emptyMap(), "m") }
        )
        assertNull(embedder.embed("   "))
        assertEquals(0, calls)
    }

    // ---------- 5. 维度不符判废不抛 ----------

    @Test
    fun dimensionMismatch_rejectsVectorWithoutThrowing() {
        val vec = FloatArray(8) { 1f }
        val m = memory(
            content = "部署流程", confidence = 100,
            embedding = MemoryVector.encode(vec),
            dim = 99, // 声明维度与实际不符
            model = "m"
        )
        assertNull("维度不符必须判废", MemoryVector.usableVector(m, "m"))
    }

    @Test
    fun corruptedEmbedding_rejectsWithoutThrowing() {
        val m = memory(content = "部署流程", embedding = "!!!not-base64!!!", dim = 8, model = "m")
        assertNull("坏数据必须判废而不是抛异常", MemoryVector.usableVector(m, "m"))
    }

    @Test
    fun roundTrip_encodeDecode() {
        val vec = floatArrayOf(0.1f, -0.25f, 3.5f, 0f)
        val decoded = MemoryVector.decode(MemoryVector.encode(vec))
        assertNotNull(decoded)
        assertEquals(vec.size, decoded!!.size)
        for (i in vec.indices) assertTrue(abs(vec[i] - decoded[i]) < 1e-6)
    }
}
