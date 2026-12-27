package com.mobileagent.agent.tools

import com.mobileagent.data.db.DeviceScriptDao
import com.mobileagent.device.DeviceCapability
import com.mobileagent.device.DeviceChannel
import com.mobileagent.device.DeviceController
import com.mobileagent.device.DeviceRecorder
import com.mobileagent.device.DeviceScriptRunner
import com.mobileagent.device.DeviceStep
import com.mobileagent.device.DeviceSteps
import com.mobileagent.model.DeviceScriptEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceToolTest {

    private class FakeController : DeviceController {
        val calls = mutableListOf<String>()
        override val channel = DeviceChannel.ACCESSIBILITY
        override fun capabilities() = setOf(DeviceCapability.UI_TREE, DeviceCapability.GESTURE)
        override fun isReady() = true
        override suspend fun uiTree(maxNodes: Int): String {
            calls += "ui_tree"
            return "text=\"确定\" bounds=1,2-3,4"
        }

        override suspend fun tap(x: Int, y: Int): Boolean {
            calls += "tap:$x,$y"
            return true
        }

        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean {
            calls += "swipe:$x1,$y1->$x2,$y2@$durationMs"
            return true
        }

        override suspend fun longPress(x: Int, y: Int, durationMs: Int): Boolean {
            calls += "long:$x,$y@$durationMs"
            return true
        }

        override suspend fun inputText(text: String): Boolean {
            calls += "text:$text"
            return true
        }

        override suspend fun pressKey(key: String): Boolean {
            calls += "key:$key"
            return true
        }

        override suspend fun launchApp(packageName: String): Boolean {
            calls += "launch:$packageName"
            return true
        }

        override suspend fun screenshot(): String? {
            calls += "shot"
            return "/tmp/shot.png"
        }
    }

    private class FakeScriptDao : DeviceScriptDao {
        val items = mutableListOf<DeviceScriptEntity>()
        override fun observeAll(): Flow<List<DeviceScriptEntity>> = flowOf(items.toList())
        override suspend fun all(): List<DeviceScriptEntity> = items.toList()
        override suspend fun findByName(name: String): DeviceScriptEntity? = items.firstOrNull { it.name == name }
        override suspend fun insert(script: DeviceScriptEntity): Long {
            items += script
            return items.size.toLong()
        }

        override suspend fun insertAll(deviceScripts: List<DeviceScriptEntity>) {
            deviceScripts.forEach { insert(it) }
        }
        override suspend fun rename(id: Long, name: String) {
            val index = items.indexOfFirst { it.id == id }
            if (index >= 0) items[index] = items[index].copy(name = name)
        }
        override suspend fun delete(id: Long) { items.removeAll { it.id == id } }
        override suspend fun clear() { items.clear() }
    }

    /** tap 抛指定异常，其余委托给 [inner]（用来观察后续步骤是否还被执行）。 */
    private class ThrowingTapController(
        private val error: Throwable,
        private val inner: FakeController = FakeController()
    ) : DeviceController by inner {
        override suspend fun tap(x: Int, y: Int): Boolean = throw error
    }

    @Test
    fun scriptRunnerCountsStepExceptionAsFailure() = runTest {
        val controller = ThrowingTapController(IllegalStateException("boom"))
        val report = DeviceScriptRunner.run(
            controller,
            listOf(DeviceStep("tap", x = 1, y = 2), DeviceStep("key", key = "back"))
        )
        assertEquals(2, report.total)
        assertEquals(1, report.succeeded)
        assertEquals(listOf(1), report.failures)
    }

    @Test
    fun scriptRunnerPropagatesCancellationAndStops() = runTest {
        val inner = FakeController()
        val controller = ThrowingTapController(CancellationException("stop"), inner)
        val thrown = try {
            DeviceScriptRunner.run(
                controller,
                listOf(DeviceStep("tap", x = 1, y = 2), DeviceStep("key", key = "back"))
            )
            null
        } catch (e: CancellationException) {
            e
        }
        assertTrue(thrown != null)
        assertTrue(inner.calls.none { it.startsWith("key:") })
    }

    private fun args(json: String) = Json.parseToJsonElement(json).jsonObject

    private fun tool(
        scripts: DeviceScriptDao = FakeScriptDao(),
        recorder: DeviceRecorder = DeviceRecorder(),
        provider: () -> DeviceController?
    ) = DeviceTool(provider, recorder, scripts)

    @Test
    fun reportsNoChannelWhenUnavailable() = runTest {
        val tool = tool { null }
        val result = tool.invoke(args("""{"action":"ui_tree"}"""))
        assertTrue(result.isError)
        assertTrue(result.text.contains("无障碍"))
    }

    @Test
    fun statusAndUiTree() = runTest {
        val fake = FakeController()
        val tool = tool { fake }

        val status = tool.invoke(args("""{"action":"status"}"""))
        assertTrue(status.text.contains("无障碍"))
        assertTrue(status.text.contains("读屏"))

        val tree = tool.invoke(args("""{"action":"ui_tree"}"""))
        assertTrue(tree.text.contains("确定"))
        assertEquals(listOf("ui_tree"), fake.calls)
    }

    @Test
    fun gestureAndInputDispatchToController() = runTest {
        val fake = FakeController()
        val tool = tool { fake }

        tool.invoke(args("""{"action":"tap","x":10,"y":20}"""))
        tool.invoke(args("""{"action":"swipe","x":1,"y":2,"x2":3,"y2":4}"""))
        tool.invoke(args("""{"action":"input_text","text":"你好"}"""))
        tool.invoke(args("""{"action":"key","key":"back"}"""))

        assertEquals(
            listOf("tap:10,20", "swipe:1,2->3,4@300", "text:你好", "key:back"),
            fake.calls
        )
    }

    @Test
    fun validatesRequiredArguments() = runTest {
        val tool = tool { FakeController() }
        assertTrue(tool.invoke(args("""{"action":"tap","x":1}""")).isError)
        assertTrue(tool.invoke(args("""{"action":"swipe","x":1,"y":2}""")).isError)
        assertTrue(tool.invoke(args("""{"action":"nope"}""")).isError)
    }

    @Test
    fun recordsAndSavesScript() = runTest {
        val fake = FakeController()
        val scripts = FakeScriptDao()
        val tool = tool(scripts = scripts, provider = { fake })

        assertTrue(tool.invoke(args("""{"action":"record_start"}""")).text.contains("开始录制"))
        tool.invoke(args("""{"action":"tap","x":10,"y":20}"""))
        tool.invoke(args("""{"action":"input_text","text":"你好"}"""))

        val saved = tool.invoke(args("""{"action":"record_save","name":"打招呼"}"""))
        assertTrue(saved.text.contains("打招呼"))
        assertEquals(1, scripts.items.size)
        assertEquals(2, DeviceSteps.decode(scripts.items[0].stepsJson).size)

        val list = tool.invoke(args("""{"action":"list_scripts"}"""))
        assertTrue(list.text.contains("打招呼"))
    }

    @Test
    fun replaysSavedScript() = runTest {
        val fake = FakeController()
        val scripts = FakeScriptDao()
        scripts.items += DeviceScriptEntity(
            id = 1,
            name = "登录",
            stepsJson = DeviceSteps.encode(
                listOf(
                    DeviceStep("launch_app", packageName = "com.demo"),
                    DeviceStep("tap", x = 5, y = 6),
                    DeviceStep("key", key = "back")
                )
            ),
            createdAt = 0
        )
        val tool = tool(scripts = scripts, provider = { fake })

        val result = tool.invoke(args("""{"action":"run_script","name":"登录"}"""))
        assertTrue(result.text.contains("成功 3/3"))
        assertEquals(listOf("launch:com.demo", "tap:5,6", "key:back"), fake.calls)

        assertTrue(tool.invoke(args("""{"action":"run_script","name":"缺失"}""")).isError)
    }
}
