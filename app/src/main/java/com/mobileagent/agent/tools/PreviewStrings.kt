package com.mobileagent.agent.tools

import android.content.Context
import com.mobileagent.R

/**
 * 工具确认卡预览文案的取词接口。
 *
 * 为什么抽一层：`AgentTool.preview` 是纯逻辑，单测跑在纯 JVM（`testImplementation` 里没有
 * Robolectric），直接 `Context.getString` 会让这些分支无法在 JVM 单测覆盖；工具实例又由
 * `AgentModule` 手工装配，为几条文案把 Context 塞进每个工具的构造并无收益。
 *
 * **接口的默认实现就是中文兜底**：插件桥、单测直调工具时没有 Context，行为与改造前一致。
 * 应用内装配改用 [AndroidPreviewStrings]，随系统语言切换。
 *
 * 注意范围：只抽「确认卡上给人看的预览文案」。工具 `description`、`ToolResult` 正文按
 * `mobile-agent-conventions.md` 的约定保留中文，不进这里。
 */
interface PreviewStrings {

    // ---------------------------------------------------------------- settings

    /** 批量修改设置的抬头。 */
    fun settingsHeader(): String = "将修改这些设置（确认后生效）："

    /** 设置项旧值/新值为空时的占位。 */
    fun settingsEmptyValue(): String = "(空)"

    /** 设置项一行：`• key：old → new`，`impact` 非空时补一个括注。 */
    fun settingsLine(key: String, old: String, new: String, impact: String): String =
        if (impact.isBlank()) "• $key：$old → $new" else "• $key：$old → $new（$impact）"

    /** JSON 增量修改的展示前缀。 */
    fun settingsPatchDelta(delta: String): String = "增量：$delta"

    /** 修改供应商非密钥配置的影响说明。 */
    fun settingsProviderUpdateImpact(): String = "修改供应商非密钥配置（密钥保持不变）"

    /** 删除供应商配置的确认文案。 */
    fun settingsProviderDeleteConfirm(providerId: String): String =
        "将删除供应商配置「$providerId」（含其已保存配置，不可撤回）。请确认当前未使用该供应商。"

    /** 新建自定义供应商（含 base_url）的确认文案。 */
    fun settingsProviderAddConfirm(providerId: String, baseUrl: String): String =
        "将新增自定义供应商「$providerId」，请求地址：$baseUrl（可能影响后续模型请求路由）。"

    /** 切换供应商（含自定义 base_url）的确认文案。 */
    fun settingsProviderSwitchConfirm(fromId: String, toId: String, baseUrl: String): String =
        "将切换当前供应商：$fromId → $toId（请求地址：$baseUrl）。"

    // ---------------------------------------------------------------- assistant

    /** delete 时按 id / name 找不到助手。 */
    fun assistantDeleteNotFound(): String = "将删除助手（未找到该助手）"

    /** delete 助手的确认文案（连带删除其名下会话）。 */
    fun assistantDeleteConfirm(name: String, id: Long): String =
        "将删除助手「$name」(id=$id)，并连带删除它名下的全部会话。\n此操作不可恢复。"

    // ---------------------------------------------------------------- schedule

    /** delete 时按 id 找不到定时任务。 */
    fun scheduleDeleteNotFound(id: Long): String = "将删除任务 id=$id（未找到该任务）"

    /** delete 定时任务的确认文案（附带取消系统闹钟）。 */
    fun scheduleDeleteConfirm(title: String, id: Long): String =
        "将删除定时任务「$title」(id=$id)，并取消其系统闹钟。\n此操作不可恢复。"

    // ---------------------------------------------------------------- workspace

    /** local_delete 时按 id 找不到本地工作区。 */
    fun workspaceDeleteNotFound(id: String): String = "将删除本地工作区 id=$id（未找到）"

    /** local_delete 的确认文案（递归删除工作区目录）。 */
    fun workspaceDeleteConfirm(name: String): String =
        "将删除本地工作区「$name」，并递归删除其目录内全部文件。\n此操作不可恢复。"

    /** local_purge 时按目录名找不到孤儿目录。 */
    fun workspacePurgeOrphanNotFound(dirName: String): String = "将删除孤儿目录 $dirName（未找到）"

    /** local_purge 的确认文案（递归删除孤儿目录）。 */
    fun workspacePurgeOrphanConfirm(dirName: String): String =
        "将删除孤儿目录「$dirName」（不属于任何已注册工作区），并递归删除其中全部文件。\n此操作不可恢复。"

    // ---------------------------------------------------------------- delete_file

    /** delete_file 命中目录时的确认文案（报直接下级计数 + 不可回滚）。 */
    fun directoryDeleteConfirm(path: String, files: Int, dirs: Int): String =
        "将递归删除目录「$path」（直接下级：$files 个文件、$dirs 个子目录）。\n目录删除无法回滚。"

    // ---------------------------------------------------------------- manage_skill

    /** manage_skill delete 找不到目标技能。 */
    fun skillDeleteNotFound(target: String): String = "将删除技能「$target」（未找到该技能）"

    /** manage_skill delete 的确认文案。 */
    fun skillDeleteConfirm(name: String, resourceCount: Int): String =
        if (resourceCount > 0) {
            "将删除技能「$name」及其附带的 $resourceCount 个脚本/资源文件。\n此操作不可恢复。"
        } else {
            "将删除技能「$name」。\n此操作不可恢复。"
        }

    // ---------------------------------------------------------------- plugin

    /** plugin uninstall 找不到目标插件。 */
    fun pluginUninstallNotFound(id: String): String = "将卸载插件「$id」（未找到该插件）"

    /** plugin uninstall 的确认文案。 */
    fun pluginUninstallConfirm(name: String, id: String): String =
        "将卸载插件「$name」($id)，并清除其本地目录、已保存凭证与工具注册。\n此操作不可恢复。"

    /** plugin update_declarative 的确认文案。 */
    fun pluginUpdateDeclarativeConfirm(name: String, id: String, fields: String): String =
        "将修改声明式插件「$name」($id) 的配置（字段：$fields）。\n提示词或 HTTP 工具变更将在下次调用生效。"

    // ---------------------------------------------------------------- mcp_manage

    /** mcp_manage delete 找不到目标服务。 */
    fun mcpDeleteNotFound(target: String): String = "将删除 MCP 服务「$target」（未找到该服务）"

    /** mcp_manage delete 的确认文案。 */
    fun mcpDeleteConfirm(name: String, id: String): String =
        "将删除 MCP 服务「$name」($id) 及其已拉取的工具注册。\n此操作不可恢复。"

    /** mcp_manage create(stdio) 的确认文案。 */
    fun mcpStdioCreateConfirm(name: String, command: String): String =
        "将创建本地命令（stdio）MCP 服务「$name」：\n命令：$command\n刷新或调用时将在本地执行该命令，请确认来源可信。"

    /** mcp_manage update(stdio/url) 的确认文案。 */
    fun mcpUpdateConfirm(name: String, id: String, summary: String): String =
        "将更新 MCP 服务「$name」($id) 的高风险配置：\n$summary"

    // ---------------------------------------------------------------- share_file

    /** share_file 的确认文案。 */
    fun shareFileConfirm(path: String): String =
        "将把文件「$path」分享给其他应用（离开本应用沙箱）。"
}

/** 默认实现：全部走 [PreviewStrings] 的中文默认方法，供无 Context 的场景（单测 / 插件桥）使用。 */
object DefaultPreviewStrings : PreviewStrings

/** 应用内实现：文案取自 `strings_uxbatch.xml` / `strings_ext.xml`，随系统语言切换。 */
class AndroidPreviewStrings(private val context: Context) : PreviewStrings {

    override fun settingsHeader(): String = context.getString(R.string.tool_preview_settings_header)

    override fun settingsEmptyValue(): String = context.getString(R.string.tool_preview_settings_empty)

    override fun settingsLine(key: String, old: String, new: String, impact: String): String =
        if (impact.isBlank()) {
            context.getString(R.string.tool_preview_settings_line, key, old, new)
        } else {
            context.getString(R.string.tool_preview_settings_line_impact, key, old, new, impact)
        }

    override fun settingsPatchDelta(delta: String): String =
        context.getString(R.string.tool_preview_settings_patch_delta, delta)

    override fun settingsProviderUpdateImpact(): String =
        context.getString(R.string.tool_preview_settings_provider_update_impact)

    override fun settingsProviderDeleteConfirm(providerId: String): String =
        context.getString(R.string.tool_preview_settings_provider_delete, providerId)

    override fun settingsProviderAddConfirm(providerId: String, baseUrl: String): String =
        context.getString(R.string.tool_preview_settings_provider_add, providerId, baseUrl)

    override fun settingsProviderSwitchConfirm(fromId: String, toId: String, baseUrl: String): String =
        context.getString(R.string.tool_preview_settings_provider_switch, fromId, toId, baseUrl)

    override fun assistantDeleteNotFound(): String = context.getString(R.string.tool_preview_assistant_not_found)

    override fun assistantDeleteConfirm(name: String, id: Long): String =
        context.getString(R.string.tool_preview_assistant_confirm, name, id)

    override fun scheduleDeleteNotFound(id: Long): String =
        context.getString(R.string.tool_preview_schedule_not_found, id)

    override fun scheduleDeleteConfirm(title: String, id: Long): String =
        context.getString(R.string.tool_preview_schedule_confirm, title, id)

    override fun workspaceDeleteNotFound(id: String): String =
        context.getString(R.string.tool_preview_workspace_not_found, id)

    override fun workspaceDeleteConfirm(name: String): String =
        context.getString(R.string.tool_preview_workspace_confirm, name)

    override fun workspacePurgeOrphanNotFound(dirName: String): String =
        context.getString(R.string.tool_preview_workspace_orphan_not_found, dirName)

    override fun workspacePurgeOrphanConfirm(dirName: String): String =
        context.getString(R.string.tool_preview_workspace_orphan_confirm, dirName)

    override fun directoryDeleteConfirm(path: String, files: Int, dirs: Int): String =
        context.getString(R.string.tool_preview_directory_confirm, path, files, dirs)

    override fun skillDeleteNotFound(target: String): String =
        context.getString(R.string.tool_preview_skill_not_found, target)

    override fun skillDeleteConfirm(name: String, resourceCount: Int): String =
        if (resourceCount > 0) {
            context.getString(R.string.tool_preview_skill_confirm_with_res, name, resourceCount)
        } else {
            context.getString(R.string.tool_preview_skill_confirm, name)
        }

    override fun pluginUninstallNotFound(id: String): String =
        context.getString(R.string.tool_preview_plugin_not_found, id)

    override fun pluginUninstallConfirm(name: String, id: String): String =
        context.getString(R.string.tool_preview_plugin_confirm, name, id)

    override fun pluginUpdateDeclarativeConfirm(name: String, id: String, fields: String): String =
        context.getString(R.string.tool_preview_plugin_update_declarative, name, id, fields)

    override fun mcpDeleteNotFound(target: String): String =
        context.getString(R.string.tool_preview_mcp_not_found, target)

    override fun mcpDeleteConfirm(name: String, id: String): String =
        context.getString(R.string.tool_preview_mcp_confirm, name, id)

    override fun mcpStdioCreateConfirm(name: String, command: String): String =
        context.getString(R.string.tool_preview_mcp_stdio_create, name, command)

    override fun mcpUpdateConfirm(name: String, id: String, summary: String): String =
        context.getString(R.string.tool_preview_mcp_update, name, id, summary)

    override fun shareFileConfirm(path: String): String =
        context.getString(R.string.tool_preview_share_file, path)
}
