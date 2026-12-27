package com.mobileagent.data.export

import com.mobileagent.agent.InMemoryChatStore
import com.mobileagent.model.MessageEntity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP-3.1 会话导出的分页读取语义回归。
 *
 * 真机走 Room 的 `MessageDao.bySessionPage`，这里用与 SQL 同语义的内存实现验证
 * 「按 (createdAt,id) 正序、游标不重不漏、末页提前结束」，防止导出丢消息或重复。
 */
class ConversationExportPagingTest {

    private fun msg(id: Long, createdAt: Long, sessionId: Long = 1L) = MessageEntity(
        id = id,
        sessionId = sessionId,
        role = "user",
        content = "m$id",
        createdAt = createdAt,
        toolCallsJson = null,
        toolCallId = null,
        name = null,
        model = null,
        status = "done"
    )

    @Test
    fun `paging walks every message exactly once in order`() = runTest {
        val store = InMemoryChatStore()
        // 故意让 createdAt 与 id 顺序不完全一致，确保排序键是 (createdAt,id)
        val seed = listOf(
            msg(5, 100), msg(2, 100), msg(9, 200), msg(1, 50),
            msg(7, 300), msg(3, 100), msg(8, 200), msg(4, 50)
        )
        seed.forEach { store.messageDao.insert(it) }

        val seen = mutableListOf<Long>()
        var afterId = 0L
        val pageSizes = mutableListOf<Int>()
        while (true) {
            val page = store.messageDao.bySessionPage(1L, afterId, 3)
            pageSizes.add(page.size)
            if (page.isEmpty()) break
            page.forEach {
                assertTrue("id ${it.id} duplicated", it.id !in seen)
                seen.add(it.id)
            }
            afterId = page.last().id
            if (page.size < 3) break
        }

        assertEquals(seed.size, seen.size)
        assertEquals(seed.map { it.id }.toSet(), seen.toSet())
        // 排序键 (createdAt,id)：50 组(1,4)、100 组(2,3,5)、200 组(8,9)、300 组(7)
        assertEquals(listOf(1L, 4L, 2L, 3L, 5L, 8L, 9L, 7L), seen)
        assertTrue("last page should be short", pageSizes.last() < 3)
    }

    @Test
    fun `unknown cursor returns empty`() = runTest {
        val store = InMemoryChatStore()
        store.messageDao.insert(msg(1, 10))
        val page = store.messageDao.bySessionPage(1L, afterId = 999L, limit = 10)
        assertTrue(page.isEmpty())
    }

    @Test
    fun `paging isolates sessions`() = runTest {
        val store = InMemoryChatStore()
        store.messageDao.insert(msg(1, 10, sessionId = 1))
        store.messageDao.insert(msg(2, 20, sessionId = 2))
        store.messageDao.insert(msg(3, 30, sessionId = 1))
        val page = store.messageDao.bySessionPage(1L, 0L, 10)
        assertEquals(listOf(1L, 3L), page.map { it.id })
    }
}
