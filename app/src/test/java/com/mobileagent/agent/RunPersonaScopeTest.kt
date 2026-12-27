package com.mobileagent.agent

import com.mobileagent.data.repo.MemoryRecallConfig
import com.mobileagent.model.AppSettings
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * P1：助手归属随 run 走（personaId 进 RunScope）。
 *
 * 隔离目标：同一助手在两个会话并发跑、或中途切到另一个助手时，工具层（memory / schedule）
 * 写入的归属必须是「run 启动时那个助手」，不能是「此刻全局选中的那个」。
 * 非 run 上下文（插件桥 / 单测直调）必须回退到全局值，保持旧行为不变。
 */
class RunPersonaScopeTest {

    @Test
    fun `run 内助手归属是启动快照，途中切全局不影响`() = runTest {
        var globalActivePersona = 5L
        val scope = RunScope(sessionId = 1L, personaId = 5L)

        val written = withContext(RunScopeElement(scope)) {
            // 模拟用户在本 run 跑着的时候切到另一个助手
            globalActivePersona = 9L
            currentRunPersonaIdOr(globalActivePersona)
        }

        assertEquals("run 内必须仍写启动时的助手", 5L, written)
        assertEquals("全局确实已经切走", 9L, globalActivePersona)
    }

    @Test
    fun `非 run 上下文回退全局助手`() = runTest {
        // 插件桥 / 单测直调：没有 RunScopeElement
        assertNull(currentRunPersonaId())
        assertEquals("回退全局取值", 9L, currentRunPersonaIdOr(9L))
        assertNull("全局 -1（默认助手）视作全局池", currentRunPersonaIdOr(-1L))
        assertNull("全局未知", currentRunPersonaIdOr(null))
    }

    @Test
    fun `run 未携带助手时回退全局（定时任务与插件桥路径）`() = runTest {
        // 定时任务 worker 调 runAgent 时不传 personaId，行为必须与改前一致
        val scope = RunScope(sessionId = 3L, personaId = null)

        val written = withContext(RunScopeElement(scope)) { currentRunPersonaIdOr(9L) }

        assertEquals(9L, written)
        assertNull("RunScope 里存的就是 null，不是 -1", scope.personaId)
    }

    @Test
    fun `run 启动时的合并设置可从作用域读回且是同一实例`() = runTest {
        val merged = AppSettings(model = "kimi-k2", providerId = "moonshot")
        val scope = RunScope(sessionId = 1L, personaId = 5L, settings = merged)

        val seen = withContext(RunScopeElement(scope)) { currentRunScope()?.settings }

        assertSame("必须是 launchDispatch 合并后的那个对象，不能是再读一次的全局值", merged, seen)
        assertEquals("kimi-k2", seen?.model)
    }

    @Test
    fun `globalSettingsAtStart 本包不填且回退入参`() = runTest {
        // P1 只加字段不填（P2 才在构造点赋值），这里断言「没被提前填」
        val scope = RunScope(sessionId = 1L, personaId = 5L)
        val fallback = AppSettings(model = "global-model")

        assertNull(scope.globalSettingsAtStart)
        val got = withContext(RunScopeElement(scope)) { currentRunGlobalSettings(fallback) }
        assertSame("P1 阶段恒回退入参", fallback, got)
    }

    @Test
    fun `无作用域时 currentRunScope 为空`() = runTest {
        assertNull(currentRunScope())
        assertNull(currentRunSessionId())
    }

    @Test
    fun `run 内子代理设置取本轮生效设置，切助手不回读全局`() = runTest {
        // 模拟会话 A 跑着的时候用户切到助手 B：兜底 lambda 若被求值，就会读到 B 的模型
        val runSettings = AppSettings(model = "kimi-k2", providerId = "moonshot")
        val scope = RunScope(sessionId = 1L, personaId = 5L, settings = runSettings)
        var fallbackCalls = 0

        val got = withContext(RunScopeElement(scope)) {
            currentRunSettingsOr {
                fallbackCalls++
                AppSettings(model = "gpt-4o", providerId = "openai")
            }
        }

        assertSame(runSettings, got)
        assertEquals("有 run 快照时不得求值兜底", 0, fallbackCalls)
    }

    @Test
    fun `非 run 上下文求值兜底设置`() = runTest {
        // 插件桥 / 单测直调：没有 RunScopeElement，必须原样用兜底值（旧行为不变）
        val fallback = AppSettings(model = "gpt-4o", providerId = "openai")

        assertSame(fallback, currentRunSettingsOr { fallback })
    }

    @Test
    fun `run 未携带设置时回退兜底（定时任务路径）`() = runTest {
        // 定时任务 worker 构造的 RunScope 不带 settings，取值必须回退，不能拿到 null
        val scope = RunScope(sessionId = 3L, personaId = null)
        val fallback = AppSettings(model = "global-model")

        val got = withContext(RunScopeElement(scope)) { currentRunSettingsOr { fallback } }

        assertSame(fallback, got)
        assertNull("RunScope 里 settings 就是空的，不是另存的全局值", scope.settings)
    }

    @Test
    fun `run 内记忆检索配置取启动快照，中途改配置不影响本轮`() = runTest {
        // 本轮启动时的检索口径：topK=2、字符预算 200
        val runConfig = MemoryRecallConfig(topK = 2, budgetChars = 200)
        val scope = RunScope(sessionId = 1L, personaId = 5L, recallConfig = runConfig)
        var fallbackCalls = 0

        val got = withContext(RunScopeElement(scope)) {
            // 模拟用户在 run 跑着的时候把「记忆条数」改大（实时 prefs 已是 8 条 / 800 字符）
            currentRunRecallConfigOr {
                fallbackCalls++
                MemoryRecallConfig()
            }
        }

        assertSame("run 内必须用启动瞬间的检索配置", runConfig, got)
        assertEquals("有 run 快照时不得求值兜底", 0, fallbackCalls)
        assertEquals(2, got.topK)
        assertEquals(200, got.budgetChars)
        assertEquals(MemoryRecallConfig.DEFAULT_TOP_K, MemoryRecallConfig().topK)
    }

    @Test
    fun `run 存在但未携带检索配置时回退兜底`() = runTest {
        // 子代理/单测这类不注入 provider 的 run：recallConfig 为 null，取用时必须回退
        val scope = RunScope(sessionId = 3L, personaId = null)
        val fallback = MemoryRecallConfig(topK = 3, budgetChars = 400)

        val got = withContext(RunScopeElement(scope)) { currentRunRecallConfigOr { fallback } }

        assertSame(fallback, got)
        assertNull("RunScope 里 recallConfig 就是空的", scope.recallConfig)
    }

    @Test
    fun `非 run 上下文求值兜底检索配置`() = runTest {
        // 插件桥 / 单测直调：没有 RunScopeElement，必须原样用兜底值（旧行为不变）
        val fallback = MemoryRecallConfig(topK = 4, budgetChars = 500)

        assertNull(currentRunScope())
        assertSame(fallback, currentRunRecallConfigOr { fallback })
        assertEquals(4, currentRunRecallConfigOr { fallback }.topK)
    }
}