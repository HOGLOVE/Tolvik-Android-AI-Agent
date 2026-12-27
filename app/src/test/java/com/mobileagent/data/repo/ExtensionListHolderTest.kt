package com.mobileagent.data.repo

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/**
 * 扩展清单并发写单测（ExtensionListHolder）。
 *
 * 覆盖的缺陷：原实现是「读旧值 → 合并 → 赋值 → store.setXxx」四步裸操作，
 * 并发保存两个 MCP 服务时后写者用过期快照抹掉前者，落盘只剩一条。
 * 另覆盖 refreshServer 的两条语义：慢操作在锁外、期间被删不得复活。
 */
class ExtensionListHolderTest {

    /** 记录每次落盘的清单长度，模拟 ExtensionStore.setXxx。 */
    private class Recorder<T>(private val keyOf: (T) -> String) {
        val persisted: MutableList<List<T>> = Collections.synchronizedList(mutableListOf())
        var persistDelayMs: Long = 0

        suspend fun persist(list: List<T>) {
            if (persistDelayMs > 0) delay(persistDelayMs)
            persisted.add(list.toList())
        }

        fun holder(): ExtensionListHolder<T> = ExtensionListHolder(keyOf) { persist(it) }
    }

    private fun server(id: String, name: String = id) =
        com.mobileagent.model.McpServerConfig(id = id, name = name)

    private fun skill(id: String) = com.mobileagent.model.SkillConfig(id = id, name = id)

    @Test
    fun `upsert keeps insertion order and replaces in place`() {
        val rec = Recorder<com.mobileagent.model.McpServerConfig> { it.id }
        val holder = rec.holder()
        runBlocking {
            holder.upsert(server("a"))
            holder.upsert(server("b"))
            holder.upsert(server("a", name = "a2"))
        }
        val items = holder.snapshot()
        assertEquals(listOf("a", "b"), items.map { it.id })
        assertEquals("a2", items.first().name)
    }

    @Test
    fun `concurrent upserts do not lose entries`() = runBlocking {
        val rec = Recorder<com.mobileagent.model.McpServerConfig> { it.id }
        rec.persistDelayMs = 20 // 放大「读-改-写」竞争窗口
        val holder = rec.holder()

        withContext(Dispatchers.Default) {
            (1..8).map { i ->
                async { holder.upsert(server("s$i")) }
            }.awaitAll()
        }

        assertEquals((1..8).map { "s$it" }.toSet(), holder.snapshot().map { it.id }.toSet())
        assertEquals(8, holder.snapshot().size)
        // 每次落盘都应是已累积的快照，最后一次必然是全集
        assertEquals(8, rec.persisted.last().size)
    }

    @Test
    fun `concurrent upsert and remove stay consistent`() = runBlocking {
        val rec = Recorder<com.mobileagent.model.SkillConfig> { it.id }
        rec.persistDelayMs = 10
        val holder = rec.holder()
        runBlocking { (1..5).forEach { holder.upsert(skill("k$it")) } }

        withContext(Dispatchers.Default) {
            (1..5).map { i ->
                async { holder.remove("k$i") }
            }.awaitAll()
        }

        assertTrue(holder.snapshot().isEmpty())
        assertTrue(rec.persisted.last().isEmpty())
    }

    @Test
    fun `remove returns removed item and null for unknown key`() = runBlocking {
        val rec = Recorder<com.mobileagent.model.McpServerConfig> { it.id }
        val holder = rec.holder()
        holder.upsert(server("a"))
        assertEquals("a", holder.remove("a")?.id)
        assertNull(holder.remove("a"))
    }

    @Test
    fun `replaceIfPresent runs transform outside the lock`() = runBlocking {
        val rec = Recorder<com.mobileagent.model.McpServerConfig> { it.id }
        val holder = rec.holder()
        runBlocking { holder.upsert(server("slow")) }

        var otherWriteDone = false
        withContext(Dispatchers.Default) {
            val refresh = launch {
                // transform 里的 delay 模拟 listTools() 的慢网络
                holder.replaceIfPresent("slow") {
                    delay(200)
                    it.copy(name = "refreshed")
                }
            }
            // 若 transform 持锁，这个 upsert 会被捂住 200ms 以上
            delay(50)
            launch { holder.upsert(server("other")); otherWriteDone = true }
            refresh.join()
            yield()
        }

        assertTrue("transform 期间其它写操作不应被锁住", otherWriteDone)
        val ids = holder.snapshot().map { it.id }.toSet()
        assertEquals(setOf("slow", "other"), ids)
        assertEquals("refreshed", holder.snapshot().first { it.id == "slow" }.name)
    }

    @Test
    fun `replaceIfPresent does not resurrect an item deleted meanwhile`() = runBlocking {
        val rec = Recorder<com.mobileagent.model.McpServerConfig> { it.id }
        val holder = rec.holder()
        runBlocking { holder.upsert(server("gone")) }

        val result = holder.replaceIfPresent("gone") {
            // 模拟网络期间用户点了删除
            holder.remove("gone")
            it.copy(name = "late")
        }

        assertNull(result)
        assertTrue(holder.snapshot().isEmpty())
        assertTrue("被删后不得再落盘复活", rec.persisted.last().isEmpty())
    }

    @Test
    fun `replaceIfPresent returns null for missing key without calling transform`() = runBlocking {
        val rec = Recorder<com.mobileagent.model.McpServerConfig> { it.id }
        val holder = rec.holder()
        var called = false
        val result = holder.replaceIfPresent("nope") { called = true; it }
        assertNull(result)
        assertTrue(!called)
    }

    @Test
    fun `reset overwrites current snapshot`() = runBlocking {
        val rec = Recorder<com.mobileagent.model.SkillConfig> { it.id }
        val holder = rec.holder()
        holder.upsert(skill("old"))
        holder.reset(listOf(skill("disk")))
        assertEquals(listOf("disk"), holder.snapshot().map { it.id })
    }

    @Test
    fun `snapshot is not affected by later mutations`() = runBlocking {
        val rec = Recorder<com.mobileagent.model.SkillConfig> { it.id }
        val holder = rec.holder()
        holder.upsert(skill("a"))
        val snap = holder.snapshot()
        holder.upsert(skill("b"))
        assertEquals(1, snap.size)
        assertEquals(2, holder.snapshot().size)
    }
}
