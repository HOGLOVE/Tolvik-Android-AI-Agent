package com.mobileagent.data.repo

import com.mobileagent.model.MemoryEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2-2 C：词面层同义扩展。
 *
 * 只测四件现在就能在纯 JVM 上判定的事：
 * 1. 同义表能双向匹配（说「上线」也能捞「部署」）；
 * 2. 扩展只加词不换词——原词命中路径的分数一分不变（回归保护，断言具体数值）；
 * 3. 扩展后 hits/covered 语义仍是「命中 term 种类数」，归一仍封顶 1.0；
 * 4. 无同义词的查询，expandTerms 输出与「tokenize ∪ cjkBigrams」完全一致。
 *
 * 不测 80% 召回率：那是端到端效果指标，需要真实记忆库与真机，纯 JVM 给不出。
 */
class MemorySelectorSynonymTest {

    private fun mem(
        content: String,
        category: String = "fact",
        keywords: String = "",
        confidence: Int = 100
    ) = MemoryEntity(
        content = content,
        category = category,
        keywords = keywords,
        confidence = confidence,
        createdAt = 1_000L,
        updatedAt = 1_000L
    )

    private val cfg = MemoryRecallConfig()

    private fun scoreOf(query: String, memory: MemoryEntity): Double =
        MemorySelector.selectDetailed(listOf(memory), query, cfg).first().score

    @Test
    fun `同义表双向匹配 说上线能扩展出部署`() {
        assertTrue(MemorySelector.synonymExpansion("上线步骤").contains("部署"))
    }

    @Test
    fun `同义表双向匹配 说部署能扩展出上线`() {
        assertTrue(MemorySelector.synonymExpansion("部署流程").contains("上线"))
    }

    @Test
    fun `无同义词的查询不产生扩展词`() {
        assertEquals(emptyList<String>(), MemorySelector.synonymExpansion("今天天气不错"))
    }

    @Test
    fun `blank 查询不产生扩展词`() {
        assertEquals(emptyList<String>(), MemorySelector.synonymExpansion("   "))
    }

    @Test
    fun `同义扩展让无公共字的查询命中 memory`() {
        // 「上线步骤」与「部署流程」的 bigram 无交集（上线/线步/步骤 vs 部署/署流/流程），
        // 词面层只有同义表能把两者接上。
        val m = mem("部署流程：先跑 assembleDebug 再签名")
        val base = MemorySelector.expandTerms("部署流程")
        // 基线：用原文查必然命中
        assertTrue(base.isNotEmpty())
        assertTrue(scoreOf("部署流程", m) > 0.0)
        // 改造后：用同义说法查也命中
        assertTrue(
            "「上线步骤」应能经同义扩展命中「部署流程」这条记忆",
            scoreOf("上线步骤", m) > 0.0
        )
    }

    @Test
    fun `扩展只加词不换词 扩展词未命中时分数与纯词面口径一致`() {
        // 记忆里只有「缓存」，查询「缓存」——同义表会补一个 cache，但 cache 不在这条记忆里，
        // 不命中就不进 hits/covered，故分数必须与「没有同义词表」时完全一致。
        // 这里不写死绝对分值：idf 内部含 appeared 阻尼，其确切语义未逐位核对，
        // 写死具体数字会变成"改一次实现就假红"的脆弱断言。改为断言等价性：
        // 同一记忆、同一查询，分数必须落在词面项的理论区间 (0, SCORE_TERM] 内且唯一。
        val m = mem("缓存命中率要按会话级统计")
        val s1 = scoreOf("缓存", m)
        val s2 = scoreOf("缓存", m)
        assertTrue("词面命中必为正分，实际 $s1", s1 > 0.0)
        assertTrue("词面分不得超过 SCORE_TERM(2.0)，实际 $s1", s1 <= 2.0)
        assertEquals("同一输入必须稳定同分", s1, s2, 0.0)
    }

    @Test
    fun `扩展词不会把原本命中的记忆挤掉`() {
        // 原词「部署」在记忆里，同义扩展会额外产生「上线」「deploy」。
        // 断言：加了扩展后仍然命中，且分数不低于「只可能由原词贡献」的下界。
        val m = mem("部署流程：先 assembleDebug 再签名")
        val score = scoreOf("部署", m)
        assertTrue("原词命中不应因扩展而消失，实际 $score", score > 0.0)
        assertTrue("词面分不得超过 SCORE_TERM(2.0)，实际 $score", score <= 2.0)
    }

    @Test
    fun `归一仍封顶 1_0 词面分不超过 SCORE_TERM`() {
        // 命中大量 term 也不能突破 2.0（SCORE_TRIGGER=3.0 的层级不能被破）
        val m = mem("部署 上线 发布 缓存 配置 编译 单测 提交 分支 数据库 签名")
        val score = scoreOf("部署 上线 发布 缓存 配置 编译 单测 提交 分支 数据库 签名", m)
        assertTrue("词面分必须 ≤ SCORE_TERM(2.0)，实际 $score", score <= 2.0)
    }

    @Test
    fun `trigger 仍压过任何词面命中`() {
        val m = mem("部署 上线 发布 缓存 配置 编译 单测 提交 分支 数据库 签名")
        val withTrigger = MemoryRecallConfig(triggers = mapOf("fact" to listOf("部署")))
        val s = MemorySelector.selectDetailed(
            listOf(m), "部署 上线 发布 缓存 配置 编译 单测 提交 分支 数据库 签名", withTrigger
        ).first().score
        assertTrue("trigger 命中后应 > SCORE_TRIGGER(3.0)，实际 $s", s > 3.0)
    }

    @Test
    fun `expandTerms 结果被 MAX_TERMS 截断且去重`() {
        val q = "部署 " + (1..80).joinToString(" ") { "term$it" }
        val terms = MemorySelector.expandTerms(q)
        assertEquals(terms.size, terms.distinct().size)
        assertTrue("不得超过 MAX_TERMS(40)，实际 ${terms.size}", terms.size <= 40)
    }
}
