package com.mobileagent.agent.tools

import com.mobileagent.data.db.TodoDao
import com.mobileagent.model.TodoEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TodoToolTest {

    private class FakeTodoDao : TodoDao {
        val items = mutableListOf<TodoEntity>()
        private var nextId = 1L

        override fun observeAll(): Flow<List<TodoEntity>> = flow { emit(items.toList()) }
        override suspend fun all(): List<TodoEntity> = items.toList()
        override suspend fun insert(todo: TodoEntity): Long {
            items += todo.copy(id = nextId++)
            return nextId - 1
        }

        override suspend fun insertAll(todos: List<TodoEntity>) {
            todos.forEach { insert(it) }
        }

        override suspend fun setDone(id: Long, done: Boolean) {
            val index = items.indexOfFirst { it.id == id }
            if (index >= 0) items[index] = items[index].copy(done = done)
        }

        override suspend fun delete(id: Long) {
            items.removeAll { it.id == id }
        }

        override suspend fun clear() {
            items.clear()
        }
    }

    private fun args(vararg pairs: Pair<String, Any>): JsonObject = buildJsonObject {
        pairs.forEach { (key, value) ->
            when (value) {
                is Int -> put(key, value)
                else -> put(key, value.toString())
            }
        }
    }

    @Test
    fun addsAndLists() = runTest {
        val dao = FakeTodoDao()
        val tool = TodoTool(dao)

        val add = tool.invoke(args("action" to "add", "text" to "写文档"))
        assertTrue(!add.isError)

        val list = tool.invoke(args("action" to "list"))
        assertTrue(list.text.contains("写文档"))
        assertTrue(list.text.startsWith("1. [ ]"))
        assertEquals(1, dao.items.size)
    }

    @Test
    fun marksDoneByIndex() = runTest {
        val dao = FakeTodoDao()
        val tool = TodoTool(dao)
        tool.invoke(args("action" to "add", "text" to "first"))
        tool.invoke(args("action" to "add", "text" to "second"))

        val result = tool.invoke(args("action" to "done", "index" to 2))

        assertTrue(!result.isError)
        assertTrue(dao.items[1].done)
    }

    @Test
    fun removesByIndex() = runTest {
        val dao = FakeTodoDao()
        val tool = TodoTool(dao)
        tool.invoke(args("action" to "add", "text" to "a"))
        tool.invoke(args("action" to "add", "text" to "b"))

        tool.invoke(args("action" to "remove", "index" to 1))

        assertEquals(listOf("b"), dao.items.map { it.text })
    }

    @Test
    fun rejectsOutOfRangeIndex() = runTest {
        val dao = FakeTodoDao()
        val tool = TodoTool(dao)

        val result = tool.invoke(args("action" to "done", "index" to 5))

        assertTrue(result.isError)
    }

    @Test
    fun clearsAll() = runTest {
        val dao = FakeTodoDao()
        val tool = TodoTool(dao)
        tool.invoke(args("action" to "add", "text" to "a"))

        val result = tool.invoke(args("action" to "clear"))

        assertTrue(!result.isError)
        assertTrue(dao.items.isEmpty())
        assertEquals("(待办为空)", TodoTool.render(emptyList()))
    }

    @Test
    fun rejectsEmptyText() = runTest {
        val tool = TodoTool(FakeTodoDao())

        assertTrue(tool.invoke(args("action" to "add", "text" to "  ")).isError)
    }
}
