package com.mobileagent.data.repo

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [EmbeddingProbe] 的编排逻辑测试。
 *
 * 这一段逻辑此前内联在 SettingsViewModel 里，直接依赖 locator 与 R.string，
 * **一条都测不到**——而「候选失败还继不继续」「/models 挂了算不算致命」
 * 「返回空向量算不算通过」正是最容易写错、也最容易悄悄回归的地方。
 *
 * 这里全部用假的 listModels/embed，不连网、不碰 Android。
 */
class EmbeddingProbeTest {

    private fun vec(dim: Int) = FloatArray(dim) { 0.1f }

    @Test
    fun `第一个候选就成功时只发一次 embed 请求`() = runTest {
        val tried = mutableListOf<String>()
        val outcome = EmbeddingProbe.run(
            maxTries = 5,
            listModels = { listOf("text-embedding-3-small", "bge-m3") },
            embed = { candidate ->
                tried += candidate
                listOf(vec(1536))
            }
        )
        assertTrue(outcome.verified)
        // 排序规则是「强信号优先、短名优先」，bge-m3(6) 比 text-embedding-3-small(22) 短，
        // 所以 bge-m3 先被试——这正是 rankCandidates 的既定行为。
        assertEquals("bge-m3", outcome.verifiedModel)
        assertEquals(1536, outcome.verifiedDim)
        assertNull(outcome.lastError)
        // 命中即停：后面的候选不该再发请求。
        assertEquals(listOf("bge-m3"), tried)
    }

    @Test
    fun `某个候选抛异常时继续试下一个`() = runTest {
        val tried = mutableListOf<String>()
        val outcome = EmbeddingProbe.run(
            maxTries = 5,
            listModels = { listOf("text-embedding-3-small", "bge-m3") },
            embed = { candidate ->
                tried += candidate
                if (candidate == "bge-m3") error("model not supported")
                listOf(vec(1024))
            }
        )
        assertTrue(outcome.verified)
        assertEquals("text-embedding-3-small", outcome.verifiedModel)
        assertEquals(1024, outcome.verifiedDim)
        // 两个都试过，按 rankCandidates 的顺序（短名优先）。
        assertEquals(listOf("bge-m3", "text-embedding-3-small"), tried)
    }

    @Test
    fun `返回空向量不算通过并继续试`() = runTest {
        val tried = mutableListOf<String>()
        val outcome = EmbeddingProbe.run(
            maxTries = 5,
            listModels = { listOf("text-embedding-3-small", "bge-m3") },
            embed = { candidate ->
                tried += candidate
                if (candidate == "bge-m3") emptyList() else listOf(vec(768))
            }
        )
        assertEquals("text-embedding-3-small", outcome.verifiedModel)
        assertEquals(768, outcome.verifiedDim)
        assertEquals(2, tried.size)
    }

    @Test
    fun `返回空数组的元素也不算通过`() = runTest {
        val outcome = EmbeddingProbe.run(
            maxTries = 5,
            listModels = { listOf("bge-m3") },
            embed = { listOf(FloatArray(0)) }
        )
        assertFalse(outcome.verified)
        assertNull(outcome.verifiedModel)
        assertNull(outcome.verifiedDim)
    }

    @Test
    fun `全部候选失败时保留最后一次错误原因`() = runTest {
        val outcome = EmbeddingProbe.run(
            maxTries = 5,
            listModels = { listOf("text-embedding-3-small", "bge-m3") },
            embed = { candidate -> error("boom-$candidate") }
        )
        assertFalse(outcome.verified)
        assertNull(outcome.verifiedModel)
        // 排序后 bge-m3 先试、text-embedding-3-small 最后试，所以留下的是后者的错误。
        assertEquals("boom-text-embedding-3-small", outcome.lastError)
        assertEquals(2, outcome.candidates.size)
        assertTrue(outcome.modelsAvailable)
    }

    @Test
    fun `listModels 抛异常不致命且标记 modelsAvailable 为 false`() = runTest {
        var embedCalled = false
        val outcome = EmbeddingProbe.run(
            maxTries = 5,
            listModels = { error("404 no such endpoint") },
            embed = { embedCalled = true; listOf(vec(8)) }
        )
        assertFalse(outcome.verified)
        assertFalse(outcome.modelsAvailable)
        assertTrue(outcome.candidates.isEmpty())
        // 没有候选就没有可试的东西，不该乱发 embed 请求。
        assertFalse(embedCalled)
    }

    @Test
    fun `listModels 返回空列表时 modelsAvailable 为 false`() = runTest {
        val outcome = EmbeddingProbe.run(
            maxTries = 5,
            listModels = { emptyList() },
            embed = { listOf(vec(8)) }
        )
        assertFalse(outcome.modelsAvailable)
        assertTrue(outcome.candidates.isEmpty())
        assertFalse(outcome.verified)
    }

    @Test
    fun `模型列表里没有像 embedding 的条目时不发 embed 请求`() = runTest {
        var embedCalled = false
        val outcome = EmbeddingProbe.run(
            maxTries = 5,
            listModels = { listOf("gpt-4o", "claude-sonnet-4", "deepseek-chat") },
            embed = { embedCalled = true; listOf(vec(8)) }
        )
        // 关键区分：拿到了模型列表，但里面没有候选。
        assertTrue(outcome.modelsAvailable)
        assertTrue(outcome.candidates.isEmpty())
        assertFalse(embedCalled)
        assertFalse(outcome.verified)
    }

    @Test
    fun `maxTries 限制实际请求次数`() = runTest {
        val tried = mutableListOf<String>()
        val outcome = EmbeddingProbe.run(
            maxTries = 2,
            listModels = {
                listOf("text-embedding-3-small", "bge-m3", "gte-base", "text2vec-large")
            },
            embed = { candidate -> tried += candidate; error("nope") }
        )
        assertEquals(2, tried.size)
        assertEquals(4, outcome.candidates.size) // 候选仍然完整返回给界面
        assertFalse(outcome.verified)
    }

    @Test
    fun `maxTries 为 0 时一个都不试`() = runTest {
        var embedCalled = false
        val outcome = EmbeddingProbe.run(
            maxTries = 0,
            listModels = { listOf("bge-m3") },
            embed = { embedCalled = true; listOf(vec(8)) }
        )
        assertFalse(embedCalled)
        assertFalse(outcome.verified)
        assertEquals(listOf("bge-m3"), outcome.candidates)
    }

    @Test
    fun `maxTries 为负数不崩溃且不试任何候选`() = runTest {
        var embedCalled = false
        val outcome = EmbeddingProbe.run(
            maxTries = -3,
            listModels = { listOf("bge-m3") },
            embed = { embedCalled = true; listOf(vec(8)) }
        )
        assertFalse(embedCalled)
        assertFalse(outcome.verified)
    }

    /** 取消不能被当成「这个候选不行」吞掉，否则上游已取消、协程还在继续跑。 */
    @Test(expected = CancellationException::class)
    fun `embed 抛 CancellationException 时原样抛出`() = runTest {
        EmbeddingProbe.run(
            maxTries = 5,
            listModels = { listOf("bge-m3") },
            embed = { throw CancellationException("cancelled") }
        )
    }

    @Test(expected = CancellationException::class)
    fun `listModels 抛 CancellationException 时原样抛出`() = runTest {
        EmbeddingProbe.run(
            maxTries = 5,
            listModels = { throw CancellationException("cancelled") },
            embed = { listOf(vec(8)) }
        )
    }

    @Test
    fun `维度取实际返回向量的长度`() = runTest {
        val outcome = EmbeddingProbe.run(
            maxTries = 5,
            listModels = { listOf("bge-m3") },
            embed = { listOf(vec(512)) }
        )
        assertEquals(512, outcome.verifiedDim)
    }
}
