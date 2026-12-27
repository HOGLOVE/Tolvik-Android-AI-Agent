package com.mobileagent.net

import com.mobileagent.model.ToolTransportPreference
import com.mobileagent.model.WebCapabilities
import java.net.URI
import kotlinx.serialization.json.JsonElement

/**
 * Provider-native tools are server-executed declarations, not local function tools.
 * Adapters own endpoint/model compatibility and protocol capabilities; AgentRunner
 * consumes only this provider-neutral contract.
 */
interface NativeToolAdapter {
    val providerId: String
    val capabilities: List<NativeToolCapability>
    fun supportsEndpoint(baseUrl: String, apiPath: String): Boolean
    fun declarations(modelId: String): List<WireTool>

    /**
     * 通用联网能力声明（1.23.35，任务书 3.3.1）。
     *
     * 与本地 Search / Read URL 使用同一套中立字段；宿主只读取声明，
     * 不按供应商名分支。未声明的供应商返回 [WebCapabilities.NONE]。
     */
    fun webCapabilities(modelId: String): WebCapabilities = WebCapabilities.NONE

    /** Normalize an optional provider-specific streaming progress payload. */
    fun parseProgress(payload: JsonElement): NativeToolProgress? = null
}

data class NativeToolCapability(
    val id: String,
    val displayName: String,
    val exclusiveWithFunctionTools: Boolean
)

/** DeepSeek Chat Completions native web tools supported by deepseek-flash. */
object DeepSeekNativeToolAdapter : NativeToolAdapter {
    override val providerId: String = "deepseek"

    const val WEB_SEARCH = "deepseek_web_search"
    const val READ_URL = "deepseek_read_url"

    /**
     * Provider 原生工具由 DeepSeek **服务端**执行：URL 随工具调用发往供应商，本地
     * `WebUrlSafety` 的协议/凭据/内网/DNS/逐跳校验都不参与。
     *
     * 该边界已于 1.23.35 由产品签核**接受**（R-02，见
     * `docs/delivery-1.23.35-integration-r2/08-深度检查报告.md`）：
     * - 它访问的是供应商服务器，不触达用户设备的本机/内网，SSRF 面在供应商侧；
     * - 删除会回退 1.23.19–1.23.21 的既有能力，违反计划书 2.2「不删历史能力」；
     * - 「所有 URL 阅读都过同一道本地安全门」的字面要求因此仅对本通道不成立，
     *   内置读取与插件读取（含 Provider 的 `read_url` 工具通道）不受影响。
     *
     * 若后续产品改为「统一走本地读取」，移除 [READ_URL] 声明即可，无需改动调用链。
     */
    override val capabilities = listOf(
        NativeToolCapability(
            id = WEB_SEARCH,
            displayName = "DeepSeek 联网搜索",
            exclusiveWithFunctionTools = true
        ),
        NativeToolCapability(
            id = READ_URL,
            displayName = "DeepSeek 阅读链接",
            exclusiveWithFunctionTools = true
        )
    )

    override fun supportsEndpoint(baseUrl: String, apiPath: String): Boolean {
        val uri = runCatching { URI(baseUrl.trim()) }.getOrNull() ?: return false
        val basePath = uri.path.orEmpty().trimEnd('/')
        val requestPath = apiPath.trim().trimStart('/').trimEnd('/')
        val supportedApiPath = requestPath.isBlank() || requestPath == "chat/completions" ||
            requestPath == "v1/chat/completions"
        val supportedBasePath = basePath.isBlank() || basePath == "/v1"
        return uri.scheme.equals("https", ignoreCase = true) &&
            uri.host.equals("api.deepseek.com", ignoreCase = true) &&
            (uri.port == -1 || uri.port == 443) &&
            uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
            supportedBasePath && supportedApiPath
    }

    override fun parseProgress(payload: JsonElement): NativeToolProgress? =
        parseDeepSeekNativeToolProgress(payload)

    /**
     * DeepSeek Flash 的服务端联网能力：搜索 + 阅读链接。
     * 分页/完整结果引用由宿主本地机制承担，原生工具本身不声明这两项。
     */
    override fun webCapabilities(modelId: String): WebCapabilities =
        if (modelId.equals("deepseek-flash", ignoreCase = true)) {
            WebCapabilities(
                supportsSearch = true,
                supportsReadUrl = true,
                supportsPagination = false,
                supportsResultReference = false,
                supportedContentTypes = setOf("text/html", "text/plain")
            )
        } else {
            WebCapabilities.NONE
        }

    override fun declarations(modelId: String): List<WireTool> {
        if (!modelId.equals("deepseek-flash", ignoreCase = true)) return emptyList()
        return listOf(WEB_SEARCH, READ_URL).map { type -> WireTool(type = type) }
    }
}

enum class ToolTransport {
    LOCAL_FUNCTIONS,
    PROVIDER_NATIVE,
    MIXED,
    NONE
}

sealed interface ToolTransportDecision {
    data class Selected(val transport: ToolTransport) : ToolTransportDecision
    data class Rejected(val reason: String) : ToolTransportDecision
}

/**
 * Enforces protocol-level composition constraints before request serialization.
 * Explicit PROVIDER_NATIVE means native tools replace local function tools for this request;
 * AUTO preserves the previous safe fallback behavior.
 */
object ToolTransportPolicy {
    fun select(
        functionToolCount: Int,
        nativeToolCount: Int,
        nativeExclusiveWithFunctions: Boolean,
        preference: ToolTransportPreference = ToolTransportPreference.AUTO
    ): ToolTransportDecision {
        if (functionToolCount < 0 || nativeToolCount < 0) {
            return ToolTransportDecision.Rejected("工具数量不能为负数")
        }
        return when (preference) {
            ToolTransportPreference.LOCAL_FUNCTIONS ->
                if (functionToolCount > 0) {
                    ToolTransportDecision.Selected(ToolTransport.LOCAL_FUNCTIONS)
                } else {
                    ToolTransportDecision.Rejected("当前没有可用的本地函数工具；请启用工具或切换联网工具方式")
                }

            ToolTransportPreference.PROVIDER_NATIVE ->
                if (nativeToolCount > 0) {
                    ToolTransportDecision.Selected(ToolTransport.PROVIDER_NATIVE)
                } else {
                    ToolTransportDecision.Rejected("当前供应商、模型或 API 地址不支持原生联网工具")
                }

            ToolTransportPreference.AUTO -> when {
                functionToolCount > 0 && nativeToolCount > 0 && nativeExclusiveWithFunctions ->
                    ToolTransportDecision.Rejected("当前服务端原生工具协议不允许与本地函数工具同时声明")
                functionToolCount > 0 && nativeToolCount > 0 ->
                    ToolTransportDecision.Selected(ToolTransport.MIXED)
                nativeToolCount > 0 -> ToolTransportDecision.Selected(ToolTransport.PROVIDER_NATIVE)
                functionToolCount > 0 -> ToolTransportDecision.Selected(ToolTransport.LOCAL_FUNCTIONS)
                else -> ToolTransportDecision.Selected(ToolTransport.NONE)
            }
        }
    }
}

/** Central adapter registry; adding a provider does not change AgentRunner. */
object NativeToolAdapters {
    private val adapters: List<NativeToolAdapter> = listOf(DeepSeekNativeToolAdapter)

    fun find(providerId: String): NativeToolAdapter? =
        adapters.firstOrNull { it.providerId.equals(providerId, ignoreCase = true) }
}
