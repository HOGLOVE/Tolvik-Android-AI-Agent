package com.mobileagent.data.repo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Embedding 模型候选发现（1.23.108）的纯函数测试。
 *
 * 只测「按模型名词族筛选与排序」这一层，不连网：真正「能不能用」永远由一次真实的
 * `/embeddings` 请求决定（见 SettingsViewModel.probeEmbeddingModel），本测试刻意
 * 不替那条链路背书，只保证候选挑得对、不误伤 chat 模型。
 */
class EmbeddingModelDiscoveryTest {

    @Test
    fun `looksLikeEmbedding 命中常见向量模型词族`() {
        assertTrue(EmbeddingModelDiscovery.looksLikeEmbedding("text-embedding-3-small"))
        assertTrue(EmbeddingModelDiscovery.looksLikeEmbedding("text-embedding-ada-002"))
        assertTrue(EmbeddingModelDiscovery.looksLikeEmbedding("nomic-embed-text"))
        assertTrue(EmbeddingModelDiscovery.looksLikeEmbedding("bge-m3"))
        assertTrue(EmbeddingModelDiscovery.looksLikeEmbedding("BAAI/bge-large-zh-v1.5"))
        assertTrue(EmbeddingModelDiscovery.looksLikeEmbedding("gte-Qwen2-7B-instruct"))
        assertTrue(EmbeddingModelDiscovery.looksLikeEmbedding("multilingual-e5-large"))
        assertTrue(EmbeddingModelDiscovery.looksLikeEmbedding("text2vec-large-chinese"))
        assertTrue(EmbeddingModelDiscovery.looksLikeEmbedding("voyage-3"))
    }

    @Test
    fun `looksLikeEmbedding 不误伤纯对话模型`() {
        assertFalse(EmbeddingModelDiscovery.looksLikeEmbedding("gpt-4o"))
        assertFalse(EmbeddingModelDiscovery.looksLikeEmbedding("claude-sonnet-4"))
        assertFalse(EmbeddingModelDiscovery.looksLikeEmbedding("deepseek-chat"))
        assertFalse(EmbeddingModelDiscovery.looksLikeEmbedding("qwen-max"))
        assertFalse(EmbeddingModelDiscovery.looksLikeEmbedding(""))
        assertFalse(EmbeddingModelDiscovery.looksLikeEmbedding("   "))
    }

    /**
     * 回归保护：`instruct` / `chat` 是**歧义**词，不是反证。
     *
     * 曾经的实现把 instruct 当硬排除词，把 `gte-Qwen2-7B-instruct` 这类真实向量模型误杀，
     * 单测当场抓到。这里把两种方向都钉住：带强向量信号的 instruct 模型保留，
     * 纯对话的 instruct/chat 模型仍然排除。
     */
    @Test
    fun `instruct 只在缺少强向量信号时才排除`() {
        // 有强信号 → 是向量模型（instruct 微调过的向量模型很常见）
        assertTrue(EmbeddingModelDiscovery.looksLikeEmbedding("gte-Qwen2-7B-instruct"))
        assertTrue(EmbeddingModelDiscovery.looksLikeEmbedding("e5-mistral-7b-instruct"))
        // 无强信号 → 是对话模型
        assertFalse(EmbeddingModelDiscovery.looksLikeEmbedding("qwen2.5-7b-instruct"))
        assertFalse(EmbeddingModelDiscovery.looksLikeEmbedding("llama-3-instruct"))
        assertFalse(EmbeddingModelDiscovery.looksLikeEmbedding("qwen-plus-chat"))
    }

    /** 硬排除词不受强信号影响：rerank 模型即便带 embed 字样也不是能算向量的模型。 */
    @Test
    fun `硬排除词压过强向量信号`() {
        assertFalse(EmbeddingModelDiscovery.looksLikeEmbedding("bge-reranker-v2-m3"))
        assertFalse(EmbeddingModelDiscovery.looksLikeEmbedding("embedding-audio-v2"))
        assertFalse(EmbeddingModelDiscovery.looksLikeEmbedding("gte-vision-embed"))
    }

    @Test
    fun `looksLikeEmbedding 排除明确非 embedding 的模型族`() {
        // 名字里带 image/audio 等的一律排除，即便同时含弱信号词。
        assertFalse(EmbeddingModelDiscovery.looksLikeEmbedding("dall-e-3-image"))
        assertFalse(EmbeddingModelDiscovery.looksLikeEmbedding("whisper-large-v3"))
        assertFalse(EmbeddingModelDiscovery.looksLikeEmbedding("tts-1"))
        assertFalse(EmbeddingModelDiscovery.looksLikeEmbedding("omni-moderation-latest"))
    }

    @Test
    fun `rankCandidates 只保留像 embedding 的条目`() {
        val ids = listOf(
            "gpt-4o",
            "text-embedding-3-small",
            "deepseek-chat",
            "bge-m3",
            "whisper-1"
        )
        val ranked = EmbeddingModelDiscovery.rankCandidates(ids)
        assertEquals(listOf("bge-m3", "text-embedding-3-small"), ranked)
    }

    @Test
    fun `rankCandidates 强信号排在弱信号之前`() {
        val ids = listOf("some-vector-model", "text-embedding-3-small")
        val ranked = EmbeddingModelDiscovery.rankCandidates(ids)
        // 强信号（embedding）先，弱信号（vector）后。
        assertEquals("text-embedding-3-small", ranked.first())
        assertTrue(ranked.contains("some-vector-model"))
    }

    @Test
    fun `rankCandidates 去重且剔除空白`() {
        val ids = listOf("bge-m3", "bge-m3", "  ", "text-embedding-3-small")
        val ranked = EmbeddingModelDiscovery.rankCandidates(ids)
        assertEquals(2, ranked.size)
        assertEquals(ranked.distinct(), ranked)
        assertFalse(ranked.any { it.isBlank() })
    }

    @Test
    fun `rankCandidates 空输入返回空列表`() {
        assertEquals(emptyList<String>(), EmbeddingModelDiscovery.rankCandidates(emptyList()))
        assertEquals(emptyList<String>(), EmbeddingModelDiscovery.rankCandidates(listOf("", "  ")))
    }

    @Test
    fun `rankCandidates 全是对话模型时返回空列表`() {
        val ids = listOf("gpt-4o", "gpt-4o-mini", "claude-sonnet-4", "qwen-max")
        assertEquals(emptyList<String>(), EmbeddingModelDiscovery.rankCandidates(ids))
    }

    @Test
    fun `rankCandidates 对真实 OpenAI 风格列表给出可点候选`() {
        val ids = listOf(
            "gpt-4o", "gpt-4o-mini", "gpt-4-turbo", "dall-e-3", "whisper-1", "tts-1",
            "text-embedding-3-large", "text-embedding-3-small", "text-embedding-ada-002",
            "omni-moderation-latest"
        )
        val ranked = EmbeddingModelDiscovery.rankCandidates(ids)
        assertEquals(3, ranked.size)
        assertTrue(ranked.all { it.startsWith("text-embedding-") })
    }
}
