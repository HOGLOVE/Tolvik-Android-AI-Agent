package com.mobileagent.model

import kotlinx.serialization.Serializable

/**
 * 供应商「全局槽位」：设置里只有一份 apiKey / baseUrl / apiPath / extraHeaders / model，
 * 切换供应商时必须整份切换。以前是逐键写 DataStore，会短暂出现
 * 「providerId 已是新供应商、baseUrl 还是旧供应商」的中间态，界面读到就会把上一个
 * 供应商的地址当成这个供应商的值，一保存就串到别的供应商上。
 */
data class ProviderSlot(
    val providerId: String,
    val apiKey: String = "",
    val baseUrl: String = "",
    val apiPath: String = "",
    val extraHeaders: String = "",
    val model: String = "",
    /**
     * 允许走明文 `http://` 的主机白名单（小写、去重、不带端口）。
     *
     * 语义是「当前生效的那一份」：全局只有一个槽位在生效，所以它就是当前供应商的列表。
     * 落库落在 provider_configs 的 JSON 里（见 [StoredProviderConfig]），
     * 不放这里单独存——主机列表和 baseUrl 属于同一份供应商配置，拆两个键会出现
     * 「换了供应商、白名单还是上一家」的串台。
     */
    val allowCleartextHosts: List<String> = emptyList()
)

/**
 * provider_configs 的落库形态：与运行时条目 [ProviderConfig] 一一对应，多一个
 * [allowCleartextHosts]。
 *
 * 为什么要单独一个类：`ProviderConfig` 定义在 AppSettings.kt，而「允许明文的主机」
 * 是随供应商走的配置项，只能落在同一份 JSON 里。
 * 两边字段名保持完全一致，所以旧数据（没有 allowCleartextHosts）解码时走默认空表、
 * 新数据被旧版本读到也只是多一个被 ignoreUnknownKeys 忽略的键——双向兼容。
 */
@Serializable
data class StoredProviderConfig(
    val providerId: String,
    val apiKey: String = "",
    val baseUrl: String = "",
    val model: String = "",
    val models: List<String> = emptyList(),
    val displayName: String = "",
    val enabled: Boolean = true,
    val apiPath: String = "",
    val extraHeaders: String = "",
    val replayReasoning: Boolean = false,
    /** 插件供应商当前是否可用；缺省 false，旧版插件条目需等待框架确认插件已加载。 */
    val pluginAvailable: Boolean = false,
    /** 允许明文 `http://` 的主机（空表 = 只允许 HTTPS，这是默认）。 */
    val allowCleartextHosts: List<String> = emptyList(),
    val imageBaseUrl: String = "",
    val imageApiPath: String = "",
    val videoBaseUrl: String = "",
    val videoApiPath: String = "",
    val videoResultPath: String = ""
)

/** 落库形态 → 运行时条目（明文白名单只在拦截器与设置页用，不进 [ProviderConfig]）。 */
fun StoredProviderConfig.toProviderConfig(): ProviderConfig = ProviderConfig(
    providerId = providerId,
    apiKey = apiKey,
    baseUrl = baseUrl,
    model = model,
    models = models,
    displayName = displayName,
    enabled = enabled,
    apiPath = apiPath,
    extraHeaders = extraHeaders,
    replayReasoning = replayReasoning,
    pluginAvailable = pluginAvailable,
    imageBaseUrl = imageBaseUrl,
    imageApiPath = imageApiPath,
    videoBaseUrl = videoBaseUrl,
    videoApiPath = videoApiPath,
    videoResultPath = videoResultPath
)

/**
 * 运行时条目 → 落库形态。
 *
 * [allowCleartextHosts] 必须由调用方从**旧 JSON** 里带过来：整表重写（保存供应商、
 * 切换供应商都会走这里）时如果按默认空表写，用户配好的白名单会被静默清掉。
 */
fun ProviderConfig.toStoredProviderConfig(
    allowCleartextHosts: List<String> = emptyList()
): StoredProviderConfig = StoredProviderConfig(
    providerId = providerId,
    apiKey = apiKey,
    baseUrl = baseUrl,
    model = model,
    models = models,
    displayName = displayName,
    enabled = enabled,
    apiPath = apiPath,
    extraHeaders = extraHeaders,
    replayReasoning = replayReasoning,
    pluginAvailable = pluginAvailable,
    allowCleartextHosts = normalizeCleartextHosts(allowCleartextHosts),
    imageBaseUrl = imageBaseUrl,
    imageApiPath = imageApiPath,
    videoBaseUrl = videoBaseUrl,
    videoApiPath = videoApiPath,
    videoResultPath = videoResultPath
)

/**
 * 解析设置页的输入框：逗号、分号、换行、空格都当分隔符（用户复制粘贴整串 URL 也常见）。
 * 结果统一走 [normalizeCleartextHosts]：trim、去空、转小写、去重（保留输入顺序）。
 */
fun parseCleartextHosts(text: String): List<String> =
    normalizeCleartextHosts(text.split(',', ';', '\n', '\r', '\t', ' '))

/** 规范主机列表：trim、去空、转小写、去重（LinkedHashSet 保序，界面回显不会乱跳）。 */
fun normalizeCleartextHosts(raw: Collection<String>): List<String> {
    val out = LinkedHashSet<String>()
    raw.forEach { entry ->
        val host = entry.trim().lowercase()
        if (host.isNotEmpty()) out.add(host)
    }
    return out.toList()
}

/** 供应商详情页的草稿（文本框内容），保存/离开时一次性提交。 */
data class ProviderDraft(
    val apiKey: String = "",
    val baseUrl: String = "",
    val displayName: String = "",
    val apiPath: String = "",
    val extraHeaders: String = "",
    val imageBaseUrl: String = "",
    val imageApiPath: String = "",
    val videoBaseUrl: String = "",
    val videoApiPath: String = "",
    val videoResultPath: String = ""
)

/**
 * 详情页离页提交用的草稿快照：providerId 与草稿值绑定在同一个对象上。
 *
 * 不能用 rememberUpdatedState 代替：它的 State 跨 providerId 复用，providerId 变化的那次
 * 重组会先把 value 刷成新供应商的草稿，随后旧 DisposableEffect 的 onDispose 仍按旧
 * ownerId 提交，就把新供应商的 displayName / apiKey / baseUrl 写进上一家条目
 * （models 不在草稿里，模型列表保持不变）。这里让快照对象随 providerId 重建，
 * 旧 effect 闭包持有旧对象，读到的永远是旧供应商自己的草稿。
 */
class ProviderDraftSnapshot(
    val providerId: String,
    initial: ProviderDraft
) {
    var draft: ProviderDraft = initial
}

/**
 * 把详情页草稿整份写回**它所属的**供应商条目，不碰其它条目、也不碰全局槽位。
 *
 * 为什么必须显式带 providerId：草稿是在用户切换当前供应商之后才提交的（离页 onDispose），
 * 提交那一刻的全局 providerId 已经指向另一家。若按「当前供应商」定位，就会把本页草稿
 * （含 displayName / apiKey / baseUrl）写进新选中的那家——表现为插件供应商显示名变成
 * 上一家自定义供应商的名，且 Key/BaseUrl 一并串位。这里用调用方冻结的 ownerId 定位，
 * 与当前槽位无关，普通/自建/插件三类供应商一视同仁。
 */
fun applyProviderDraft(
    configs: List<ProviderConfig>,
    providerId: String,
    draft: ProviderDraft
): List<ProviderConfig> {
    val list = configs.toMutableList()
    val index = list.indexOfFirst { it.providerId == providerId }
    val base = if (index >= 0) list[index] else ProviderConfig(providerId)
    val updated = base.copy(
        apiKey = sanitizeApiKeyField(draft.apiKey),
        baseUrl = sanitizeDraftField(draft.baseUrl),
        displayName = draft.displayName,
        apiPath = sanitizeDraftField(draft.apiPath),
        extraHeaders = draft.extraHeaders,
        imageBaseUrl = sanitizeDraftField(draft.imageBaseUrl),
        imageApiPath = sanitizeDraftField(draft.imageApiPath),
        videoBaseUrl = sanitizeDraftField(draft.videoBaseUrl),
        videoApiPath = sanitizeDraftField(draft.videoApiPath),
        videoResultPath = sanitizeDraftField(draft.videoResultPath)
    )
    if (index >= 0) list[index] = updated else list.add(updated)
    return list
}

/**
 * 算出切到 [providerId] 时应写入全局槽位的整份值：
 * 有该供应商的历史配置且 baseUrl / model 非空就用历史值，否则回落到预设默认值。
 *
 * 1.23.35：模型解析走 [DefaultModelPolicy.resolveModel]——该供应商已拉取模型目录、
 * 但目录里没有预设默认模型时，使用目录中真实存在的第一个模型，绝不把无效 ID 发给接口。
 */
fun resolveProviderSlot(
    configs: List<ProviderConfig>,
    providerId: String,
    allowCleartextHosts: List<String> = emptyList()
): ProviderSlot {
    val preset = ProviderPreset.byId(providerId)
    val target = configs.firstOrNull { it.providerId == providerId }
    val model = DefaultModelPolicy.resolveModel(
        providerId = providerId,
        savedModel = target?.model,
        models = target?.models.orEmpty()
    )
    return ProviderSlot(
        providerId = providerId,
        apiKey = target?.apiKey ?: "",
        baseUrl = target?.baseUrl?.takeIf { it.isNotBlank() } ?: preset.baseUrl,
        apiPath = target?.apiPath ?: "",
        extraHeaders = target?.extraHeaders ?: "",
        model = model.ifBlank { preset.defaultModel },
        // ProviderConfig 里没有这个字段（定义在 AppSettings.kt），只能由调用方从
        // provider_configs 的落库形态里取出来传进来；缺省空表 = 只允许 HTTPS。
        allowCleartextHosts = normalizeCleartextHosts(allowCleartextHosts)
    )
}

/**
 * 把全局槽位写回「当前供应商」的配置条目，返回新列表（不修改入参）。
 * 保留该条目原有的 models / displayName / enabled，只覆盖五个槽位字段。
 */
fun saveCurrentProviderInto(
    configs: List<ProviderConfig>,
    current: AppSettings
): List<ProviderConfig> {
    val existing = configs.firstOrNull { it.providerId == current.providerId }
    // 基于旧条目 copy，保留所有不在全局槽位里的条目级字段（models / displayName / enabled /
    // replayReasoning / pluginAvailable / 生图生视频端点），防止切换供应商时静默清零。
    val saved = (existing ?: ProviderConfig(providerId = current.providerId)).copy(
        apiKey = current.apiKey,
        baseUrl = current.baseUrl,
        model = current.model,
        apiPath = current.apiPath,
        extraHeaders = current.extraHeaders
    )
    val list = configs.toMutableList()
    val index = list.indexOfFirst { it.providerId == current.providerId }
    if (index >= 0) list[index] = saved else list.add(saved)
    return list
}

/**
 * 以 [base] 条目为底，盖上全局槽位的五个字段。
 * 旧写法只盖 apiKey / baseUrl / model，高级设置页改过的 apiPath / extraHeaders
 * 在保存时不落进条目，切走再切回就被条目里的旧值盖回去（表现为「改了又变」）。
 */
fun mergeProviderConfig(base: ProviderConfig, current: AppSettings): ProviderConfig = base.copy(
    apiKey = current.apiKey,
    baseUrl = current.baseUrl,
    apiPath = current.apiPath,
    extraHeaders = current.extraHeaders,
    model = current.model
)

/**
 * 把模型清单写到明确指定的供应商，保留该供应商其它配置。
 * 异步拉取结束或用户保存勾选时，当前供应商可能已经切换，不能改用全局槽位的 id。
 *
 * [current] 非空且 id 匹配时，先把全局槽位的 apiKey/baseUrl/apiPath/extraHeaders/model
 * 并进条目（[mergeProviderConfig]）再写模型清单：详情页里刚编辑、还没落库的字段
 * 只存在于槽位，只 copy(models) 会把条目里的旧值留着，切走再切回就「改了又变」。
 */
fun saveProviderModelsInto(
    configs: List<ProviderConfig>,
    providerId: String,
    models: List<String>,
    modelOverride: String? = null,
    current: AppSettings? = null
): List<ProviderConfig> {
    val list = configs.toMutableList()
    val index = list.indexOfFirst { it.providerId == providerId }
    val stored = if (index >= 0) list[index] else ProviderConfig(providerId)
    val base = if (current != null && current.providerId == providerId) {
        mergeProviderConfig(stored, current)
    } else {
        stored
    }
    val updated = base.copy(models = models, model = modelOverride ?: base.model)
    if (index >= 0) list[index] = updated else list.add(updated)
    return list
}

/**
 * 在 [providerId] 下选中 [model] 后，把该模型名写回它的配置条目
 * （保留 displayName / enabled / models，只换 model）。返回新列表，不修改入参。
 *
 * 为什么必须写回条目：槽位里的 model 是「当前生效值」，条目里的 model 是「这家供应商
 * 上次用的模型」。只写槽位的话，下次 switchProviderSlot 会用条目里的旧模型名盖回槽位，
 * 于是请求带着用户没选过的模型名发出去——表现就是「Key 没问题但用不了」（401/404）。
 */
fun selectModelInto(
    configs: List<ProviderConfig>,
    providerId: String,
    model: String
): List<ProviderConfig> {
    val id = providerId.trim()
    val name = model.trim()
    if (id.isEmpty() || name.isEmpty()) return configs
    val list = configs.toMutableList()
    val index = list.indexOfFirst { it.providerId == id }
    if (index >= 0) {
        list[index] = list[index].copy(model = name)
    } else {
        list.add(ProviderConfig(providerId = id, model = name))
    }
    return list
}

/**
 * 按 [providerId] 定位并改写该供应商条目（不碰其它条目）。
 *
 * [current] 非空且 id 匹配时，先把全局槽位并进条目（[mergeProviderConfig]）再改写，
 * 保持「详情页编辑即时生效」的原语义；对**非当前**供应商不能做这一步，
 * 否则会把当前供应商的 apiKey/baseUrl 写进别的条目（串台）。
 */
fun upsertProviderConfig(
    configs: List<ProviderConfig>,
    providerId: String,
    current: AppSettings?,
    transform: (ProviderConfig) -> ProviderConfig
): List<ProviderConfig> {
    val list = configs.toMutableList()
    val index = list.indexOfFirst { it.providerId == providerId }
    val stored = if (index >= 0) list[index] else ProviderConfig(providerId)
    val base = if (current != null && current.providerId == providerId) {
        mergeProviderConfig(stored, current)
    } else {
        stored
    }
    val updated = transform(base)
    if (index >= 0) list[index] = updated else list.add(updated)
    return list
}

/** 详情页草稿的初始值：优先该供应商自己的条目，条目缺失/为空时回落到全局槽位。 */
fun initialProviderDraft(config: ProviderConfig?, settings: AppSettings): ProviderDraft =
    initialProviderDraft(config, settings, settings.providerId)

/**
 * 按指定 [providerId] 取详情页草稿初值。
 *
 * 只有目标就是当前供应商时才允许回落全局槽位（槽位是它的生效值）；正在看别家时
 * 槽位属于另一家供应商，回落会把当前供应商的 Key/BaseUrl 显示到这一页。
 */
fun initialProviderDraft(config: ProviderConfig?, settings: AppSettings, providerId: String): ProviderDraft {
    val useSlot = providerId == settings.providerId
    return ProviderDraft(
        apiKey = config?.apiKey?.takeIf { it.isNotBlank() } ?: if (useSlot) settings.apiKey else "",
        baseUrl = config?.baseUrl?.takeIf { it.isNotBlank() } ?: if (useSlot) settings.baseUrl else "",
        displayName = config?.displayName ?: "",
        apiPath = config?.apiPath ?: if (useSlot) settings.apiPath else "",
        extraHeaders = config?.extraHeaders ?: if (useSlot) settings.extraHeaders else "",
        imageBaseUrl = config?.imageBaseUrl ?: "",
        imageApiPath = config?.imageApiPath ?: "",
        videoBaseUrl = config?.videoBaseUrl ?: "",
        videoApiPath = config?.videoApiPath ?: "",
        videoResultPath = config?.videoResultPath?.takeIf { it.isNotBlank() }
            ?: if (config?.videoBaseUrl?.isNotBlank() == true) "" else ProviderPreset.byId(providerId).videoResultPath
    )
}

/**
 * 详情页标题下的「当前使用 / 未使用」判定。
 * 自建供应商的 id 是 `custom:…`，而 [ProviderPreset.byId] 只能回落到 `custom` 预设，
 * 直接比 id 会把正在使用的自建供应商误标成「未使用」。
 */
fun isProviderInUse(currentProviderId: String, presetId: String): Boolean =
    ProviderPreset.byId(currentProviderId).id == presetId

private fun sanitizeDraftField(value: String): String =
    value.replace("\r", "")
        .replace("\n", "")
        .replace("\t", "")
        .replace("\u200B", "")
        .replace("\u200C", "")
        .replace("\u200D", "")
        .replace("\uFEFF", "")
        .trim()

/** 清洗草稿里的 API Key：去空白、去零宽字符、剥离误粘的 Bearer 前缀。 */
internal fun sanitizeApiKeyField(value: String): String {
    if (value.isEmpty()) return value
    val trimmed = value.trim()
    val body = if (
        trimmed.length >= 7 &&
        trimmed.substring(0, 6).equals("bearer", ignoreCase = true) &&
        trimmed[6].isWhitespace()
    ) {
        trimmed.substring(6)
    } else {
        value
    }
    val cleaned = StringBuilder(body.length)
    for (ch in body) {
        when (ch) {
            '\u200B', '\u200C', '\u200D', '\uFEFF' -> Unit
            else -> if (!ch.isWhitespace()) cleaned.append(ch)
        }
    }
    return cleaned.toString()
}

/** 检测 API Key 清洗后是否仍含非 ASCII 可见字符，用于界面保存前即时提示。 */
internal fun hasInvalidApiKeyChars(value: String): Boolean =
    sanitizeApiKeyField(value).any { ch -> ch.code < 0x21 || ch.code > 0x7E }
