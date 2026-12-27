package com.mobileagent.agent.web

import com.mobileagent.model.WebCapabilities

/**
 * 通用 Search / Read URL 适配接口（1.23.35，任务书 3.3）。
 *
 * 适配器只负责「拿到结果」，不负责上下文裁剪、落库和分页引用——这些由宿主统一的
 * ToolOutputPolicy 机制完成。宿主核心（AgentRunner）不认识任何具体供应商或插件名：
 * 新增能力只需注册一个 [WebAccessAdapter]。
 */
interface WebAccessAdapter {
    /** 稳定标识（如 `builtin:read_url`、`plugin:foo` 或 `native:deepseek`）。 */
    val id: String

    /** 展示名（设置页/诊断用）。 */
    val displayName: String

    /** 能力声明；未声明的能力一律视为不支持。 */
    val capabilities: WebCapabilities

    /**
     * 选择优先级：数值越大越优先。内置安全读取为 0，插件默认 50（manifest 可调）。
     * 选择不再依赖注册表列表顺序（1.23.35 整合修复 R-03）。
     */
    val priority: Int get() = 0

    /**
     * 是否声明可以处理该 URL（用于按站点路由插件专属读取器）。
     *
     * 返回 false 只表示「不参与自动路由」，不代表适配器不可用：用户显式把它设为首选时
     * 仍会被选中（由用户承担目标站点匹配责任）。内置安全读取默认 true，作为兜底。
     */
    fun canReadUrl(url: String): Boolean = true

    /**
     * 搜索网页。实现方必须保留真实来源 URL，不得编造结果。
     *
     * @throws WebAccessException 明确失败原因（会作为工具错误回给模型）
     */
    suspend fun search(query: String, limit: Int): WebSearchResponse =
        throw WebAccessException("当前联网能力不支持搜索")

    /**
     * 阅读指定 URL 的正文。
     *
     * @param offset 字符偏移（宿主按 UTF-16 码元切片，避免重复下发已读内容）
     * @param maxChars 本次最多返回的字符数
     * @throws WebAccessException URL 不安全、内容类型不支持或抓取失败
     */
    suspend fun readUrl(url: String, offset: Int, maxChars: Int): WebReadResponse =
        throw WebAccessException("当前联网能力不支持 URL 阅读")
}

/** 一次适配器选择的结果：谁被选中、为什么（诊断/日志只记录这些，不含 URL 与正文）。 */
data class WebAdapterSelection(
    val adapter: WebAccessAdapter,
    /** preferred / matched / priority / fallback */
    val reason: String
)

/** 设置页展示的读取器选项（id + 名称 + 优先级），与运行时选择共用同一份适配器列表。 */
data class WebAdapterOption(
    val id: String,
    val displayName: String,
    val priority: Int
)

/**
 * 枚举可选读取器：只保留声明了 readUrl 能力的适配器。
 *
 * 展示顺序为「priority 降序 → 插件先于内置 → id 升序」，便于阅读；
 * 注意它与 [WebAccessRegistry.choose] 的**胜出判定**（同分时取 id 较大者）不完全等价，
 * 因此 UI 不得把首项当成「自动会选中的那个」，只用于列出候选。
 */
fun readUrlAdapterOptions(adapters: List<WebAccessAdapter>): List<WebAdapterOption> =
    sortWebAdapterOptions(
        adapters.filter { it.capabilities.supportsReadUrl }
            .map { WebAdapterOption(it.id, it.displayName, it.priority) }
    )

/** 选项展示排序：priority 降序 → 插件先于内置 → id 升序。 */
fun sortWebAdapterOptions(options: List<WebAdapterOption>): List<WebAdapterOption> =
    options.sortedWith(
        compareByDescending<WebAdapterOption> { it.priority }
            .thenBy { if (it.id.startsWith("builtin:")) 0 else 1 }
            .thenBy { it.id }
    )

/** 一条搜索结果。只允许 http/https 来源。 */
data class WebSearchItem(
    val title: String,
    val url: String,
    val snippet: String = "",
    val source: String = "",
    /** 可用的发布时间原文（ISO/日期均可）；未知为空串。 */
    val publishedAt: String = ""
)

data class WebSearchResponse(
    val query: String,
    val items: List<WebSearchItem>,
    /** 实际提供结果的适配器展示名（来源信息，不是编造）。 */
    val provider: String,
    /** 是否因数量限制/长度限制被裁剪。 */
    val truncated: Boolean = false
)

data class WebReadResponse(
    val requestedUrl: String,
    /** 经过重定向后的最终 URL（用于标注来源）。 */
    val finalUrl: String,
    val title: String,
    val contentType: String,
    /** 本次返回的正文片段（已按 offset/maxChars 切片）。 */
    val content: String,
    val offset: Int,
    /** 全文总字符数（用于分页与 has_more 判定）。 */
    val totalChars: Int,
    val provider: String,
    val truncated: Boolean = false
) {
    val hasMore: Boolean get() = offset + content.length < totalChars
    val nextOffset: Int get() = (offset + content.length).coerceAtMost(totalChars)
}

/** 联网能力的可读失败；工具层会把它转成 `ToolResult.error`，不伪造空结果。 */
class WebAccessException(message: String) : Exception(message)

/** 可以贡献联网能力的来源（插件工具源等实现它）。 */
interface WebAccessAdapterSource {
    fun webAdapters(): List<WebAccessAdapter>

    /**
     * 设置页展示用的轻量选项：**不得加载插件/dex/JS**。
     *
     * 默认回落到 [webAdapters]（适合本身就很轻的实现）；插件源必须覆写成 manifest 级，
     * 否则打开设置页会在主线程解压、加载全部插件。
     */
    fun webAdapterOptions(): List<WebAdapterOption> = readUrlAdapterOptions(webAdapters())

    /**
     * 能力指纹：供工具注册表判等用，**不得加载插件/dex/JS**。
     * 默认返回自身，实现方应覆写成 manifest 级别的轻量值。
     */
    fun webAdapterFingerprint(): Any = this
}

/**
 * 适配器注册表（1.23.35 整合修复 R-03）。
 *
 * 选择规则（不再依赖列表顺序）：
 * 1. 用户显式配置的首选适配器优先（只要求声明了对应能力）；
 * 2. 否则在「声明支持 + 可处理该 URL」的适配器中取 priority 最大者；
 * 3. 同优先级时插件适配器优先于内置适配器，最后按注册顺序稳定排序；
 * 4. 内置安全读取（canReadUrl=true、priority=0）作为兜底。
 *
 * 失败后**不自动**切换到另一个适配器：私有/认证内容可能被转发到不适合的抓取路径。
 * 选择结果带 reason，供工具层记录实际来源与回退原因。
 */
class WebAccessRegistry(adapters: List<WebAccessAdapter>) {
    private val current: List<WebAccessAdapter> = adapters.filter { it.capabilities.available }

    fun all(): List<WebAccessAdapter> = current

    fun selectSearch(preferredId: String? = null): WebAdapterSelection? {
        val candidates = current.filter { it.capabilities.supportsSearch }
        return choose(candidates, preferredId, url = null)
    }

    /** 无 URL 上下文时的兼容入口：返回自动路由选中的读取器。 */
    fun readUrlAdapter(): WebAccessAdapter? = selectReadUrl(null)?.adapter

    fun searchAdapter(): WebAccessAdapter? = selectSearch()?.adapter

    /**
     * 选择读取器。
     *
     * @param url 目标地址；非空时插件必须声明匹配的 readUrlHosts 才参与自动路由
     * @param preferredId 用户显式配置的首选适配器 id（空=自动）
     */
    fun selectReadUrl(url: String?, preferredId: String? = null): WebAdapterSelection? {
        val candidates = current.filter { it.capabilities.supportsReadUrl }
        return choose(candidates, preferredId, url)
    }

    private fun choose(
        candidates: List<WebAccessAdapter>,
        preferredId: String?,
        url: String?
    ): WebAdapterSelection? {
        if (candidates.isEmpty()) return null
        val preferred = preferredId?.trim()?.takeIf { it.isNotEmpty() }?.let { id ->
            candidates.firstOrNull { it.id.equals(id, ignoreCase = true) }
        }
        if (preferred != null) {
            // 用户显式选择始终优先（由用户承担站点匹配责任），但站点不匹配时
            // 留下可诊断的 reason：日志不能把「首选越界」误报成「按站点匹配成功」。
            val matched = url == null || preferred.canReadUrl(url)
            return WebAdapterSelection(preferred, if (matched) "preferred" else "preferred-unmatched")
        }

        val applicable = if (url == null) candidates else candidates.filter { it.canReadUrl(url) }
        if (applicable.isEmpty()) return null
        val selected = applicable.maxWithOrNull(
            compareBy<WebAccessAdapter> { it.priority }
                .thenBy { if (it.id.startsWith("builtin:")) 0 else 1 }
                // 同优先级、同类型时按 id 稳定决胜：maxWithOrNull 在完全相等时返回列表里的第一个，
                // 那会让插件安装顺序再次隐式决定业务结果。
                .thenBy { it.id }
        ) ?: return null
        val reason = when {
            url == null -> "priority"
            selected.id.startsWith("builtin:") && candidates.size > applicable.size -> "fallback"
            !selected.id.startsWith("builtin:") -> "matched"
            else -> "priority"
        }
        return WebAdapterSelection(selected, reason)
    }

    /** 合并后的能力声明（用于诊断/系统提示）。 */
    fun capabilities(): WebCapabilities =
        current.fold(WebCapabilities.NONE) { acc, adapter -> acc.merge(adapter.capabilities) }

    companion object {
        val EMPTY = WebAccessRegistry(emptyList())
    }
}
