package com.mobileagent.agent.tools

import com.mobileagent.agent.RunScope
import com.mobileagent.agent.RunScopeElement
import com.mobileagent.data.db.TaskStateDao
import com.mobileagent.model.TASK_RUNNING
import com.mobileagent.model.TaskStateEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** P2-5（1.21.40）：task 工具 regoal（改目标）action 的行为验收。 */
class TaskToolTest {

    private class FakeTaskStateDao : TaskStateDao {
        val states = mutableListOf<TaskStateEntity>()
        private var nextId = 1L

        override suspend fun activeBySession(sessionId: Long): TaskStateEntity? =
            states.lastOrNull { it.sessionId == sessionId && it.status == TASK_RUNNING }

        override fun observeActiveBySession(sessionId: Long): Flow<TaskStateEntity?> = flowOf(null)

        override suspend fun latestBySession(sessionId: Long): TaskStateEntity? =
            states.lastOrNull { it.sessionId == sessionId }

        override suspend fun byId(id: Long): TaskStateEntity? =
            states.lastOrNull { it.id == id }

        override suspend fun insert(state: TaskStateEntity): Long {
            val id = nextId++
            states.add(state.copy(id = id))
            return id
        }

        override suspend fun update(state: TaskStateEntity) {
            val i = states.indexOfFirst { it.id == state.id }
            if (i >= 0) states[i] = state else states.add(state)
        }

        override suspend fun updateCheckpoint(id: Long, checkpointJson: String, now: Long) {
            val i = states.indexOfFirst { it.id == id }
            if (i >= 0) {
                states[i] = states[i].copy(checkpointJson = checkpointJson, updatedAt = now)
            }
        }

        override suspend fun finishWithCheckpoint(
            id: Long, status: String, checkpointJson: String, now: Long
        ) {
            val i = states.indexOfFirst { it.id == id }
            if (i >= 0) {
                states[i] = states[i].copy(
                    status = status, checkpointJson = checkpointJson, updatedAt = now
                )
            }
        }

        override suspend fun finishAllRunning(sessionId: Long, status: String, now: Long) {
            states.replaceAll {
                if (it.sessionId == sessionId && it.status == TASK_RUNNING) {
                    it.copy(status = status, updatedAt = now)
                } else {
                    it
                }
            }
        }

        override suspend fun interruptFromMessage(
            sessionId: Long, fromMessageId: Long, status: String, now: Long
        ) {
            states.replaceAll {
                if (it.sessionId == sessionId && it.status == TASK_RUNNING &&
                    (it.seedMessageId == null || it.seedMessageId >= fromMessageId)
                ) {
                    it.copy(status = status, updatedAt = now)
                } else {
                    it
                }
            }
        }

        override suspend fun deleteBySessionIds(sessionIds: List<Long>) { sessionIds.forEach { deleteBySession(it) } }
        override suspend fun deleteBySession(sessionId: Long) {
            states.removeAll { it.sessionId == sessionId }
        }

        override suspend fun deleteByPersona(personaId: Long) { }

        override suspend fun deleteOrphans(): Int = 0

        override suspend fun clear() {
            states.clear()
        }
    }

    private fun state(goal: String = "原始目标") = TaskStateEntity(
        sessionId = 1L,
        goal = goal,
        status = TASK_RUNNING,
        createdAt = 1L,
        updatedAt = 1L
    )

    private fun args(vararg pairs: Pair<String, String>): JsonObject = buildJsonObject {
        pairs.forEach { (k, v) -> put(k, v) }
    }

    private fun tool(
        dao: FakeTaskStateDao,
        used: () -> Boolean,
        markUsed: () -> Unit = {}
    ) = TaskTool(dao, { 1L }, used, markUsed)

    @Test
    fun `regoal 改写目标并强制加防漂移前缀`() = runTest {
        val dao = FakeTaskStateDao()
        dao.insert(state())
        var used = false
        val r = tool(dao, { used }, { used = true })
            .invoke(args("action" to "regoal", "content" to "改成先出报告再改代码"))

        assertFalse("regoal 应成功", r.isError)
        assertEquals(
            "（应用户要求修改目标）改成先出报告再改代码",
            dao.states.single().goal
        )
        assertTrue("成功后必须置位限额标记", used)
    }

    @Test
    fun `regoal 每 run 只允许一次`() = runTest {
        val dao = FakeTaskStateDao()
        dao.insert(state())
        var used = false
        val t = tool(dao, { used }, { used = true })

        val first = t.invoke(args("action" to "regoal", "content" to "目标 A"))
        val second = t.invoke(args("action" to "regoal", "content" to "目标 B"))

        assertFalse(first.isError)
        assertTrue("第二次 regoal 必须被拒", second.isError)
        assertEquals("（应用户要求修改目标）目标 A", dao.states.single().goal)
    }

    @Test
    fun `regoal 空内容报错且不改目标`() = runTest {
        val dao = FakeTaskStateDao()
        dao.insert(state())
        val r = tool(dao, { false })
            .invoke(args("action" to "regoal", "content" to "   "))

        assertTrue(r.isError)
        assertEquals("原始目标", dao.states.single().goal)
    }

    @Test
    fun `regoal 已带前缀时不重复叠加`() = runTest {
        val dao = FakeTaskStateDao()
        dao.insert(state())
        val r = tool(dao, { false })
            .invoke(args("action" to "regoal", "content" to "（应用户要求修改目标）新目标正文"))

        assertFalse(r.isError)
        assertEquals("（应用户要求修改目标）新目标正文", dao.states.single().goal)
    }

    @Test
    fun `无进行中任务时 regoal 报错`() = runTest {
        val dao = FakeTaskStateDao()
        val r = tool(dao, { false })
            .invoke(args("action" to "regoal", "content" to "新目标"))

        assertTrue(r.isError)
        assertTrue("不应落库", dao.states.isEmpty())
    }

    @Test
    fun `plan 重规划时用本轮非续跑用户输入刷新陈旧目标`() = runTest {
        val dao = FakeTaskStateDao()
        dao.insert(state(goal = "技能提交干嘛？"))
        val planArgs = buildJsonObject {
            put("action", "plan")
            putJsonArray("steps") {
                add("读取仓库 README")
                add("中文化文档")
            }
        }
        val r = withContext(RunScopeElement(RunScope(sessionId = 1L, currentUserText = "我说的是GitHub仓库"))) {
            tool(dao, { false }).invoke(planArgs)
        }

        assertFalse("plan 应成功", r.isError)
        assertEquals("我说的是GitHub仓库", dao.states.single().goal)
    }

    @Test
    fun `plan 显式传 goal 优先于本轮用户输入`() = runTest {
        val dao = FakeTaskStateDao()
        dao.insert(state(goal = "技能提交干嘛？"))
        val planArgs = buildJsonObject {
            put("action", "plan")
            put("goal", "中文化 GitHub 仓库文档")
            putJsonArray("steps") {
                add("读取 README.md")
            }
        }
        val r = withContext(RunScopeElement(RunScope(sessionId = 1L, currentUserText = "继续"))) {
            tool(dao, { false }).invoke(planArgs)
        }

        assertFalse(r.isError)
        assertEquals("中文化 GitHub 仓库文档", dao.states.single().goal)
    }

    @Test
    fun `plan 在续跑口令下保留原目标不被继续覆盖`() = runTest {
        val dao = FakeTaskStateDao()
        dao.insert(state(goal = "中文化 GitHub 仓库文档"))
        val planArgs = buildJsonObject {
            put("action", "plan")
            putJsonArray("steps") {
                add("修改 README.md")
            }
        }
        val r = withContext(RunScopeElement(RunScope(sessionId = 1L, currentUserText = "继续"))) {
            tool(dao, { false }).invoke(planArgs)
        }

        assertFalse(r.isError)
        assertEquals("中文化 GitHub 仓库文档", dao.states.single().goal)
    }
}
