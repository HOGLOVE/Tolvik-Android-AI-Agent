package com.mobileagent.agent.tools

import com.mobileagent.agent.stringArg
import com.mobileagent.data.prefs.SettingsStore
import com.mobileagent.model.ToolResult
import com.mobileagent.model.knownProviderIds
import com.mobileagent.model.parseModelRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

internal data class SettingsBatchItem(val key: String, val value: String)

internal fun JsonElement?.asSettingValueString(): String? = when (this) {
    is JsonPrimitive -> contentOrNull
    is JsonObject, is JsonArray -> toString()
    else -> null
}

/**
 * 批量设置原子写入与失败回滚协作者（从 [SettingsTool] 抽出）。
 */
internal fun parseSettingsBatch(args: JsonObject): List<SettingsBatchItem> {
    val text = args.stringArg("items").trim()
    if (text.isEmpty()) return emptyList()
    val array = runCatching { Json.parseToJsonElement(text).jsonArray }.getOrNull() ?: return emptyList()
    return array.mapNotNull { element ->
        val obj = runCatching { element.jsonObject }.getOrNull() ?: return@mapNotNull null
        val key = (obj["key"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val value = obj["value"]?.asSettingValueString().orEmpty()
        if (key.isEmpty()) null else SettingsBatchItem(key, value)
    }
}

internal class SettingsBatchExecutor(
    private val settingsStore: SettingsStore,
    private val currentValues: suspend () -> Map<String, String>,
    private val applyValue: suspend (String, String) -> Unit,
    private val proposeHint: (SettingsKeys.Spec) -> String,
    private val formatDisplayValue: (String, String) -> String,
    private val compact: (String) -> String,
    private val recordSettingsUndo: (List<Pair<String, String>>, String) -> Unit
) {
    fun parseBatch(args: JsonObject): List<SettingsBatchItem> {
        val text = args.stringArg("items").trim()
        if (text.isEmpty()) return emptyList()
        val array = runCatching { Json.parseToJsonElement(text).jsonArray }.getOrNull() ?: return emptyList()
        return array.mapNotNull { element ->
            val obj = runCatching { element.jsonObject }.getOrNull() ?: return@mapNotNull null
            val key = (obj["key"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val value = obj["value"]?.asSettingValueString().orEmpty()
            if (key.isEmpty()) null else SettingsBatchItem(key, value)
        }
    }

    /**
     * 批量修改：先全部校验（未知键/非法值一律不写），再按顺序写入；
     * 中途失败则把已写的键恢复为旧值——避免留下半配置。
     */
    suspend fun setBatch(args: JsonObject): ToolResult {
        val items = parseSettingsBatch(args)
        if (items.isEmpty()) return ToolResult.error("batch 需要非空的 items（JSON 数组）")

        val errors = mutableListOf<String>()
        val plan = mutableListOf<Pair<SettingsKeys.Spec, String>>()
        items.forEach { item ->
            val spec = SettingsKeys.spec(item.key)
            when {
                spec == null -> errors += "未知设置项「${item.key}」"
                spec.level == SettingsKeys.Level.PROPOSE -> errors += proposeHint(spec)
                else -> when (val parsed = SettingsKeys.parse(spec, item.value)) {
                    is SettingsKeys.Result.Err -> errors += "${item.key}：${parsed.message}"
                    is SettingsKeys.Result.Ok -> {
                        if (spec.key == "sub_agent_model" && parsed.normalized.contains('@')) {
                            val known = knownProviderIds(settingsStore.settings.first())
                            if (parseModelRef(parsed.normalized, known) == null) {
                                errors += "sub_agent_model 的供应商前缀无法识别：${parsed.normalized}"
                            } else {
                                plan += spec to parsed.normalized
                            }
                        } else {
                            plan += spec to parsed.normalized
                        }
                    }
                }
            }
        }
        if (errors.isNotEmpty()) {
            return ToolResult.error("批量修改未执行，先修正这些问题：\n" + errors.joinToString("\n") { "• $it" })
        }

        val before = currentValues()
        val applied = mutableListOf<SettingsKeys.Spec>()
        try {
            plan.forEach { (spec, value) ->
                applyValue(spec.key, value)
                applied += spec
            }
        } catch (e: CancellationException) {
            if (applied.isNotEmpty()) {
                withContext(NonCancellable) {
                    applied.asReversed().forEach { spec ->
                        runCatching { applyValue(spec.key, before[spec.key].orEmpty()) }
                    }
                }
            }
            throw e
        } catch (e: Exception) {
            val rollbackFailed = mutableListOf<String>()
            if (applied.isNotEmpty()) {
                withContext(NonCancellable) {
                    applied.asReversed().forEach { spec ->
                        try {
                            applyValue(spec.key, before[spec.key].orEmpty())
                        } catch (_: Exception) {
                            rollbackFailed += spec.key
                        }
                    }
                }
            }
            val tail = if (rollbackFailed.isEmpty()) {
                "已回滚"
            } else {
                "回滚失败：${rollbackFailed.joinToString("、")}（请到设置页核对这几项）"
            }
            return ToolResult.error("批量修改中途失败，$tail：${e.message ?: "未知错误"}")
        }

        val undoPairs = plan.map { (spec, _) -> spec.key to before[spec.key].orEmpty() }
        recordSettingsUndo(undoPairs, "批量 ${plan.size} 项（${plan.joinToString("、") { it.first.key }}）")
        val details = plan.joinToString("\n") { (spec, value) ->
            "• ${spec.key}：${compact(formatDisplayValue(spec.key, before[spec.key].orEmpty()))} → ${compact(formatDisplayValue(spec.key, value))}"
        }
        return ToolResult.ok("已批量修改 ${plan.size} 项：\n$details")
    }
}
