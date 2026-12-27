package com.mobileagent

import com.mobileagent.agent.extension.collectPluginToolNamesToClean
import com.mobileagent.agent.tools.TaskTool
import com.mobileagent.browser.BrowserScripts
import com.mobileagent.data.db.TaskStateDao
import com.mobileagent.data.task.STEP_PENDING
import com.mobileagent.data.task.TaskSnapshots
import com.mobileagent.data.task.TaskStateBlock
import com.mobileagent.data.task.TaskStep
import com.mobileagent.model.InstalledPlugin
import com.mobileagent.model.PluginManifest
import com.mobileagent.model.PluginToolSpec
import com.mobileagent.model.TASK_RUNNING
import com.mobileagent.model.TaskStateEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 第 6 轮深度审查回归测试。 */
class AuditRound9RegressionTest {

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

        override suspend fun updateCheckpoint(id: Long, checkpointJson: String, now: Long) = Unit
        override suspend fun finishWithCheckpoint(id: Long, status: String, checkpointJson: String, now: Long) = Unit
        override suspend fun finishAllRunning(sessionId: Long, status: String, now: Long) = Unit
        override suspend fun interruptFromMessage(sessionId: Long, fromMessageId: Long, status: String, now: Long) = Unit
        override suspend fun deleteBySessionIds(sessionIds: List<Long>) { sessionIds.forEach { deleteBySession(it) } }
        override suspend fun deleteBySession(sessionId: Long) {
            states.removeAll { it.sessionId == sessionId }
        }

        override suspend fun deleteByPersona(personaId: Long) = Unit
        override suspend fun deleteOrphans(): Int = 0
        override suspend fun clear() {
            states.clear()
        }
    }

    @Test
    fun `TaskSnapshot continuationGuard matches uppercase English Continue`() {
        assertNotNull(TaskSnapshots.continuationGuard("Continue", hasCarryOver = false))
        assertNotNull(TaskSnapshots.continuationGuard("CONTINUE please", hasCarryOver = false))
        assertNotNull(TaskSnapshots.continuationGuard("Go on", hasCarryOver = false))
    }

    @Test
    fun `TaskStateBlock overflow drops notes and shrinks goal while keeping steps constraints and footer`() {
        val longGoal = "目标详情".repeat(400)
        val stepsJson = TaskStateBlock.encodeSteps(
            listOf(
                TaskStep(id = 1, desc = "检查编译产物", status = STEP_PENDING),
                TaskStep(id = 2, desc = "运行全量单元测试", status = STEP_PENDING)
            )
        )
        val state = TaskStateEntity(
            sessionId = 1L,
            goal = longGoal,
            planJson = stepsJson,
            constraintsJson = """["不得改动核心红线文件"]""",
            notes = "这是一段可丢弃的备注信息".repeat(12),
            status = TASK_RUNNING,
            createdAt = 1L,
            updatedAt = 1L
        )

        val rendered = TaskStateBlock.render(state, taskStillInHistory = false)
        assertTrue(rendered.length <= TaskStateBlock.MAX_CHARS)
        assertFalse(rendered.contains("【备注】"))
        assertTrue(rendered.contains("【任务进度】"))
        assertTrue(rendered.contains("检查编译产物"))
        assertTrue(rendered.contains("【关键约束】"))
        assertTrue(rendered.contains("不得改动核心红线文件"))
        assertTrue(rendered.contains("进度仅通过 task 工具静默更新"))
    }

    @Test
    fun `TaskTool step returns error instead of throwing on non-integer step_id`() = runTest {
        val dao = FakeTaskStateDao()
        dao.insert(
            TaskStateEntity(
                sessionId = 1L,
                goal = "测试任务",
                planJson = TaskStateBlock.encodeSteps(listOf(TaskStep(1, "步骤一", STEP_PENDING))),
                status = TASK_RUNNING,
                createdAt = 1L,
                updatedAt = 1L
            )
        )
        val tool = TaskTool(dao) { 1L }

        val badString = tool.invoke(buildJsonObject {
            put("action", "step")
            put("step_id", "abc")
        })
        assertTrue(badString.isError)

        val badObject = tool.invoke(buildJsonObject {
            put("action", "step")
            putJsonObject("step_id") { put("nested", 1) }
        })
        assertTrue(badObject.isError)
    }

    @Test
    fun `BrowserScripts escapes ref attribute selector cleanly`() {
        val js = BrowserScripts.click("e1\"][data-x=\"1")
        assertTrue(js.contains("""replace(/\\/g, '\\\\').replace(/"/g, '\\"')"""))
    }

    @Test
    fun `collectPluginToolNamesToClean skips tools owned by another plugin sharing prefix`() {
        val pluginA = InstalledPlugin(
            manifest = PluginManifest(
                id = "demo_alpha",
                name = "Alpha",
                version = "1.0.0",
                tools = listOf(PluginToolSpec(name = "fetch", description = "alpha fetch", url = "https://example.com"))
            ),
            dir = "/tmp/demo_alpha"
        )
        val pluginB = InstalledPlugin(
            manifest = PluginManifest(
                id = "demo_beta",
                name = "Beta",
                version = "1.0.0",
                tools = listOf(PluginToolSpec(name = "search", description = "beta search", url = "https://example.com"))
            ),
            dir = "/tmp/demo_beta"
        )

        val enabled = setOf("p_demo_fetch", "p_demo_search")
        val toClean = collectPluginToolNamesToClean(
            plugin = pluginA,
            loadedToolNames = setOf("p_demo_fetch"),
            enabledTools = enabled,
            otherPlugins = listOf(pluginB)
        )
        assertTrue("p_demo_fetch" in toClean)
        assertFalse("p_demo_search" in toClean)
    }
}
