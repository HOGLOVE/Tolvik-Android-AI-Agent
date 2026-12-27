package com.mobileagent.model

/**
 * 内置模型供应商预设。选中后只需填 API Key 即可用，
 * baseUrl 与默认模型都已带好，模型列表可在线拉取。
 */
data class ProviderPreset(
    val id: String,
    val displayName: String,
    val baseUrl: String,
    val defaultModel: String,
    /** 是否支持 GET /models 拉取模型列表。 */
    val supportsModelList: Boolean = true,
    /** 是否必须填写 API Key（本地/自建服务可不需要）。 */
    val requiresApiKey: Boolean = true,
    /** 获取 API Key 的页面，仅作提示。 */
    val consoleUrl: String = "",
    /** 仅作为「添加供应商」的模板，不出现在供应商列表里。 */
    val templateOnly: Boolean = false,
    /** 「添加供应商」弹窗分段标签用的短名，留空回退到 displayName。 */
    val templateLabel: String = "",
    /** 生视频异步结果查询路径模板（相对 baseUrl，支持 {id} 占位；留空则沿用 <videoApiPath>/{id}）。 */
    val videoResultPath: String = ""
) {
    companion object {
        val ALL = listOf(
            ProviderPreset(
                id = "openai",
                displayName = "OpenAI",
                baseUrl = "https://api.openai.com/v1",
                defaultModel = "gpt-4o-mini",
                consoleUrl = "platform.openai.com/api-keys",
                templateLabel = "OpenAI"
            ),
            ProviderPreset(
                id = "deepseek",
                displayName = "DeepSeek",
                baseUrl = "https://api.deepseek.com/v1",
                defaultModel = "deepseek-flash",
                consoleUrl = "platform.deepseek.com"
            ),
            ProviderPreset(
                id = "kimi",
                displayName = "Kimi（月之暗面）",
                baseUrl = "https://api.moonshot.cn/v1",
                defaultModel = "moonshot-v1-8k",
                consoleUrl = "platform.moonshot.cn"
            ),
            ProviderPreset(
                id = "qwen",
                displayName = "通义千问",
                baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
                defaultModel = "qwen-plus",
                consoleUrl = "bailian.console.aliyun.com"
            ),
            ProviderPreset(
                id = "zhipu",
                displayName = "智谱 GLM",
                baseUrl = "https://open.bigmodel.cn/api/paas/v4",
                defaultModel = "glm-4-flash",
                consoleUrl = "open.bigmodel.cn",
                // 智谱异步视频查询路径（相对 baseUrl）；协议可能变，过期请改这里。
                videoResultPath = "/async-result/{id}"
            ),
            ProviderPreset(
                id = "siliconflow",
                displayName = "硅基流动",
                baseUrl = "https://api.siliconflow.cn/v1",
                defaultModel = "deepseek-ai/DeepSeek-V3",
                consoleUrl = "cloud.siliconflow.cn"
            ),
            ProviderPreset(
                id = "google",
                displayName = "Google Gemini",
                baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
                defaultModel = "gemini-2.5-flash",
                consoleUrl = "aistudio.google.com/apikey",
                templateOnly = true,
                templateLabel = "Gemini"
            ),
            ProviderPreset(
                id = "anthropic",
                displayName = "Anthropic（Claude）",
                baseUrl = "https://api.anthropic.com/v1",
                defaultModel = "claude-sonnet-5-5",
                consoleUrl = "console.anthropic.com",
                templateLabel = "Claude"
            ),
            ProviderPreset(
                id = "custom",
                displayName = "自定义",
                baseUrl = "",
                defaultModel = "",
                supportsModelList = false,
                requiresApiKey = false,
                consoleUrl = "",
                templateOnly = true,
                templateLabel = "自定义"
            )
        )

        /** 自建供应商的 id 前缀（一个自建供应商一个 id）。 */
        const val CUSTOM_PREFIX = "custom:"

        /** 是否是自建供应商配置（包含历史遗留的单槽位 id `custom`）。 */
        fun isCustomConfigId(id: String): Boolean = id == "custom" || id.startsWith(CUSTOM_PREFIX)

        /** 「添加供应商」面板的预设模板。 */
        val TEMPLATES = listOf(byId("openai"), byId("google"), byId("anthropic"), byId("custom"))

        fun byId(id: String?): ProviderPreset =
            ALL.firstOrNull { it.id == id } ?: ALL.last()

        /** 按 baseUrl 反查最匹配的预设，找不到则归为自定义。 */
        fun matchByBaseUrl(baseUrl: String): ProviderPreset =
            ALL.firstOrNull { it.id != "custom" && it.baseUrl.equals(baseUrl.trim(), ignoreCase = true) }
                ?: ALL.last()
    }
}

/** 当前供应商的显示名：插件供应商用配置名，自建用其自定义名，预设用预设名。 */
fun providerDisplayName(settings: AppSettings): String = providerDisplayName(settings, settings.providerId)

/** 按指定 providerId 取显示名：详情页可能正在看非当前供应商，不能用全局槽位的 id。 */
fun providerDisplayName(settings: AppSettings, providerId: String): String {
    val custom = settings.providerConfigs
        .firstOrNull { it.providerId == providerId }
        ?.displayName
        ?.takeIf { it.isNotBlank() }
    if (isPluginProviderId(providerId) && custom != null) return custom
    val presetName = ProviderPreset.byId(providerId).displayName
    return custom ?: presetName.ifBlank { providerId }
}

/**
 * 同步插件清单时，插件供应商条目应落库的 displayName。
 *
 * 插件供应商的名字由插件 manifest 定义，宿主不提供重命名入口，因此每次同步都必须用
 * 插件上报值校正，不能「旧值非空就保留」——旧版本离页草稿串写曾把上一家（自建供应商）
 * 的 displayName 写进插件条目，非空保留会让该污染值每次冷启动都被原样留下、永不自愈。
 *
 * 通用逻辑，不引用任何具体插件名。
 */
fun resolveSyncedPluginDisplayName(existingDisplayName: String, manifestDisplayName: String): String =
    manifestDisplayName
