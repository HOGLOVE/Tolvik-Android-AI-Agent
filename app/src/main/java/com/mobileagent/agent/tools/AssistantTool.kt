package com.mobileagent.agent.tools

import kotlinx.serialization.json.JsonPrimitive
import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.stringArg
import com.mobileagent.data.prefs.*
import com.mobileagent.data.repo.PersonaRepository
import com.mobileagent.model.PERSONA_MEMORY_ALL
import com.mobileagent.model.PERSONA_MEMORY_GLOBAL_ONLY
import com.mobileagent.model.PERSONA_MEMORY_OFF
import com.mobileagent.model.PersonaEntity
import com.mobileagent.model.ToolResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** 让 AI 管理助手（人设）：列出、新建、修改、删除、切换当前助手。 */
class AssistantTool(
    private val repository: PersonaRepository,
    private val settingsStore: SettingsStore,
    /** 确认卡文案；默认中文兜底，应用内装配传 [AndroidPreviewStrings]。 */
    private val strings: PreviewStrings = DefaultPreviewStrings
) : AgentTool {

    override val name = "assistant"

    override val description =
        "管理 AI 助手（人设）：list 列出全部助手、create 新建、update 修改、delete 删除、set_active 切换当前助手。" +
            "每个助手拥有自己的一组会话；删除助手会连带删除它名下的全部会话（不可恢复）。" +
            "「默认助手」没有实体（id=-1），用 set_active 传 id=-1 切回"

    override val requiredArgs = listOf("action")

    /** 删除助手会连带删除它名下的全部会话，必须让用户看清对象再放行。 */
    override val confirmPerCall: Boolean get() = true

    override suspend fun needsConfirmation(args: JsonObject): Boolean =
        args.stringArg("action") == "delete"

    override suspend fun preview(args: JsonObject): String? {
        if (args.stringArg("action") != "delete") return null
        val id = (args["id"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.toLongOrNull()
        val nameArg = args.stringArg("name").trim()
        val persona = findPersona(id, nameArg) ?: return strings.assistantDeleteNotFound()
        return strings.assistantDeleteConfirm(persona.name, persona.id)
    }

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("action") {
            put("type", "string")
            put("description", "list / create / update / delete / set_active")
        }
        putJsonObject("name") {
            put("type", "string")
            put(
                "description",
                "create：助手名字；update / delete / set_active：按名字定位（可用 id 代替）；" +
                    "update 同时给了 id 时，该名字作为新名字"
            )
        }
        putJsonObject("prompt") {
            put("type", "string")
            put("description", "create：系统提示词（必填）；update：新的系统提示词")
        }
        putJsonObject("model") {
            put("type", "string")
            put("description", "该助手覆盖使用的模型；留空＝跟随全局对话模型（update 传空可改回跟随全局）")
        }
        putJsonObject("id") {
            put("type", "integer")
            put("description", "update / delete / set_active 的助手 id（list 中可见）；set_active 传 -1 切回默认助手")
        }
        putJsonObject("memory_mode") {
            put("type", "string")
            put("description", "该助手记忆策略：all（全部启用）/ global_only（仅全局）/ off（完全关闭）")
        }
        putJsonObject("auto_memory") {
            put("type", "string")
            put("description", "该助手对话后是否自动提炼新记忆：true / false（仅 all 模式下生效）")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        when (val action = args.stringArg("action", "list")) {
            "list" -> listAll()
            "create" -> create(args)
            "update" -> update(args)
            "delete" -> delete(args)
            "set_active" -> setActive(args)
            else -> ToolResult.error("未知 action: $action")
        }
    }

    private suspend fun listAll(): ToolResult {
        val settings = settingsStore.settings.first()
        val personas = repository.observeAll().first()
        val lines = listOf(
            "[-1] 默认助手${currentMark(settings.activePersonaId == -1L)}" +
                " | 模型: ${settings.model} | ${promptPreview(settings.systemPrompt)}"
        ) + personas.map { persona ->
            val model = persona.model?.takeIf { it.isNotBlank() } ?: "跟随全局"
            val memTag = when {
                persona.normalizedMemoryMode() == PERSONA_MEMORY_OFF -> " | 记忆: 已关闭"
                persona.normalizedMemoryMode() == PERSONA_MEMORY_GLOBAL_ONLY -> " | 记忆: 仅全局"
                !persona.autoMemoryEnabled -> " | 自动提炼: 关"
                else -> ""
            }
            "[${persona.id}] ${persona.name}${currentMark(persona.id == settings.activePersonaId)}" +
                " | 模型: $model$memTag | ${promptPreview(persona.systemPrompt)}"
        }
        return ToolResult.ok(lines.joinToString("\n"))
    }

    private fun currentMark(active: Boolean): String = if (active) "（当前）" else ""

    private fun promptPreview(prompt: String): String {
        val flat = prompt.replace('\n', ' ').trim()
        return if (flat.length > 40) flat.take(40) + "…" else flat
    }

    private suspend fun create(args: JsonObject): ToolResult {
        val name = args.stringArg("name").trim()
        if (name.isEmpty()) return ToolResult.error("create 需要 name")
        val prompt = args.stringArg("prompt")
        if (prompt.isBlank()) return ToolResult.error("create 需要非空的 prompt")
        val model = args.stringArg("model").trim()
        val memoryModeRaw = args.stringArg("memory_mode").trim()
        val parsedMemoryMode = if (memoryModeRaw.isNotEmpty()) {
            parseMemoryModeArg(memoryModeRaw)
                ?: return ToolResult.error("memory_mode 无效：$memoryModeRaw（仅支持 all / global_only / off）")
        } else null
        val autoMemRaw = args.stringArg("auto_memory").trim()
        val parsedAutoMem = if (autoMemRaw.isNotEmpty()) {
            parseBooleanArg(autoMemRaw)
                ?: return ToolResult.error("auto_memory 无效：$autoMemRaw（仅支持 true / false）")
        } else null
        val id = repository.add(name, prompt)
        if (model.isNotEmpty() || parsedMemoryMode != null || parsedAutoMem != null) {
            repository.get(id)?.let {
                repository.update(
                    it.copy(
                        model = model.ifEmpty { it.model },
                        memoryMode = parsedMemoryMode ?: it.memoryMode,
                        autoMemoryEnabled = parsedAutoMem ?: it.autoMemoryEnabled
                    )
                )
            }
        }
        val modelNote = if (model.isNotEmpty()) "，模型: $model" else ""
        val memNote = if (parsedMemoryMode != null) "，记忆策略: $parsedMemoryMode" else ""
        return ToolResult.ok("已创建助手「$name」(id=$id)$modelNote$memNote")
    }

    private suspend fun update(args: JsonObject): ToolResult {
        val id = (args["id"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.toLongOrNull()
        val nameArg = args.stringArg("name").trim()
        if (id == null && nameArg.isEmpty()) return ToolResult.error("update 需要 id 或 name")
        val persona = findPersona(id, nameArg)
            ?: return notFound(id, nameArg)

        val prompt = args.stringArg("prompt")
        val hasModel = args.containsKey("model")
        val modelArg = args.stringArg("model").trim()
        val hasMemoryMode = args.containsKey("memory_mode")
        val memoryModeArg = args.stringArg("memory_mode").trim()
        val parsedMemoryMode = if (hasMemoryMode) {
            parseMemoryModeArg(memoryModeArg)
                ?: return ToolResult.error("memory_mode 无效：$memoryModeArg（仅支持 all / global_only / off）")
        } else null
        val hasAutoMem = args.containsKey("auto_memory")
        val autoMemArg = args.stringArg("auto_memory").trim()
        val parsedAutoMem = if (hasAutoMem) {
            parseBooleanArg(autoMemArg)
                ?: return ToolResult.error("auto_memory 无效：$autoMemArg（仅支持 true / false）")
        } else null

        var updated = persona
        if (id != null && nameArg.isNotEmpty()) updated = updated.copy(name = nameArg)
        if (prompt.isNotEmpty()) updated = updated.copy(systemPrompt = prompt)
        if (hasModel) updated = updated.copy(model = modelArg.ifEmpty { null })
        if (parsedMemoryMode != null) updated = updated.copy(memoryMode = parsedMemoryMode)
        if (parsedAutoMem != null) updated = updated.copy(autoMemoryEnabled = parsedAutoMem)

        if (updated == persona) {
            return ToolResult.error("没有可应用的修改（未提供 name/prompt/model/memory_mode/auto_memory，或值与当前相同）")
        }
        repository.update(updated)
        return ToolResult.ok("已更新助手「${updated.name}」(id=${updated.id})")
    }

    private suspend fun delete(args: JsonObject): ToolResult {
        val id = (args["id"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.toLongOrNull()
        val nameArg = args.stringArg("name").trim()
        if (id == null && nameArg.isEmpty()) return ToolResult.error("delete 需要 id 或 name")
        val persona = findPersona(id, nameArg)
            ?: return notFound(id, nameArg)

        // 与设置页删除同一路径：事务内先删该助手的会话再删助手（1.21.2 会话按助手分组）
        val removedSessions = repository.deleteWithSessions(persona.id)
        val wasActive = settingsStore.settings.first().activePersonaId == persona.id
        if (wasActive) settingsStore.setActivePersonaId(-1L)
        val sessionNote = if (removedSessions > 0) "，同时删除了它的 $removedSessions 个会话" else ""
        val note = if (wasActive) "，当前助手已切回默认助手" else ""
        return ToolResult.ok("已删除助手「${persona.name}」(id=${persona.id})$sessionNote$note")
    }

    private suspend fun setActive(args: JsonObject): ToolResult {
        val id = (args["id"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.toLongOrNull()
        val nameArg = args.stringArg("name").trim()
        if (id == null && nameArg.isEmpty()) {
            return ToolResult.error("set_active 需要 id 或 name")
        }
        if (id == -1L) {
            settingsStore.setActivePersonaId(-1L)
            return ToolResult.ok("已切回默认助手")
        }
        val persona = findPersona(id, nameArg)
        if (persona == null) {
            if (id == null && nameArg == "默认助手") {
                settingsStore.setActivePersonaId(-1L)
                return ToolResult.ok("已切回默认助手")
            }
            return notFound(id, nameArg)
        }
        settingsStore.setActivePersonaId(persona.id)
        return ToolResult.ok("已把当前助手切换为「${persona.name}」(id=${persona.id})")
    }

    private suspend fun findPersona(id: Long?, name: String): PersonaEntity? = when {
        id != null -> repository.get(id)
        name.isNotEmpty() -> repository.observeAll().first().firstOrNull { it.name == name }
        else -> null
    }

    private fun parseMemoryModeArg(raw: String): String? = when (raw.lowercase()) {
        PERSONA_MEMORY_ALL -> PERSONA_MEMORY_ALL
        PERSONA_MEMORY_GLOBAL_ONLY -> PERSONA_MEMORY_GLOBAL_ONLY
        PERSONA_MEMORY_OFF -> PERSONA_MEMORY_OFF
        else -> null
    }

    private fun parseBooleanArg(raw: String): Boolean? = when (raw.lowercase()) {
        "true", "1", "on" -> true
        "false", "0", "off" -> false
        else -> null
    }

        private fun notFound(id: Long?, name: String): ToolResult =
        ToolResult.error(
            if (id != null) {
                "未找到 id=$id 的助手（默认助手没有实体，可用 set_active 传 id=-1 切回）"
            } else {
                "未找到名为「$name」的助手（默认助手没有实体，可用 set_active 传 id=-1 切回）"
            }
        )
}
