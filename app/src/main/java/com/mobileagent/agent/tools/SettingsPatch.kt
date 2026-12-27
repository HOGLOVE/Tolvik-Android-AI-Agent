package com.mobileagent.agent.tools

import com.mobileagent.model.StoredProviderConfig
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * [SettingsTool] 的纯函数辅助层（无 Android Context / DataStore 依赖，便于纯 JVM 单测）：
 * - 按关键词/分组过滤注册表键；
 * - JSON 对象键级增量合并与删除；
 * - JSON 数组增量 add / remove / upsert；
 * - 供应商非密钥字段白名单校验与原地补丁（绝不触碰 apiKey 密文与明文白名单）。
 */
internal object SettingsPatch {

    private val json = Json { encodeDefaults = true }

    /** JSON 对象类键集合（支持 action=patch + patch={...}）。 */
    val objectJsonKeys: Set<String> = setOf(
        "sidecar_enabled",
        "sidecar_prompts",
        "task_model_overrides",
        "chat_param_bindings",
        "model_capability_overrides",
        "memory_triggers",
        "custom_theme_palette"
    )

    /** JSON 数组类键集合（支持 action=patch + op=add|remove|upsert + value=...）。 */
    val arrayJsonKeys: Set<String> = setOf(
        "favorite_models",
        "quick_prompts",
        "sub_agent_roles",
        "sub_agent_tools",
        "recall_presets",
        "chat_param_presets",
        "memory_category_order"
    )

    /** 允许通过 `patch` 增量修改时直接走 AUTO 的键（增量增删改不会整体覆盖旧数据，且支持 undo）。 */
    val autoPatchKeys: Set<String> = setOf(
        "quick_prompts",
        "recall_presets",
        "memory_triggers",
        "chat_param_presets",
        "sidecar_prompts",
        "model_capability_overrides"
    )

    /**
     * 即使全局工具权限已设为 ALLOW，仍需弹确认卡片的设置键（涉及外部数据流向、脚本执行、
     * 宿主机存储挂载或扩大子代理工具面）。其余 CONFIRM 级偏好/结构项在 ALLOW 下可直写（配合 undo）。
     */
    val strictConfirmKeys: Set<String> = setOf(
        "base_url",
        "api_path",
        "extra_headers",
        "browser_eval_enabled",
        "mount_sdcard",
        "sub_agent_enabled",
        "sub_agent_tools"
    )

    /**
     * 即使全局工具权限已设为 ALLOW，`update_provider` 若改动以下网络/鉴权路由字段仍需确认。
     */
    val strictProviderConfirmFields: Set<String> = setOf(
        "base_url",
        "api_path",
        "extra_headers",
        "image_base_url",
        "image_api_path",
        "video_base_url",
        "video_api_path",
        "video_result_path"
    )

    /** 供应商非密钥字段白名单（update_provider 只允许改这些字段）。 */
    val allowedProviderFields: Set<String> = setOf(
        "display_name",
        "model",
        "enabled",
        "base_url",
        "api_path",
        "extra_headers",
        "replay_reasoning",
        "image_base_url",
        "image_api_path",
        "video_base_url",
        "video_api_path",
        "video_result_path",
        "models",
        "add_models",
        "remove_models"
    )

    /** 复杂 JSON 设置项的合法示例模板：解析/patch 失败时附给模型，便于一轮自纠。 */
    fun schemaExampleFor(key: String): String? = when (key) {
        "quick_prompts" -> """[{"title":"翻译","body":"请将以下内容翻译为英文"}]"""
        "recall_presets" -> """[{"id":"preset_1","name":"写作","categoryOrder":[],"triggers":{},"topK":8,"perCategoryQuota":3,"budgetChars":1500}]"""
        "chat_param_presets" -> """[{"id":"p1","name":"严谨","temperature":0.2,"thinkingLevel":"MEDIUM"}]"""
        "sub_agent_roles" -> """[{"name":"reviewer","description":"代码审查","systemPrompt":"你负责审查代码风险","model":"","tools":[]}]"""
        "memory_triggers" -> """{"preference":["喜欢","习惯","偏好"]}"""
        "sidecar_enabled" -> """{"title":true,"memory":true,"summary":true,"plan":true}"""
        "sidecar_prompts" -> """{"title":"用不超过10个字概括对话主题"}"""
        "model_capability_overrides" -> """{"gpt-4o-mini":{"context_window":128000,"supports_vision":true}}"""
        "task_model_overrides" -> """{"title":"provider@model","memory":"provider@model"}"""
        "chat_param_bindings" -> """{"-1":"p1"}"""
        else -> null
    }

    /** 严禁通过 update_provider 修改的凭证/权限字段。 */
    val forbiddenProviderFields: Set<String> = setOf(
        "api_key",
        "apikey",
        "allow_cleartext_hosts",
        "allowcleartexthosts",
        "provider_id",
        "providerid"
    )

    sealed class Outcome<out T> {
        data class Ok<T>(val value: T) : Outcome<T>()
        data class Err(val message: String) : Outcome<Nothing>()
    }

    /** 按关键词与分组过滤注册表键（不传则返回全量）。 */
    fun filterSpecs(
        specs: List<SettingsKeys.Spec>,
        query: String = "",
        group: String = ""
    ): List<SettingsKeys.Spec> {
        val q = query.trim()
        val g = group.trim()
        return specs.filter { spec ->
            val groupMatch = g.isEmpty() || spec.group.contains(g, ignoreCase = true)
            val queryMatch = q.isEmpty() ||
                spec.key.contains(q, ignoreCase = true) ||
                spec.group.contains(q, ignoreCase = true) ||
                spec.description.contains(q, ignoreCase = true)
            groupMatch && queryMatch
        }
    }

    /** 解析 `get` 的多键参数：兼容逗号分隔字符串与 JSON 字符串数组。 */
    fun parseRequestedKeys(singleKey: String, keysArg: String): List<String> {
        val out = LinkedHashSet<String>()
        singleKey.trim().takeIf { it.isNotEmpty() }?.let { out += it }
        val trimmed = keysArg.trim()
        if (trimmed.isNotEmpty()) {
            if (trimmed.startsWith("[")) {
                val arr = runCatching { Json.parseToJsonElement(trimmed) as? JsonArray }.getOrNull()
                arr?.forEach { el ->
                    (el as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { out += it }
                }
            } else {
                trimmed.split(',', '，', '\n').forEach { part ->
                    part.trim().takeIf { it.isNotEmpty() }?.let { out += it }
                }
            }
        }
        return out.toList()
    }

    /**
     * 对 JSON 对象类设置做键级合并：
     * - 给出非 null 值：覆盖/新增该键；
     * - 给出 null：删除该键；
     * - 未提及的键原样保留。
     */
    fun applyJsonObjectPatch(currentRaw: String, patchRaw: String): Outcome<String> {
        val baseObj: JsonObject = if (currentRaw.isBlank()) {
            JsonObject(emptyMap())
        } else {
            val parsed = runCatching { Json.parseToJsonElement(currentRaw) }.getOrElse {
                return Outcome.Err("当前值不是有效的 JSON 对象，无法增量合并")
            }
            parsed as? JsonObject ?: return Outcome.Err("当前值不是 JSON 对象")
        }

        val patchEl = runCatching { Json.parseToJsonElement(patchRaw.trim()) }.getOrElse {
            return Outcome.Err("patch 不是有效的 JSON：${it.message?.take(80) ?: "解析失败"}")
        }
        val patchObj = patchEl as? JsonObject
            ?: return Outcome.Err("patch 必须是 JSON 对象（如 {\"title\":false}）")
        if (patchObj.isEmpty()) return Outcome.Err("patch 不能为空对象")

        val merged = LinkedHashMap<String, JsonElement>(baseObj)
        patchObj.forEach { (k, v) ->
            if (v is JsonNull) {
                merged.remove(k)
            } else {
                merged[k] = v
            }
        }
        return Outcome.Ok(json.encodeToString(JsonObject.serializer(), JsonObject(merged)))
    }

    /**
     * 对 JSON 数组类设置做增量 add / remove / upsert：
     * - 元素为基本字符串（如 favorite_models / sub_agent_tools）：直接按字符串等值匹配；
     * - 元素为对象（如 quick_prompts / sub_agent_roles / recall_presets / chat_param_presets）：
     *   按对象的 id / name / title 字段匹配定位（按优先级 id > name > title）。
     */
    fun applyJsonArrayPatch(currentRaw: String, opRaw: String, valueRaw: String): Outcome<String> {
        val op = opRaw.trim().lowercase()
        if (op !in setOf("add", "remove", "upsert")) {
            return Outcome.Err("数组增量修改的 op 必须为 add / remove / upsert（收到：$opRaw）")
        }
        val baseList: MutableList<JsonElement> = if (currentRaw.isBlank()) {
            mutableListOf()
        } else {
            val parsed = runCatching { Json.parseToJsonElement(currentRaw) }.getOrElse {
                return Outcome.Err("当前值不是有效的 JSON 数组")
            }
            (parsed as? JsonArray)?.toMutableList() ?: return Outcome.Err("当前值不是 JSON 数组")
        }

        val trimmedVal = valueRaw.trim()
        if (trimmedVal.isEmpty()) return Outcome.Err("patch(op=$op) 需要非空的 value")

        val itemEl: JsonElement = if (
            trimmedVal.startsWith("{") || trimmedVal.startsWith("[") || trimmedVal.startsWith("\"")
        ) {
            runCatching { Json.parseToJsonElement(trimmedVal) }.getOrElse { JsonPrimitive(trimmedVal) }
        } else {
            JsonPrimitive(trimmedVal)
        }

        val matchIdx = findArrayMatchIndex(baseList, itemEl)
        when (op) {
            "add" -> {
                if (matchIdx >= 0) {
                    return Outcome.Err("已存在相同条目，如需更新请用 op=upsert")
                }
                baseList.add(itemEl)
            }
            "upsert" -> {
                if (matchIdx >= 0) baseList[matchIdx] = itemEl else baseList.add(itemEl)
            }
            "remove" -> {
                if (matchIdx < 0) return Outcome.Err("未找到要移除的条目")
                baseList.removeAt(matchIdx)
            }
        }
        return Outcome.Ok(json.encodeToString(JsonArray.serializer(), JsonArray(baseList)))
    }

    private fun findArrayMatchIndex(list: List<JsonElement>, target: JsonElement): Int {
        // 1. 完全相等优先
        val exact = list.indexOfFirst { it == target }
        if (exact >= 0) return exact

        // 2. 若目标为字符串，匹配对象元素的 id/name/title（方便 remove 只传标题或 id）
        if (target is JsonPrimitive && target.isString) {
            val needle = target.content
            return list.indexOfFirst { el ->
                val obj = el as? JsonObject ?: return@indexOfFirst false
                identityOf(obj) == needle ||
                    (obj["title"] as? JsonPrimitive)?.contentOrNull == needle ||
                    (obj["name"] as? JsonPrimitive)?.contentOrNull == needle ||
                    (obj["id"] as? JsonPrimitive)?.contentOrNull == needle
            }
        }

        // 3. 若目标为对象，按 id > name > title 匹配
        val targetObj = target as? JsonObject ?: return -1
        val targetId = identityOf(targetObj) ?: return -1
        return list.indexOfFirst { el ->
            val obj = el as? JsonObject ?: return@indexOfFirst false
            identityOf(obj) == targetId
        }
    }

    private fun identityOf(obj: JsonObject): String? =
        (obj["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: (obj["name"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: (obj["title"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    /**
     * 解析并校验 `update_provider` 的补丁字段：
     * - 严格拒绝任何密钥/权限字段；
     * - 未知字段直接报错，不静默忽略。
     */
    fun parseProviderNonSecretPatch(patchRaw: String): Outcome<Map<String, String>> {
        val text = patchRaw.trim()
        if (text.isEmpty()) return Outcome.Err("update_provider 需要非空的 patch（JSON 对象）")
        val el = runCatching { Json.parseToJsonElement(text) }.getOrElse {
            return Outcome.Err("patch 不是有效的 JSON：${it.message?.take(80) ?: "解析失败"}")
        }
        val obj = el as? JsonObject ?: return Outcome.Err("patch 必须是 JSON 对象")
        if (obj.isEmpty()) return Outcome.Err("patch 不能为空对象")

        val out = LinkedHashMap<String, String>()
        for ((rawKey, valueEl) in obj) {
            val key = rawKey.trim().lowercase()
            if (key in forbiddenProviderFields) {
                return Outcome.Err("字段「$rawKey」属于凭证或安全权限项，禁止通过对话修改，请前往「设置 → 模型供应商」手动配置")
            }
            if (key !in allowedProviderFields) {
                return Outcome.Err("不支持的供应商字段「$rawKey」（可改字段：${allowedProviderFields.joinToString(", ")}）")
            }
            when (key) {
                "models", "add_models", "remove_models" -> {
                    val list = parseModelListElement(valueEl)
                        ?: return Outcome.Err("字段「$rawKey」需要字符串数组或逗号分隔的模型名列表")
                    out[key] = json.encodeToString(ListSerializer(String.serializer()), list)
                }
                "enabled", "replay_reasoning" -> {
                    val prim = valueEl as? JsonPrimitive
                        ?: return Outcome.Err("字段「$rawKey」需要布尔值（true/false）")
                    val b = prim.booleanOrNull
                        ?: when (prim.contentOrNull?.trim()?.lowercase()) {
                            "true", "1", "on", "是", "开" -> true
                            "false", "0", "off", "否", "关" -> false
                            else -> null
                        }
                        ?: return Outcome.Err("字段「$rawKey」需要布尔值（true/false）")
                    out[key] = b.toString()
                }
                else -> {
                    val prim = valueEl as? JsonPrimitive
                        ?: return Outcome.Err("字段「$rawKey」的值必须是字符串或布尔值")
                    out[key] = prim.contentOrNull.orEmpty()
                }
            }
        }
        return Outcome.Ok(out)
    }

    /** 读取 [StoredProviderConfig] 指定非密钥字段的当前值（用于预览与撤回快照）。 */
    private fun parseModelListElement(el: JsonElement): List<String>? {
        val raw = when (el) {
            is JsonArray -> el.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            is JsonPrimitive -> el.contentOrNull?.split(',', '，', '\n') ?: return null
            else -> return null
        }
        val out = LinkedHashSet<String>()
        raw.forEach { item ->
            item.trim().takeIf { it.isNotEmpty() }?.let { out += it }
        }
        return out.toList()
    }

    private fun decodeModelList(raw: String): List<String> {
        val t = raw.trim()
        if (t.isEmpty()) return emptyList()
        return runCatching { json.decodeFromString(ListSerializer(String.serializer()), t) }
            .getOrElse { t.split(',', '，', '\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct() }
    }

    fun readProviderField(cfg: StoredProviderConfig, field: String): String = when (field) {
        "display_name" -> cfg.displayName
        "model" -> cfg.model
        "enabled" -> cfg.enabled.toString()
        "base_url" -> cfg.baseUrl
        "api_path" -> cfg.apiPath
        "extra_headers" -> cfg.extraHeaders
        "replay_reasoning" -> cfg.replayReasoning.toString()
        "image_base_url" -> cfg.imageBaseUrl
        "image_api_path" -> cfg.imageApiPath
        "video_base_url" -> cfg.videoBaseUrl
        "video_api_path" -> cfg.videoApiPath
        "video_result_path" -> cfg.videoResultPath
        "models", "add_models", "remove_models" ->
            json.encodeToString(ListSerializer(String.serializer()), cfg.models)
        else -> ""
    }

    /**
     * 把校验通过的非密钥字段原地应用到 [StoredProviderConfig]：
     * **绝不触碰 `apiKey`（密文）与 `allowCleartextHosts`**。
     */
    fun applyNonSecretProviderPatch(
        cfg: StoredProviderConfig,
        patch: Map<String, String>
    ): StoredProviderConfig {
        var next = cfg
        patch.forEach { (k, v) ->
            next = when (k) {
                "display_name" -> next.copy(displayName = v)
                "model" -> next.copy(model = v)
                "enabled" -> next.copy(enabled = v.toBoolean())
                "base_url" -> next.copy(baseUrl = v)
                "api_path" -> next.copy(apiPath = v)
                "extra_headers" -> next.copy(extraHeaders = v)
                "replay_reasoning" -> next.copy(replayReasoning = v.toBoolean())
                "image_base_url" -> next.copy(imageBaseUrl = v)
                "image_api_path" -> next.copy(imageApiPath = v)
                "video_base_url" -> next.copy(videoBaseUrl = v)
                "video_api_path" -> next.copy(videoApiPath = v)
                "video_result_path" -> next.copy(videoResultPath = v)
                "models" -> next.copy(models = decodeModelList(v))
                "add_models" -> {
                    val merged = LinkedHashSet(next.models)
                    merged.addAll(decodeModelList(v))
                    next.copy(models = merged.toList())
                }
                "remove_models" -> {
                    val toRemove = decodeModelList(v).toSet()
                    next.copy(models = next.models.filterNot { it in toRemove })
                }
                else -> next
            }
        }
        return next
    }
}
