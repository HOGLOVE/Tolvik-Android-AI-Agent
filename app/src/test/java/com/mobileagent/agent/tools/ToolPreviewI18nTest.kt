package com.mobileagent.agent.tools

import com.mobileagent.data.workspace.Workspace
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * 工具确认卡 preview 文案的 i18n 守卫（1.24.1）。
 *
 * 背景：`SettingsTool` / `AssistantTool` / `ScheduleTool` / `WorkspaceTool` / `DeleteFileTool`
 * 的确认卡预览原先硬编码中文，英文界面下仍是中文。改造方式是把文案抽到 [PreviewStrings]
 * 接口——**接口默认实现保留原中文**（纯 JVM 单测无 Robolectric、插件桥也没有 Context），
 * 应用内由 `AgentModule` 注入 [AndroidPreviewStrings] 走 `strings_uxbatch.xml` 的
 * `tool_preview_*` 资源。
 *
 * 本文件守住三件事：
 * 1. 中英两份资源都齐了这 13 条键，占位符类型一致（`%1$s` / `%2$d` 错位会在运行时炸）；
 * 2. [DefaultPreviewStrings] 的输出与改造前的中文逐字一致（无 Context 场景行为不变）；
 * 3. `AgentModule` 真的把 [AndroidPreviewStrings] 传给了那五个工具（装配漏传会静默退回中文）。
 */
class ToolPreviewI18nTest {

    /** 单测工作目录可能是 `app/`（gradle 默认）或仓库根，两处都试。 */
    private fun resFile(relative: String): File {
        val candidates = listOf(File("src/main/res/$relative"), File("app/src/main/res/$relative"))
        val found = candidates.firstOrNull { it.isFile }
        assertTrue("找不到资源文件: ${candidates.map { it.absolutePath }}", found != null)
        return found!!
    }

    /** 读 `app/src/main/java/...` 下的源码（gradle 默认工作目录是 `app/`，仓库根运行也要成立）。 */
    private fun sourceFile(relative: String): File {
        val candidates = listOf(File("src/main/java/$relative"), File("app/src/main/java/$relative"))
        val found = candidates.firstOrNull { it.isFile }
        assertTrue("找不到源文件: ${candidates.map { it.absolutePath }}", found != null)
        return found!!
    }

    private fun strings(fileName: String): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(resFile(fileName))
        val nodes = doc.getElementsByTagName("string")
        val out = linkedMapOf<String, String>()
        for (i in 0 until nodes.length) {
            val e = nodes.item(i) as Element
            out[e.getAttribute("name")] = e.textContent
        }
        return out
    }

    private fun placeholders(text: String): List<String> =
        Regex("%(\\d+)\\$([sd])").findAll(text).map { it.value }.toList()

    private val zh: Map<String, String> by lazy { strings("values/strings_uxbatch.xml") }
    private val en: Map<String, String> by lazy { strings("values-en/strings_uxbatch.xml") }

    private val expectedKeys = listOf(
        "tool_preview_settings_header",
        "tool_preview_settings_empty",
        "tool_preview_settings_line",
        "tool_preview_settings_line_impact",
        "tool_preview_assistant_not_found",
        "tool_preview_assistant_confirm",
        "tool_preview_schedule_not_found",
        "tool_preview_schedule_confirm",
        "tool_preview_workspace_not_found",
        "tool_preview_workspace_confirm",
        "tool_preview_workspace_orphan_not_found",
        "tool_preview_workspace_orphan_confirm",
        "tool_preview_directory_confirm"
    )

    // ---------------------------------------------------------------- 资源

    @Test
    fun `中英资源都包含全部 tool_preview 键`() {
        expectedKeys.forEach { key ->
            assertTrue("values/strings_uxbatch.xml 缺 $key", zh.containsKey(key))
            assertTrue("values-en/strings_uxbatch.xml 缺 $key", en.containsKey(key))
        }
        // 双向：多出来的 tool_preview_* 键也必须在两份里成对出现，防止只加一边
        val zhPreview = zh.keys.filter { it.startsWith("tool_preview_") }.toSet()
        val enPreview = en.keys.filter { it.startsWith("tool_preview_") }.toSet()
        assertEquals("中英 tool_preview_* 键集应一致", zhPreview, enPreview)
    }

    @Test
    fun `中英资源占位符一致`() {
        expectedKeys.forEach { key ->
            assertEquals("$key 的占位符在中英里不一致", placeholders(zh.getValue(key)), placeholders(en.getValue(key)))
        }
    }

    @Test
    fun `英文资源不含中文字符`() {
        expectedKeys.forEach { key ->
            val text = en.getValue(key)
            assertTrue("$key 英文资源残留中文: $text", text.none { it.code in 0x4E00..0x9FFF })
        }
    }

    // ---------------------------------------------------------------- 默认中文兜底

    @Test
    fun `默认实现与改造前的中文逐字一致`() {
        val s: PreviewStrings = DefaultPreviewStrings
        assertEquals("将修改这些设置（确认后生效）：", s.settingsHeader())
        assertEquals("(空)", s.settingsEmptyValue())
        assertEquals("• base_url：a → b", s.settingsLine("base_url", "a", "b", ""))
        assertEquals("• base_url：a → b（影响说明）", s.settingsLine("base_url", "a", "b", "影响说明"))
        assertEquals("将删除助手（未找到该助手）", s.assistantDeleteNotFound())
        assertEquals(
            "将删除助手「小助手」(id=3)，并连带删除它名下的全部会话。\n此操作不可恢复。",
            s.assistantDeleteConfirm("小助手", 3L)
        )
        assertEquals("将删除任务 id=7（未找到该任务）", s.scheduleDeleteNotFound(7L))
        assertEquals(
            "将删除定时任务「早报」(id=7)，并取消其系统闹钟。\n此操作不可恢复。",
            s.scheduleDeleteConfirm("早报", 7L)
        )
        assertEquals("将删除本地工作区 id=w1（未找到）", s.workspaceDeleteNotFound("w1"))
        assertEquals(
            "将删除本地工作区「默认」，并递归删除其目录内全部文件。\n此操作不可恢复。",
            s.workspaceDeleteConfirm("默认")
        )
        assertEquals("将删除孤儿目录 ws_orphan（未找到）", s.workspacePurgeOrphanNotFound("ws_orphan"))
        assertEquals(
            "将删除孤儿目录「ws_orphan」（不属于任何已注册工作区），并递归删除其中全部文件。\n此操作不可恢复。",
            s.workspacePurgeOrphanConfirm("ws_orphan")
        )
        assertEquals(
            "将递归删除目录「docs」（直接下级：2 个文件、1 个子目录）。\n目录删除无法回滚。",
            s.directoryDeleteConfirm("docs", 2, 1)
        )
    }

    @Test
    fun `describeDirectoryDelete 不传 strings 时保持中文默认`() {
        val entries = listOf(
            Workspace.Entry("docs/a.txt", "a.txt", isDirectory = false, size = 1),
            Workspace.Entry("docs/b.txt", "b.txt", isDirectory = false, size = 1),
            Workspace.Entry("docs/sub", "sub", isDirectory = true, size = 0)
        )
        val text = describeDirectoryDelete("docs", entries)
        assertEquals(
            "将递归删除目录「docs」（直接下级：2 个文件、1 个子目录）。\n目录删除无法回滚。",
            text
        )
    }

    // ---------------------------------------------------------------- 装配守卫

    private fun agentModuleSource(): String = sourceFile("com/mobileagent/AgentModule.kt").readText()

    @Test
    fun `AgentModule 装配五个工具时注入 AndroidPreviewStrings`() {
        val src = agentModuleSource()
        assertTrue("AgentModule 未构造 AndroidPreviewStrings", src.contains("AndroidPreviewStrings(context)"))
        assertTrue("AgentModule 未 import AndroidPreviewStrings", src.contains("import com.mobileagent.agent.tools.AndroidPreviewStrings"))
        listOf(
            // SettingsTool 构造新增可选 localBridge 参数（应用语言 / Linux 容器兼容模式 / 持久化 undo 与配置方案），装配需一并传入
            "SettingsTool(settings, previewStrings, com.mobileagent.agent.tools.AndroidLocalSettingsBridge(context)) { availableReadUrlAdapters().map { it.id } }",
            "AssistantTool(personaRepository(), settings, previewStrings)",
            "ScheduleTool(scheduledTaskRepository(), { cachedSettings().activePersonaId }, previewStrings)",
            // WorkspaceTool 构造新增可选 snapshots 参数（写盘快照/回滚），装配需一并传入
            "WorkspaceTool(workspace, settings, previewStrings, workspaceSnapshots?.invoke())",
            "defaultWorkspaceTools(workspace, snapshot, previewStrings)"
        ).forEach { call ->
            assertTrue("AgentModule 装配缺少注入: $call", src.contains(call))
        }
    }

    @Test
    fun `AndroidPreviewStrings 覆盖接口全部方法`() {
        val src = sourceFile("com/mobileagent/agent/tools/PreviewStrings.kt").readText()
        listOf(
            "tool_preview_settings_header",
            "tool_preview_settings_empty",
            "tool_preview_settings_line",
            "tool_preview_settings_line_impact",
            "tool_preview_assistant_not_found",
            "tool_preview_assistant_confirm",
            "tool_preview_schedule_not_found",
            "tool_preview_schedule_confirm",
            "tool_preview_workspace_not_found",
            "tool_preview_workspace_confirm",
            "tool_preview_workspace_orphan_not_found",
            "tool_preview_workspace_orphan_confirm",
            "tool_preview_directory_confirm"
        ).forEach { key ->
            assertTrue("PreviewStrings.kt 未引用资源键 $key", src.contains("R.string.$key"))
        }
    }
}
