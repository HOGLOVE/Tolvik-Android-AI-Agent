package com.mobileagent.model

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 任务级模型覆盖（[AppSettings.roleModelFor]）。
 *
 * 背景：模型角色槽位原来只有「快速」（quickModel）与「压缩」（compressModel）两档，
 * 标题生成、记忆整理、摘要、计划复用同一对槽位；用户想给摘要单独配便宜模型时只能整档改。
 * 1.23.85 起加一层按任务名的覆盖表 [AppSettings.taskModelOverrides]，查询入口收敛到
 * [roleModelFor]，调用方不再自己拼 `ifBlank { }`。
 *
 * 三个必须钉住的语义（都是「静默出错」型，写错不崩、只是悄悄打错模型）：
 * 1. 覆盖表为空时**必须**回落到原来的两档槽位，且 title/memory 与 summary/plan 的来源不同；
 * 2. 空串是合法返回值，含义是「沿用当前对话模型」（见 [withRoleModel] 的空串短路），
 *    所以未知任务不能随便回落到 quickModel，否则会意外多打一次用户没指定的模型；
 * 3. 覆盖值只写了空白（`"  "`）等于没配：UI 清空输入框常常留下空格，
 *    若当成有效值会得到一个空模型名，请求直接 400。
 *
 * 这里只断言 [roleModelFor] 返回的**原始引用串**（如 `"kimi@kimi-k2"`），不解析成
 * [ModelRef]：解析与换槽由 [withRoleModel] 负责，另有 [ModelRefTest] 覆盖。
 */
class TaskModelOverrideTest {

    /** 两档槽位都配了跨供应商引用的基线设置。 */
    private fun settings(
        quickModel: String = "kimi@kimi-k2",
        compressModel: String = "deepseek@deepseek-chat",
        overrides: Map<String, String> = emptyMap()
    ) = AppSettings(
        quickModel = quickModel,
        compressModel = compressModel,
        taskModelOverrides = overrides
    )

    // ------------------------------------------------ ① 空覆盖表：回落原两档槽位

    @Test
    fun `空覆盖时标题与记忆走快速模型槽`() {
        val s = settings()
        assertEquals("kimi@kimi-k2", s.roleModelFor(ModelTask.TITLE))
        assertEquals("kimi@kimi-k2", s.roleModelFor(ModelTask.MEMORY))
    }

    @Test
    fun `空覆盖时摘要与计划走压缩模型槽`() {
        val s = settings()
        assertEquals("deepseek@deepseek-chat", s.roleModelFor(ModelTask.SUMMARY))
        assertEquals("deepseek@deepseek-chat", s.roleModelFor(ModelTask.PLAN))
    }

    @Test
    fun `两个槽位都为空时四个任务都返回空串`() {
        val s = settings(quickModel = "", compressModel = "")
        // 空串是「沿用对话模型」的合法表达，不能被悄悄替换成某个具体模型
        assertEquals("", s.roleModelFor(ModelTask.TITLE))
        assertEquals("", s.roleModelFor(ModelTask.MEMORY))
        assertEquals("", s.roleModelFor(ModelTask.SUMMARY))
        assertEquals("", s.roleModelFor(ModelTask.PLAN))
    }

    // ------------------------------------------------ ②③ 单键覆盖只影响自己

    @Test
    fun `只覆盖标题时记忆仍走快速模型槽`() {
        val s = settings(overrides = mapOf("title" to "x@y"))
        assertEquals("x@y", s.roleModelFor(ModelTask.TITLE))
        assertEquals("kimi@kimi-k2", s.roleModelFor(ModelTask.MEMORY))
    }

    @Test
    fun `只覆盖摘要时计划仍走压缩模型槽`() {
        val s = settings(overrides = mapOf("summary" to "x@y"))
        assertEquals("x@y", s.roleModelFor(ModelTask.SUMMARY))
        assertEquals("deepseek@deepseek-chat", s.roleModelFor(ModelTask.PLAN))
    }

    @Test
    fun `四个任务可同时覆盖且互不串槽`() {
        val s = settings(
            overrides = mapOf(
                "title" to "a@t",
                "memory" to "b@m",
                "summary" to "c@s",
                "plan" to "d@p"
            )
        )
        assertEquals("a@t", s.roleModelFor(ModelTask.TITLE))
        assertEquals("b@m", s.roleModelFor(ModelTask.MEMORY))
        assertEquals("c@s", s.roleModelFor(ModelTask.SUMMARY))
        assertEquals("d@p", s.roleModelFor(ModelTask.PLAN))
    }

    // ------------------------------------------------ ④ 未知任务名

    @Test
    fun `未知任务没有覆盖时返回空串而不落到任何槽位`() {
        val s = settings()
        // 回落到 quickModel 会让插件/新任务悄悄消耗用户没选的模型，故只允许空串
        assertEquals("", s.roleModelFor("unknown"))
    }

    @Test
    fun `未知任务有覆盖时返回覆盖值`() {
        val s = settings(overrides = mapOf("unknown" to "x@y"))
        assertEquals("x@y", s.roleModelFor("unknown"))
    }

    // ------------------------------------------------ ⑤ 空白覆盖值等于未覆盖

    @Test
    fun `覆盖值为纯空白时视为未覆盖并回退默认槽`() {
        val s = settings(
            overrides = mapOf(
                "title" to "  ",
                "memory" to "\t\n",
                "summary" to " ",
                "plan" to ""
            )
        )
        assertEquals("kimi@kimi-k2", s.roleModelFor(ModelTask.TITLE))
        assertEquals("kimi@kimi-k2", s.roleModelFor(ModelTask.MEMORY))
        assertEquals("deepseek@deepseek-chat", s.roleModelFor(ModelTask.SUMMARY))
        assertEquals("deepseek@deepseek-chat", s.roleModelFor(ModelTask.PLAN))
    }

    // ------------------------------------------------ 常量与键名契约

    @Test
    fun `任务常量取值为约定键名`() {
        // 覆盖表按字符串键存盘（SettingsStore 落 prefs），常量值一旦漂移，
        // 老配置就读不出来了，所以把键名本身也钉在测试里。
        assertEquals("title", ModelTask.TITLE)
        assertEquals("memory", ModelTask.MEMORY)
        assertEquals("summary", ModelTask.SUMMARY)
        assertEquals("plan", ModelTask.PLAN)
    }
}