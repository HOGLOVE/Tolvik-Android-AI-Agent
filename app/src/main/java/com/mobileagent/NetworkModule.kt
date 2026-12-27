package com.mobileagent

import com.mobileagent.agent.plugin.PluginProviderRegistry
import com.mobileagent.model.AppSettings
import com.mobileagent.model.isPluginProviderId
import com.mobileagent.net.ApiKeyPoolClient
import com.mobileagent.net.ApiKeyPoolManager
import com.mobileagent.net.OpenAiClient
import com.mobileagent.util.parseHeaders

/**
 * 网络与供应商客户端装配（第 4 阶段从 [ServiceLocator] 拆出）。
 *
 * 职责边界：Key 池运行时调度器 + 三种供应商客户端工厂。
 * 依赖以 lambda 注入，保持与原 `by lazy` / `cachedSettings` 完全一致的惰性初始化与实时读取语义。
 */
internal class NetworkModule(
    /** 最近一次读到的设置（由 [ServiceLocator] 持有并更新）。 */
    private val settings: () -> AppSettings,
    /** 插件供应商运行时；仅插件供应商路径触发读取（延迟解析避免与装配顺序耦合）。 */
    private val pluginRegistry: () -> PluginProviderRegistry
) {
    /** 多 Key 池运行时调度器；由 AgentRunner/SubAgentRunner 的兼容客户端代理按 run 租用 Key。 */
    val apiKeyPoolManager by lazy { ApiKeyPoolManager() }

    /**
     * Key 池客户端工厂：按 Base URL 归属到供应商配置，由代理为对话与旁路 API 请求租用 Key。
     * 未配置 Key 池时完全沿用传入的原始单 Key；不修改 AgentRunner/SubAgentRunner 合约。
     */
    fun createPooledProviderClient(
        baseUrl: String,
        apiKey: String,
        apiPath: String,
        headers: Map<String, String>
    ): OpenAiClient {
        val providerId = inferPoolProviderId(
            baseUrl = baseUrl, apiKey = apiKey,
            activeProviderId = settings().providerId,
            activeBaseUrl = settings().baseUrl, activeApiKey = settings().apiKey,
            configs = settings().providerConfigs
        )
        return createPooledProviderClientForProvider(providerId, baseUrl, apiKey, apiPath, headers)
    }

    /** 显式使用设置快照中的 providerId；不能只靠 Base URL 推断（多个供应商可能共用网关）。 */
    fun createPooledProviderClientForSettings(settings: AppSettings): OpenAiClient =
        createPooledProviderClientForProvider(
            settings.providerId, settings.baseUrl, settings.apiKey, settings.apiPath,
            parseHeaders(settings.extraHeaders)
        )

    private fun createPooledProviderClientForProvider(
        providerId: String,
        baseUrl: String,
        apiKey: String,
        apiPath: String,
        headers: Map<String, String>
    ): OpenAiClient {
        // 插件供应商不走 OpenAI 兼容 HTTP，也不进 Key 池：对话由插件 JS 接管。
        if (isPluginProviderId(providerId)) {
            return pluginRegistry().clientFor(providerId)
                ?: throw java.io.IOException("插件供应商未启用或未信任: $providerId")
        }
        return ApiKeyPoolClient(
            providerId = providerId,
            baseUrl = baseUrl,
            fallbackApiKey = apiKey,
            apiPath = apiPath,
            headers = headers,
            poolManager = apiKeyPoolManager
        )
    }
}
