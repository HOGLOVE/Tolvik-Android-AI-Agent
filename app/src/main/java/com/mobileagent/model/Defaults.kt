package com.mobileagent.model

/**
 * 全局默认值（1.23.35，任务书 3.1/3.2）。
 *
 * 单一来源：界面展示、DataStore 回落、请求执行与工具默认集合都从这里取值，
 * 避免「界面显示 NORMAL、实际请求用 CONCISE」这类多份默认值漂移。
 */
object Defaults {
    /** 新用户默认回复风格：清晰、适度详细，不做额外长度限制。 */
    val VERBOSITY: Verbosity = Verbosity.NORMAL

    /** 符合条件的默认模型：DeepSeek Flash。 */
    const val PREFERRED_PROVIDER_ID: String = "deepseek"
    const val PREFERRED_MODEL_ID: String = "deepseek-flash"

    /** 联网能力工具名（通用 Search / Read URL）。 */
    const val WEB_SEARCH_TOOL: String = "web_search"
    const val READ_URL_TOOL: String = "read_url"
}

/**
 * 默认模型策略（纯函数，便于单测）。
 *
 * 规则：
 * - 用户已保存的模型永远优先，绝不覆盖；
 * - 未保存时，DeepSeek 供应商优先 `deepseek-flash`；
 * - 模型目录已拉取但不含目标模型时，退回目录里的第一个模型，
 *   绝不把目录中不存在的 ID 发给接口；
 * - DeepSeek 预设不可用时退到第一个可用预设。
 */
object DefaultModelPolicy {

    /** 新用户初始化时选中的供应商与模型（null = 没有任何可用预设）。 */
    fun newUserSelection(
        presets: List<ProviderPreset> = ProviderPreset.ALL
    ): ModelOption? {
        fun usable(preset: ProviderPreset): Boolean =
            !preset.templateOnly && preset.defaultModel.isNotBlank()

        val preferred = presets.firstOrNull { it.id == Defaults.PREFERRED_PROVIDER_ID }
            ?.takeIf(::usable)
            ?.let { ModelOption(it.id, it.displayName, it.defaultModel) }
        if (preferred != null) return preferred

        return presets.firstOrNull(::usable)
            ?.let { ModelOption(it.id, it.displayName, it.defaultModel) }
    }

    /**
     * 解析某供应商应使用的模型。
     *
     * @param savedModel 用户已保存的模型；非空即原样返回
     * @param models 最近一次从 /models 拉取并勾选的模型清单；空 = 未知
     */
    fun resolveModel(
        providerId: String,
        savedModel: String?,
        models: List<String> = emptyList()
    ): String {
        savedModel?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val preset = ProviderPreset.byId(providerId)
        val preferred = if (providerId == Defaults.PREFERRED_PROVIDER_ID) {
            Defaults.PREFERRED_MODEL_ID
        } else {
            preset.defaultModel
        }
        val cleaned = models.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) return preferred
        if (preferred.isNotBlank() && preferred in cleaned) return preferred
        // 目录里没有目标模型：用目录里真实存在的第一个，绝不产生无效模型 ID。
        return cleaned.first()
    }

    /** 新用户（没有任何凭据）的默认设置；已有用户原样返回。 */
    fun applyNewUserDefaults(
        settings: AppSettings,
        presets: List<ProviderPreset> = ProviderPreset.ALL
    ): AppSettings {
        val selection = newUserSelection(presets) ?: return settings
        val preset = presets.firstOrNull { it.id == selection.providerId } ?: return settings
        // 合并已有条目：即使条目都没有凭据，也不静默删除用户手工建过的供应商。
        val configs = settings.providerConfigs.toMutableList()
        val index = configs.indexOfFirst { it.providerId == preset.id }
        val seed = ProviderConfig(
            providerId = preset.id,
            baseUrl = preset.baseUrl,
            model = selection.model
        )
        if (index >= 0) {
            val old = configs[index]
            configs[index] = old.copy(
                baseUrl = old.baseUrl.ifBlank { preset.baseUrl },
                model = old.model.ifBlank { selection.model }
            )
        } else {
            configs.add(seed)
        }
        return settings.copy(
            providerId = preset.id,
            baseUrl = preset.baseUrl,
            model = selection.model,
            providerConfigs = configs
        )
    }

    /**
     * 首选供应商未配置时的安全回退（任务书 3.2.5）。
     *
     * 只在用户**从未显式选择过供应商**（provider_id 未落库）时调用：
     * 当前供应商不可用、但配置列表里有另一家可用（有 Key，或本地服务不需要 Key）时，
     * 切到那家并解析出有效模型。用户显式选择过的供应商绝不在这里被改写。
     */
    fun fallbackToConfigured(settings: AppSettings): AppSettings {
        if (settings.isConfigured) return settings
        val fallback = settings.providerConfigs.firstOrNull { cfg ->
            cfg.enabled && cfg.providerId != settings.providerId && isUsable(cfg)
        } ?: return settings
        val preset = ProviderPreset.byId(fallback.providerId)
        return settings.copy(
            providerId = fallback.providerId,
            apiKey = fallback.apiKey,
            baseUrl = fallback.baseUrl.ifBlank { preset.baseUrl },
            apiPath = fallback.apiPath,
            extraHeaders = fallback.extraHeaders,
            model = resolveModel(fallback.providerId, fallback.model, fallback.models)
        )
    }

    private fun isUsable(config: ProviderConfig): Boolean {
        if (isPluginProviderId(config.providerId)) return config.pluginAvailable
        val preset = ProviderPreset.byId(config.providerId)
        return if (preset.requiresApiKey) {
            config.apiKey.isNotBlank()
        } else {
            config.baseUrl.isNotBlank() || preset.baseUrl.isNotBlank()
        }
    }
}
