package com.mobileagent.agent.tools

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.extension.ExtensionRepository
import com.mobileagent.agent.stringArg
import com.mobileagent.model.SkillConfig
import com.mobileagent.model.SkillOrigin
import com.mobileagent.model.SkillResource
import com.mobileagent.model.ToolResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.UUID

/** 技能管理后端接口：解耦 ExtensionRepository 与纯 JVM 单元测试。 */
interface SkillManagementBackend {
    fun allSkills(): List<SkillConfig>
    suspend fun saveSkillWithResources(skill: SkillConfig): Result<SkillConfig>
    suspend fun setSkillEnabled(skill: SkillConfig, enabled: Boolean)
    suspend fun deleteSkill(id: String)
    suspend fun duplicateSkillAsLocal(id: String): SkillConfig?
}

/** 适配 [ExtensionRepository] 的默认后端。 */
class RepositorySkillManagementBackend(
    private val repository: ExtensionRepository
) : SkillManagementBackend {
    override fun allSkills(): List<SkillConfig> = repository.allSkills()
    override suspend fun saveSkillWithResources(skill: SkillConfig): Result<SkillConfig> =
        repository.saveSkillWithResourcesChecked(skill)
    override suspend fun setSkillEnabled(skill: SkillConfig, enabled: Boolean) =
        repository.saveSkill(skill.copy(enabled = enabled))
    override suspend fun deleteSkill(id: String) = repository.deleteSkill(id)
    override suspend fun duplicateSkillAsLocal(id: String): SkillConfig? =
        repository.duplicateSkillAsLocal(id)
}

/**
 * 技能管理写工具：创建、修改、启停、复制、删除技能（含路径规则与附属脚本文本）。
 *
 * 权限策略与 [AssistantTool] / [ScheduleTool] 一致：
 * - `create` / `update` / `set_enabled` / `duplicate` 遵循用户的全局工具权限配置；
 * - `delete` 为不可逆破坏性操作，逐次确认（`confirmPerCall = true`）；
 * - 对只读来源（内置/插件分发）的修改与删除一律拒绝（PROPOSE），指引复制为本地副本。
 */
class ManageSkillTool(
    private val backend: SkillManagementBackend,
    private val strings: PreviewStrings = DefaultPreviewStrings
) : AgentTool {

    override val name = "manage_skill"
    override val description =
        "管理已安装的技能（Skill）：create 新建本地技能、update 修改名称/描述/正文/paths/附属脚本、" +
            "set_enabled 启用或停用、duplicate 复制为本地副本、delete 删除技能。" +
            "只读来源（内置/插件分发）不可直接修改或删除，请先用 duplicate 复制为本地副本。"

    override val requiredArgs = listOf("action")
    override val confirmPerCall: Boolean get() = true

    override suspend fun needsConfirmation(args: JsonObject): Boolean {
        if (args.stringArg("action") != "delete") return false
        val target = resolveSkill(args) ?: return false
        return !target.isReadOnlyOrigin
    }

    override suspend fun preview(args: JsonObject): String? {
        if (args.stringArg("action") != "delete") return null
        val target = resolveSkill(args)
            ?: return strings.skillDeleteNotFound(args.stringArg("name").ifBlank { args.stringArg("id") })
        return strings.skillDeleteConfirm(target.name, target.resources.size)
    }

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("action") {
            put("type", "string")
            put("description", "create / update / set_enabled / duplicate / delete")
        }
        putJsonObject("id") {
            put("type", "string")
            put("description", "技能 ID（update / set_enabled / duplicate / delete 时可替代 name 定位）")
        }
        putJsonObject("name") {
            put("type", "string")
            put("description", "技能名称（create 必填；update 同时提供 id 时表示重命名后的新名称）")
        }
        putJsonObject("new_name") {
            put("type", "string")
            put("description", "update 时重命名的新名称（可选）")
        }
        putJsonObject("description") {
            put("type", "string")
            put("description", "技能简短描述")
        }
        putJsonObject("content") {
            put("type", "string")
            put("description", "技能正文（Markdown）")
        }
        putJsonObject("paths") {
            put("type", "array")
            put("description", "路径触发规则 glob 数组，例如 [\"src/**/*.kt\"]；传空数组清空")
            putJsonObject("items") { put("type", "string") }
        }
        putJsonObject("resources") {
            put("type", "array")
            put("description", "附属脚本/配置文件列表，每项为 {\"path\":\"check.sh\",\"content\":\"...\"}（全量替换）")
            putJsonObject("items") {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("path") { put("type", "string") }
                    putJsonObject("content") { put("type", "string") }
                }
            }
        }
        putJsonObject("enabled") {
            put("type", "boolean")
            put("description", "set_enabled 时必填：true 启用 / false 停用")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        when (val action = args.stringArg("action")) {
            "create" -> createSkill(args)
            "update" -> updateSkill(args)
            "set_enabled" -> toggleSkill(args)
            "duplicate" -> duplicateSkill(args)
            "delete" -> deleteSkill(args)
            else -> ToolResult.error("未知 action：$action（支持 create / update / set_enabled / duplicate / delete）")
        }
    }

    private suspend fun createSkill(args: JsonObject): ToolResult {
        val name = args.stringArg("name").trim()
        if (name.isEmpty()) return ToolResult.error("create 需要 name")
        val content = args.stringArg("content")
        if (content.isBlank()) return ToolResult.error("create 需要非空 content")
        val description = args.stringArg("description").trim()
        val paths = parsePathsArg(args) ?: emptyList()
        val resources = parseResourcesArg(args).getOrElse {
            return ToolResult.error(it.message ?: "resources 格式非法")
        } ?: emptyList()
        val enabled = (args["enabled"] as? JsonPrimitive)?.booleanOrNull ?: true

        val skill = SkillConfig(
            id = UUID.randomUUID().toString(),
            name = name,
            description = description,
            content = content,
            enabled = enabled,
            resources = resources,
            paths = paths,
            origin = SkillOrigin.LOCAL
        )
        return backend.saveSkillWithResources(skill).fold(
            onSuccess = { saved ->
                val resInfo = if (saved.resources.isEmpty()) "" else "，附带 ${saved.resources.size} 个资源文件"
                ToolResult.ok("已创建本地技能「${saved.name}」(id=${saved.id})$resInfo。")
            },
            onFailure = { ToolResult.error("创建失败：${it.message}") }
        )
    }

    private suspend fun updateSkill(args: JsonObject): ToolResult {
        val existing = resolveSkill(args)
            ?: return ToolResult.error("未找到目标技能（请先用 skill action=list include_disabled=true 查看名称或 ID）")
        if (existing.isReadOnlyOrigin) {
            return ToolResult.error(
                "技能「${existing.name}」为只读来源（${existing.origin.name}），不允许直接修改。" +
                    "请先用 manage_skill action=duplicate 复制为本地副本，或前往「设置 → 扩展 → Skill」操作。"
            )
        }
        val newName = args.stringArg("new_name").trim().ifEmpty {
            if (args.stringArg("id").isNotBlank() && args.stringArg("name").isNotBlank()) {
                args.stringArg("name").trim()
            } else {
                existing.name
            }
        }
        val description = if ("description" in args) args.stringArg("description").trim() else existing.description
        val content = if ("content" in args) {
            args.stringArg("content").also {
                if (it.isBlank()) return ToolResult.error("update 的 content 不能为空")
            }
        } else existing.content
        val paths = parsePathsArg(args) ?: existing.paths
        val resources = parseResourcesArg(args).getOrElse {
            return ToolResult.error(it.message ?: "resources 格式非法")
        } ?: existing.resources

        val updated = existing.copy(
            name = newName,
            description = description,
            content = content,
            paths = paths,
            resources = resources
        )
        return backend.saveSkillWithResources(updated).fold(
            onSuccess = { saved ->
                ToolResult.ok("已更新技能「${saved.name}」（正文 ${saved.content.length} 字符，资源 ${saved.resources.size} 个，路径规则 ${saved.paths.size} 条）。")
            },
            onFailure = { ToolResult.error("更新失败：${it.message}") }
        )
    }

    private suspend fun toggleSkill(args: JsonObject): ToolResult {
        val existing = resolveSkill(args)
            ?: return ToolResult.error("未找到目标技能")
        val enabled = (args["enabled"] as? JsonPrimitive)?.booleanOrNull
            ?: return ToolResult.error("set_enabled 需要布尔参数 enabled")
        backend.setSkillEnabled(existing, enabled)
        return ToolResult.ok("已${if (enabled) "启用" else "停用"}技能「${existing.name}」。")
    }

    private suspend fun duplicateSkill(args: JsonObject): ToolResult {
        val existing = resolveSkill(args)
            ?: return ToolResult.error("未找到目标技能")
        val copy = backend.duplicateSkillAsLocal(existing.id)
            ?: return ToolResult.error("复制技能失败：${existing.name}")
        return ToolResult.ok("已将「${existing.name}」复制为本地副本「${copy.name}」(id=${copy.id})，现在可自由编辑。")
    }

    private suspend fun deleteSkill(args: JsonObject): ToolResult {
        val existing = resolveSkill(args)
            ?: return ToolResult.error("未找到目标技能")
        if (existing.isReadOnlyOrigin) {
            return ToolResult.error(
                "技能「${existing.name}」为只读来源（${existing.origin.name}），不能删除；如需停用请用 action=set_enabled enabled=false。"
            )
        }
        backend.deleteSkill(existing.id)
        return ToolResult.ok("已删除技能「${existing.name}」及其附属资源。")
    }

    private fun resolveSkill(args: JsonObject): SkillConfig? {
        val all = backend.allSkills()
        val id = args.stringArg("id").trim()
        if (id.isNotEmpty()) return all.firstOrNull { it.id == id }
        val name = args.stringArg("name").trim()
        if (name.isNotEmpty()) return all.firstOrNull { it.name == name }
        return null
    }

    private fun parsePathsArg(args: JsonObject): List<String>? {
        val raw = args["paths"] ?: return null
        return when (raw) {
            is JsonArray -> raw.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            is JsonPrimitive -> raw.contentOrNull.orEmpty()
                .split(',', '\n')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            else -> null
        }
    }

    private fun parseResourcesArg(args: JsonObject): Result<List<SkillResource>?> {
        val raw = args["resources"] ?: return Result.success(null)
        if (raw !is JsonArray) {
            return Result.failure(IllegalArgumentException("resources 必须是对象数组 [{\"path\":..., \"content\":...}]"))
        }
        val list = mutableListOf<SkillResource>()
        for (element in raw) {
            val obj = runCatching { element.jsonObject }.getOrNull()
                ?: return Result.failure(IllegalArgumentException("resources 中存在非对象元素"))
            val path = (obj["path"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val content = (obj["content"] as? JsonPrimitive)?.contentOrNull ?: ""
            if (path.isEmpty()) {
                return Result.failure(IllegalArgumentException("resources 条目缺少 path"))
            }
            list += SkillResource(path = path, content = content)
        }
        return Result.success(list)
    }
}
