package com.mobileagent.agent.tools

import com.mobileagent.data.prefs.SettingsStore
import com.mobileagent.model.ProviderPreset
import com.mobileagent.model.ToolResult
import com.mobileagent.model.decodeRecallPresets
import com.mobileagent.model.isPluginProviderId
import com.mobileagent.model.knownProviderIds
import com.mobileagent.model.parseModelRef
import kotlinx.coroutines.flow.first

/** 扩展健康快照：供 `settings(action=diagnose)` 检测未信任代码插件与空工具 MCP 服务。 */
data class ExtensionHealthSnapshot(
    val untrustedCodePlugins: List<String> = emptyList(),
    val emptyToolEnabledMcpServers: List<String> = emptyList()
)

/**
 * `settings(action=diagnose)` 的只读健康诊断实现（从 [SettingsTool] 拆出以保持职责清晰）。
 */
internal suspend fun runSettingsDiagnostics(
    settingsStore: SettingsStore,
    readUrlAdaptersProvider: (() -> List<String>)?,
    extensionHealthProvider: (suspend () -> ExtensionHealthSnapshot)?
): ToolResult {
    val s = settingsStore.settings.first()
    val knownIds = knownProviderIds(s)
    val disabledIds = s.providerConfigs.filter { !it.enabled }.map { it.providerId.lowercase() }.toSet()
    val issues = mutableListOf<String>()
    val notes = mutableListOf<String>()

    if (!isPluginProviderId(s.providerId)) {
        val preset = ProviderPreset.byId(s.providerId)
        if (s.baseUrl.isBlank()) {
            issues += "当前供应商「${s.providerId}」的 base_url 为空"
        }
        if (preset.requiresApiKey && s.apiKey.isBlank()) {
            issues += "当前供应商「${s.providerId}」未配置 API Key（需用户在设置页填写）"
        }
    }

    val roleRefs = listOf(
        "quick_model" to s.quickModel,
        "translate_model" to s.translateModel,
        "ocr_model" to s.ocrModel,
        "compress_model" to s.compressModel,
        "sub_agent_model" to s.subAgentModel,
        "fallback_model" to s.fallbackModel,
        "image_model" to s.imageModel,
        "video_model" to s.videoModel,
        "stt_model" to s.sttModel
    )
    roleRefs.forEach { (key, ref) ->
        if (ref.isNotBlank() && ref.contains('@')) {
            val parsed = parseModelRef(ref, knownIds)
            if (parsed == null) {
                issues += "$key=$ref 指向了不存在的供应商"
            } else if (parsed.providerId.lowercase() in disabledIds) {
                issues += "$key=$ref 指向的供应商「${parsed.providerId}」当前已停用"
            }
        }
    }

    if (s.dailyCostLimitUsd > 0.0 && s.inputPricePerM <= 0.0 && s.outputPricePerM <= 0.0) {
        issues += "已设置 daily_cost_limit_usd=${s.dailyCostLimitUsd}，但输入/输出单价均为 0，费用上限当前不会生效"
    }

    if (s.activeRecallPresetId.isNotBlank()) {
        val presets = decodeRecallPresets(s.recallPresets)
        if (presets.none { it.id == s.activeRecallPresetId }) {
            issues += "active_recall_preset=${s.activeRecallPresetId} 已不存在于 recall_presets 列表中"
        }
    }

    if (s.autoMemory && s.embeddingModel.isBlank()) {
        notes += "已开启 auto_memory，但 embedding_model 为空（向量记忆检索未启用，仅走词面匹配）"
    }
    if (s.preferredReadUrlAdapter.isNotBlank()) {
        val available = readUrlAdaptersProvider?.invoke()
        if (available != null && available.none { it.equals(s.preferredReadUrlAdapter, ignoreCase = true) }) {
            issues += "preferred_read_url_adapter=${s.preferredReadUrlAdapter} 已失效或对应插件已停用/卸载（建议调用 reset_read_url_adapter 重置为自动）"
        } else {
            notes += "preferred_read_url_adapter 已指定为「${s.preferredReadUrlAdapter}」（当前可用）"
        }
    }

    val extHealth = extensionHealthProvider?.invoke()
    if (extHealth != null) {
        if (extHealth.untrustedCodePlugins.isNotEmpty()) {
            notes += "存在 ${extHealth.untrustedCodePlugins.size} 个未信任代码类插件（${extHealth.untrustedCodePlugins.joinToString("、")}），需前往「设置 → 扩展 → 插件」手动信任后才可启用"
        }
        if (extHealth.emptyToolEnabledMcpServers.isNotEmpty()) {
            notes += "存在 ${extHealth.emptyToolEnabledMcpServers.size} 个已启用但尚未拉取到工具的 MCP 服务（${extHealth.emptyToolEnabledMcpServers.joinToString("、")}），建议调用 mcp_manage(action=refresh) 刷新或检查连接"
        }
    }

    return ToolResult.ok(
        buildString {
            if (issues.isEmpty()) {
                append("配置诊断通过：未发现明显错误。")
            } else {
                append("发现 ${issues.size} 个配置问题：\n")
                issues.forEach { append("- [问题] $it\n") }
            }
            if (notes.isNotEmpty()) {
                if (issues.isEmpty()) append("\n")
                append("提示（${notes.size}）：\n")
                notes.forEach { append("- [提示] $it\n") }
            }
        }.trimEnd()
    )
}
