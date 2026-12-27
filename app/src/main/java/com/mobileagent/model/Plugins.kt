package com.mobileagent.model

import com.mobileagent.util.WireJson
import kotlinx.serialization.Serializable

const val PLUGIN_DECLARATIVE = "declarative"
const val PLUGIN_DYNAMIC = "dynamic"
const val PLUGIN_JS = "js"

/**
 * 插件供应商的 providerId 前缀。
 *
 * 一个声明了 [PluginProviderSpec] 的插件，在「模型供应商」里以
 * `plugin:<manifest.id>` 出现。宿主只认这个前缀并把它路由给
 * 插件实现的 providerChat / providerModels，**不认识任何具体产品名**。
 */
const val PLUGIN_PROVIDER_PREFIX = "plugin:"

/** 是否是插件供应商 id（`plugin:<插件id>`）。 */
fun isPluginProviderId(id: String): Boolean = id.startsWith(PLUGIN_PROVIDER_PREFIX)

/** 从 providerId 取插件 id；不是插件供应商时返回 null。 */
fun pluginIdFromProviderId(id: String): String? =
    if (isPluginProviderId(id)) id.removePrefix(PLUGIN_PROVIDER_PREFIX).takeIf { it.isNotBlank() } else null

/** 插件 id → 供应商 id。 */
fun pluginProviderId(pluginId: String): String = PLUGIN_PROVIDER_PREFIX + pluginId

/** 声明式插件声明的一个工具（目前仅支持 http 类型）。 */
@Serializable
data class PluginToolSpec(
    val name: String,
    val description: String = "",
    val kind: String = "http",
    val method: String = "GET",
    val url: String = "",
    /** 自定义请求头，多行 `Key: Value`。 */
    val headers: String = "",
    /** 请求体模板，{参数名} 会被替换。 */
    val bodyTemplate: String = "",
    /** 完整 JSON Schema 字符串。 */
    val parametersJson: String = "{}"
)

/**
 * 插件声明自己是一个「模型供应商」。
 *
 * 宿主不写死任何上游协议：插件在 main.js 里实现
 * `providerChat` / `providerModels`（可选 `providerStart` / `providerStop`），
 * 宿主只负责安装、信任、生命周期与把对话请求转发给插件。
 *
 * 账号、鉴权、上游地址、模型目录全部留在插件包内。
 */
@Serializable
data class PluginProviderSpec(
    /** 供应商列表里的显示名（空则用插件名）。 */
    val displayName: String = "",
    /** 默认模型 id；为空时首次进入详情页应让插件拉一次模型清单。 */
    val defaultModel: String = "",
    /** 是否必须填 API Key。本地/账号型供应商（如 OAuth token）通常不需要。 */
    val requiresApiKey: Boolean = false,
    /** 是否支持拉取模型列表（JS 侧实现 providerModels）。 */
    val supportsModelList: Boolean = true,
    /** 详情页副标题 / 说明。 */
    val description: String = "",
    /**
     * 插件升级时可声明旧版曾错误发布的模型 ID；宿主同步配置时会从缓存模型清单与当前模型中清除。
     * 用于修复插件历史占位模型，不影响其他供应商或插件。
     */
    val invalidModelIds: List<String> = emptyList()
)

/**
 * 插件声明的通用联网能力（1.23.35，任务书 3.3）。
 *
 * 插件不需要新增运行时接口：只要在 plugin.json 里把已有的工具映射成
 * 搜索 / URL 阅读能力，宿主就会用统一的 `web_search` / `read_url` 工具调用它。
 * 工具参数名可配置，避免绑定某一种 schema。
 */
@Serializable
data class PluginWebSpec(
    val supportsSearch: Boolean = false,
    val supportsReadUrl: Boolean = false,
    val supportsPagination: Boolean = false,
    val supportsResultReference: Boolean = true,
    val supportedContentTypes: List<String> = emptyList(),
    /** 0 = 未声明上限，宿主用通用安全上限。 */
    val maxResultSize: Int = 0,
    /**
     * 适配器选择优先级：数值越大越优先。默认 50（高于内置 0，低于用户显式首选）。
     * 只有声明了 readUrlHosts 且匹配目标站点时才参与自动读取路由。
     */
    val priority: Int = 50,
    /**
     * 该插件读取器负责的站点（自动路由）。空表 = 不参与自动路由，只能由用户
     * 在「首选 Read URL 适配器」里显式选择。支持 `example.com` 与 `*.example.com`。
     */
    val readUrlHosts: List<String> = emptyList(),
    /** 搜索工具名（manifest.tools[].name，不是宿主可见的 plg_ 前缀名）。 */
    val searchTool: String = "",
    val searchQueryParam: String = "query",
    val searchLimitParam: String = "max_results",
    /** URL 阅读工具名。 */
    val readUrlTool: String = "",
    val readUrlParam: String = "url"
) {
    val available: Boolean
        get() = (supportsSearch && searchTool.isNotBlank()) ||
            (supportsReadUrl && readUrlTool.isNotBlank())
}

/** 插件包根目录的 plugin.json。 */
@Serializable
data class PluginManifest(
    val id: String,
    val name: String,
    val version: String = "1.0",
    val description: String = "",
    val kind: String = PLUGIN_DECLARATIVE,
    /**
     * 可选：自定义工具名前缀段（如 "hub" → 工具名 `plg_hub_<tool>`）。
     * 空 = 沿用插件 ID 前 4 位（历史规则）。宿主只做通用拼接，不识别任何具体值。
     */
    val toolPrefix: String = "",
    /** 动态插件入口类（实现 PluginEntry）。 */
    val entryClass: String = "",
    /** 提示词片段（注入系统提示）。 */
    val prompt: String = "",
    val tools: List<PluginToolSpec> = emptyList(),
    /** 非空 = 该插件同时是一个模型供应商（通用能力，宿主不关心具体是谁）。 */
    val provider: PluginProviderSpec? = null,
    /** 非空 = 该插件声明了通用 Search / Read URL 能力（1.23.35）。 */
    val web: PluginWebSpec? = null
)

/** 已安装的插件。 */
@Serializable
data class InstalledPlugin(
    val manifest: PluginManifest,
    /** 私有目录（解压后的插件包）。 */
    val dir: String = "",
    val enabled: Boolean = true,
    /** 动态插件需用户显式确认信任后才加载。 */
    val trusted: Boolean = false,
    /**
     * 安装来源：本地包路径 / 剪贴板或分享进来的 URL；内置示例为空串。
     * 仅用于展示与「检查更新」，默认空串保证升级前的旧数据反序列化不失败。
     */
    val sourceUrl: String = ""
) {
    /** 是否是可用的模型供应商插件（声明了 provider 且已启用；代码类还需已信任）。 */
    fun isUsableProvider(): Boolean {
        if (!enabled || manifest.provider == null) return false
        return manifest.kind == PLUGIN_DECLARATIVE || trusted
    }
}

private val pluginJson = WireJson.encoding

/** 解析 plugin.json；缺 id/name 视为非法。 */
fun parsePluginManifest(raw: String): PluginManifest? =
    runCatching { pluginJson.decodeFromString(PluginManifest.serializer(), raw) }
        .getOrNull()
        ?.takeIf { it.id.isNotBlank() && it.name.isNotBlank() }

/** 内置示例插件（打包在 assets/plugins/<assetId>/ 下）。 */
data class BundledPlugin(val assetId: String, val title: String, val description: String)

val BUNDLED_PLUGINS = listOf(
    BundledPlugin("demo_github", "GitHub 仓库搜索", "声明式示例：只写 plugin.json 就能声明一个 HTTP 工具"),
    BundledPlugin("demo_notes", "记事本（JS）", "JS 示例：main.js 里用 tools() 定义工具并本地持久化")
)
