package com.mobileagent.model

import androidx.annotation.StringRes
import com.mobileagent.R
import com.mobileagent.model.Verbosity
import com.mobileagent.util.WireJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

@Serializable
data class StoredWorkspace(
    val uri: String,
    val name: String
)

/**
 * 本地（App 私有目录）工作区。[dirName] 为私有工作区根下的目录名，
 * 由 id 生成、不随显示名变化；内置目录不在列表中（用 id="" 表示）。
 */
@Serializable
data class LocalWorkspace(
    val id: String,
    val name: String,
    val dirName: String
)

/** 单个供应商的独立配置，切换供应商时各自保留。 */
@Serializable
data class ProviderConfig(
    val providerId: String,
    val apiKey: String = "",
    val baseUrl: String = "",
    val model: String = "",
    /** 该供应商拉取/勾选出的可用模型。 */
    val models: List<String> = emptyList(),
    /** 自定义显示名（空则用预设名）。 */
    val displayName: String = "",
    /** 是否启用（停用后不出现在可用模型里）。 */
    val enabled: Boolean = true,
    /** 自定义 API 路径（空=默认 /chat/completions）。 */
    val apiPath: String = "",
    /** 自定义请求头，多行 `Key: Value`。 */
    val extraHeaders: String = "",
    /**
     * 是否把思考过程（reasoning_content）回传给接口。
     *
     * 默认**关**：第三方兼容端点可能不认识 reasoning_content，由用户在供应商高级设置里显式打开。
     * 官方 DeepSeek Flash 端点由 Agent 协议适配层自动启用必需的思考回传。
     */
    val replayReasoning: Boolean = false,
    /** 插件供应商实现当前是否可用；由通用插件框架同步，不覆盖用户的 enabled 偏好。 */
    val pluginAvailable: Boolean = true,
    /** 生图接口独立 Base URL（留空则沿用主 baseUrl）。 */
    val imageBaseUrl: String = "",
    /** 生图接口路径（留空则默认 /images/generations）。 */
    val imageApiPath: String = "",
    /** 生视频接口独立 Base URL（留空则沿用主 baseUrl）。 */
    val videoBaseUrl: String = "",
    /** 生视频接口路径（留空则默认 /videos/generations）。 */
    val videoApiPath: String = "",
    /** 生视频异步结果查询路径模板（留空则沿用 <videoApiPath>/{id}；支持 {id} 占位）。 */
    val videoResultPath: String = ""
)

/** 思考强度，映射到 reasoning_effort。 */
enum class ThinkingLevel(
    @StringRes val labelRes: Int,
    @StringRes val descriptionRes: Int,
    val wireValue: String?
) {
    AUTO(R.string.thinking_auto, R.string.thinking_auto_desc, null),
    OFF(R.string.thinking_off, R.string.thinking_off_desc, "none"),
    LOW(R.string.thinking_low, R.string.thinking_low_desc, "low"),
    MEDIUM(R.string.thinking_medium, R.string.thinking_medium_desc, "medium"),
    HIGH(R.string.thinking_high, R.string.thinking_high_desc, "high"),
    MAX(R.string.thinking_max, R.string.thinking_max_desc, "max")
}

/**
 * 用户选择联网工具的传输方式。AUTO 保持兼容行为；显式原生模式会只声明供应商原生工具，
 * 因而本轮不会同时把本地函数、MCP、Skill 或插件工具交给模型。
 */
enum class ToolTransportPreference {
    AUTO,
    LOCAL_FUNCTIONS,
    PROVIDER_NATIVE;

    companion object {
        fun fromName(value: String?): ToolTransportPreference =
            entries.firstOrNull { it.name == value } ?: AUTO
    }
}

/** 语音转文字的引擎。 */
enum class SttEngine(@StringRes val labelRes: Int, @StringRes val descriptionRes: Int) {
    SYSTEM(R.string.stt_system, R.string.stt_system_desc),
    MODEL(R.string.stt_model, R.string.stt_model_desc)
}

data class AppSettings(
    val baseUrl: String = "https://api.openai.com/v1",
    val apiKey: String = "",
    val apiPath: String = "",
    val extraHeaders: String = "",
    val model: String = "gpt-4o-mini",
    // 各角色模型可保存 providerId@model；旧纯模型名仍沿用当前供应商；空=用对话模型。
    val quickModel: String = "",
    val translateModel: String = "",
    val ocrModel: String = "",
    val compressModel: String = "",
    /**
     * 任务级模型覆盖；键为任务角色（见 [ModelTask]），值为模型引用串
     * （`providerId@model` 或纯模型名）。
     *
     * 未设置的键 = 继承该角色默认槽位（title/memory → [quickModel]，
     * summary/plan → [compressModel]），解析见 [roleModelFor]。
     * 空 map = 行为与新增本字段前完全一致（向后兼容）：老用户在设置里什么都没配时，
     * 每个角色仍走各自的既有槽位。
     */
    val taskModelOverrides: Map<String, String> = emptyMap(),
    /**
     * 嵌入模型（P2-2 B）：记忆向量通道用的模型名（如 text-embedding-3-small）。
     * 空串 = 未启用向量通道：既不发嵌入请求，检索也只走词面。
     */
    val embeddingModel: String = "",
    val providerId: String = "openai",
    val providerConfigs: List<ProviderConfig> = emptyList(),
    val thinkingLevel: ThinkingLevel = ThinkingLevel.AUTO,
    /** 回复篇幅档位（简洁/默认/详细）；注入系统提示词的风格指令。默认由 [Defaults] 统一管理。 */
    val verbosity: Verbosity = Defaults.VERBOSITY,
    /** 执行节奏档位（全速/温和/慢速）；慢速档把活儿摊薄以降低 CPU 峰值与发热。 */
    val perfMode: PerfMode = PerfMode.FAST,
    val searchEnabled: Boolean = false,
    /**
     * 首选 Read URL 适配器 id（1.23.35 整合修复 R-03）；空 = 按能力/优先级自动选择。
     * 显式设置时优先于内置安全读取器，适用于插件专属认证站点。
     */
    val preferredReadUrlAdapter: String = "",
    /** 联网工具通道偏好；默认 AUTO 保留旧版本自动回退行为。 */
    val toolTransportPreference: ToolTransportPreference = ToolTransportPreference.AUTO,
    val temperature: Double = 0.7,
    /** 单次回复最大工具轮次；0=不限制。 */
    val maxToolRounds: Int = 0,
    val streamEnabled: Boolean = true,
    val enabledTools: Set<String> = emptySet(),
    val toolPermission: ToolPermission = ToolPermission.ALLOW,
    val workspaces: List<StoredWorkspace> = emptyList(),
    val activeWorkspaceUri: String = "",
    /** 用户创建的本地工作区（不含内置目录）。 */
    val localWorkspaces: List<LocalWorkspace> = emptyList(),
    /** 当前激活的本地工作区 id；空字符串 = 内置目录。 */
    val activeLocalWorkspaceId: String = "",
    val systemPrompt: String = "你是一个运行在手机上的 AI 助手，可以通过工具操作用户的工作区。",
    /** 当前激活的人设 id，-1 表示“默认助手”（用 systemPrompt）。 */
    val activePersonaId: Long = -1,
    /** 任务结束后自动整理记忆（默认开；可识别同义改写，会多一次轻量模型调用）。 */
    val autoMemory: Boolean = true,
    /**
     * 四项旁路能力（自动标题 / 记忆抽取 / 上下文压缩 / 任务规划）的开关表。
     *
     * 键用 `SidecarKind.key`（title / memory / summary / plan），见 `agent.sidecar.SidecarKind`；
     * 缺键的默认语义：title/summary/plan 视为启用，memory 缺键时沿用 [autoMemory]
     * （老用户没配过新键，不会凭空多出记忆抽取调用）。
     */
    val sidecarEnabled: Map<String, Boolean> = emptyMap(),
    /**
     * 四项旁路能力的提示词覆盖表，键同上。
     *
     * 空白值 = 用内置默认（`SidecarPrompts.Default`）。覆盖只作用于全局一份，不按助手区分：
     * 这些提示词只决定旁路任务的产出形态（标题长短、候选条数、摘要小节、步骤粒度）。
     */
    val sidecarPrompts: Map<String, String> = emptyMap(),
    /** 子代理专用模型（空=跟随当前对话模型）。 */
    val subAgentModel: String = "",
    /** 子代理可用工具（encodeToolSet 的 JSON；空=继承全局启用工具）。 */
    val subAgentTools: String = "",
    /** 子代理最大工具轮次（0=跟随全局）。 */
    val subAgentMaxRounds: Int = 0,
    /** 子代理并发上限（0=不限）。 */
    val subAgentConcurrency: Int = 4,
    /** 子代理角色模板（encodeSubAgentRoles 的 JSON；空=未配置角色）。 */
    val subAgentRoles: String = "",
    /**
     * 团队总 token 软预算（1.21.23 起可调）；0 = 不限（默认）。
     * 模型自己在 run_team 里传了更小的数时取小，见 TeamPolicy.resolveBudget。
     */
    val subAgentTeamBudget: Int = 0,
    /** 上下文过长时自动压缩历史（多一次便宜的模型调用）。 */
    val autoCompress: Boolean = true,
    /**
     * 模型上下文窗口（token）。0 = 未配置：压缩阈值沿用既有字符常量；
     * 配置后按窗口派生，见 [com.mobileagent.agent.TokenBudget.compressThresholdChars]。
     */
    val contextWindowTokens: Int = 0,
    /**
     * 用户自定义模型能力覆盖（1.23.34，3.2）：JSON 对象，键为模型 id（不区分大小写），
     * 值为部分能力字段（context_window / max_output_tokens / supports_vision 等，
     * 与 /models 元数据同名字段）。空 = 未配置。解析失败静默忽略，绝不影响请求。
     * 用户显式给出的字段优先级最高，不会被 Provider 元数据或内置目录覆盖。
     */
    val modelCapabilityOverrides: String = "",
    /**
     * 每日 token 预算上限（1.21.52）；0 = 不限（默认）。
     *
     * 超限后 AgentRunner 不再发起模型请求，直接给一条中文提示；判定见
     * [com.mobileagent.data.stats.BudgetPolicy]。默认 0 保证老用户升级后行为不变。
     */
    val dailyTokenLimit: Long = 0,
    /** 每会话 token 预算上限（1.21.52）；0 = 不限（默认）。 */
    val sessionTokenLimit: Long = 0,
    /**
     * 每日费用上限（美元，1.23.44）；0 = 不限（默认）。
     *
     * 与 token 上限互补：token 是供应商口径，费用才是用户真正在意的数字。
     * 折算依赖设置里的输入/输出单价，单价未填（0）时本上限不生效——
     * 与其用猜的单价拦人，不如不拦。
     */
    val dailyCostLimitUsd: Double = 0.0,
    /** 备用模型：主模型请求失败时自动改用它（支持 providerId@model；空=不降级）。 */
    val fallbackModel: String = "",
    /** 图像生成模型（支持 providerId@model；空=禁用 generate_image）。 */
    val imageModel: String = "",
    /** 视频生成模型（支持 providerId@model；空=禁用 generate_video）。 */
    val videoModel: String = "",
    /** run_shell 命令白名单（每行一条正则；空=不限制）。 */
    val shellAllowlist: String = "",
    /** 高危工具（run_shell / device）在全局「允许」下仍需逐次确认。默认开。 */
    val confirmHighRisk: Boolean = true,
    /**
     * 插件工具 schema 懒加载：开启后，plg_deep_* / plg_demo_* 这类批量演示/深度插件工具
     * 不再随每轮请求全量下发，只有被显式启用时才注入，降低固定段 token 占用。
     * 默认关闭以保持向后兼容（已启用这些插件的用户工具照常可用）。
     */
    val lazyPluginSchemas: Boolean = false,
    /**
     * 是否把宿主共享存储挂到容器的 /sdcard（默认开，向后兼容）。
     *
     * 关闭后 Linux 环境里的命令看不到宿主相册/下载等文件，可降低「模型被提示注入后
     * 借 shell 读取/篡改用户文件」的风险。设置页对该开关标明风险。
     */
    val mountSdcard: Boolean = true,
    /** Token 计费单价（USD / 1M tokens；0 = 未配置，费用卡显示「—」）。 */
    val inputPricePerM: Double = 0.0,
    val outputPricePerM: Double = 0.0,
    /** 把设备截屏作为图片发给模型（需模型支持视觉）。 */
    val deviceVision: Boolean = false,
    /** 优先使用 Root 通道（需设备已 root）。 */
    val rootChannel: Boolean = false,
    /** 语音转文字引擎。 */
    val voiceSttEngine: SttEngine = SttEngine.SYSTEM,
    /** 转写模型（空=未设置，模型转写时需要）。 */
    val sttModel: String = "",
    /** 收藏的模型（键为 providerId|model）。 */
    val favoriteModels: List<String> = emptyList(),
    /** GitHub 帐号访问令牌（PAT 或设备码流程换取；空=未登录）。 */
    val githubToken: String = "",
    /** 已登录的 GitHub 登录名（如 octocat）。 */
    val githubLogin: String = "",
    /** GitHub 显示名（可能为空）。 */
    val githubName: String = "",
    /** 设备码流程用的 OAuth App client_id（空=未配置，只影响设备码登录）。 */
    val githubClientId: String = "",
    /** 会话快捷提示词（UX Batch 2.3）：选中后插入输入框光标处，不直接发送。 */
    val quickPrompts: List<QuickPrompt> = emptyList(),
    /**
     * 网页脚本（P5）：browser_act 的 eval 开关。
     * 默认关——开启后 browser_act 才接受 eval 动作，可在页面里执行任意 JS；
     * 这是给模型的网页逃生口（登录、滚动加载、读隐藏字段），能力等同任意脚本，风险自担。
     */
    val browserEvalEnabled: Boolean = false,
    /** 记忆检索模板（encodeRecallPresets 的 JSON；1.19.3）。 */
    val recallPresets: String = "",
    /** 当前激活的模板 id；空 = 用 prefs 里的手动配置。 */
    val activeRecallPresetId: String = ""
) {
    /**
     * 当前模型供应商是否可发送请求。
     * 插件供应商使用插件自己的账号/凭证与上游地址，不依赖宿主的 apiKey/baseUrl；
     * 其可用性由通用插件注册表同步到当前 providerConfig.pluginAvailable。
     */
    val isConfigured: Boolean
        get() = if (isPluginProviderId(providerId)) {
            providerConfigs.firstOrNull { it.providerId == providerId }
                ?.let { it.enabled && it.pluginAvailable } == true
        } else {
            baseUrl.isNotBlank() &&
                (!ProviderPreset.byId(providerId).requiresApiKey || apiKey.isNotBlank())
        }
}

/**
 * 一条会话快捷提示词（UX Batch 2.3）。
 *
 * @param title 面板里显示的名字
 * @param body 插入输入框的正文
 */
@Serializable
data class QuickPrompt(
    val title: String = "",
    val body: String = ""
) {
    val isUsable: Boolean get() = body.isNotBlank()
}

/** 快捷提示词的列表序列化器（DataStore 里以 JSON 字符串存储）。 */
private val quickPromptListSerializer = ListSerializer(QuickPrompt.serializer())

/**
 * 把快捷提示词列表编码成 DataStore 用的 JSON 字符串。
 * 空列表编码成空串，省得存一个 "[]" 还得区分「没配过」与「配了空列表」。
 */
fun encodeQuickPrompts(prompts: List<QuickPrompt>): String =
    if (prompts.isEmpty()) "" else personaJson.encodeToString(quickPromptListSerializer, prompts)

/** 解析快捷提示词；坏 JSON / 结构不符一律退回空列表，不能让设置页整体崩掉。 */
fun decodeQuickPrompts(raw: String?): List<QuickPrompt> {
    if (raw.isNullOrBlank()) return emptyList()
    return runCatching { personaJson.decodeFromString(quickPromptListSerializer, raw) }
        .getOrDefault(emptyList())
        .filter { it.isUsable }
}

/** 去掉标题为空或正文为空、以及完全重复的条目（用户手输容易录进重复项）。 */
fun normalizeQuickPrompts(prompts: List<QuickPrompt>): List<QuickPrompt> =
    prompts.filter { it.isUsable }.distinctBy { it.body.trim() }

/**
 * 四项旁路能力的开关表序列化（P2 第 1 步）。
 *
 * 与 [encodeQuickPrompts] 同一套做法：DataStore 里存 JSON 字符串，不进 Room、不迁移。
 * 键是 `SidecarKind.key`（title/memory/summary/plan），值是布尔。
 * **空 map 编码成空串**：与「没配过」同形，读取侧按「缺键 = 开启」处理。
 */
private val sidecarEnabledSerializer = MapSerializer(String.serializer(), Boolean.serializer())

/** 旁路能力提示词覆盖表的序列化；空 map 同样编码成空串。 */
private val sidecarPromptSerializer = MapSerializer(String.serializer(), String.serializer())

/** 把旁路开关表编码成 DataStore 用的 JSON 串（丢空键）。 */
fun encodeSidecarEnabled(value: Map<String, Boolean>): String {
    val cleaned = value.entries
        .mapNotNull { entry -> entry.key.trim().takeIf { it.isNotEmpty() }?.let { it to entry.value } }
        .toMap()
    return if (cleaned.isEmpty()) "" else personaJson.encodeToString(sidecarEnabledSerializer, cleaned)
}

/** 解析旁路开关表；坏 JSON 一律退回空 map（= 全部开启），不能让设置页整体崩掉。 */
fun decodeSidecarEnabled(raw: String?): Map<String, Boolean> {
    if (raw.isNullOrBlank()) return emptyMap()
    return runCatching { personaJson.decodeFromString(sidecarEnabledSerializer, raw) }
        .getOrDefault(emptyMap())
        .mapKeys { (key, _) -> key.trim() }
        .filterKeys { it.isNotEmpty() }
}

/**
 * 把旁路提示词覆盖表编码成 JSON 串。
 *
 * 空白值直接丢掉：覆盖语义里「空白 = 用内置默认」，落盘保留空串只会多一种等价空态。
 */
fun encodeSidecarPrompts(value: Map<String, String>): String {
    val cleaned = value.entries.mapNotNull { entry ->
        val key = entry.key.trim()
        val text = entry.value
        if (key.isEmpty() || text.isBlank()) null else key to text
    }.toMap()
    return if (cleaned.isEmpty()) "" else personaJson.encodeToString(sidecarPromptSerializer, cleaned)
}

/** 解析旁路提示词覆盖表；坏 JSON 退回空 map（= 全部用内置默认）。原文保留，不 trim 用户正文。 */
fun decodeSidecarPrompts(raw: String?): Map<String, String> {
    if (raw.isNullOrBlank()) return emptyMap()
    return runCatching { personaJson.decodeFromString(sidecarPromptSerializer, raw) }
        .getOrDefault(emptyMap())
        .mapKeys { (key, _) -> key.trim() }
        .filter { (key, text) -> key.isNotEmpty() && text.isNotBlank() }
}

/**
 * 记忆检索配置的序列化（1.19.0）。
 *
 * 存 prefs 而不是 Room 表：这是「怎么取」的策略，不是记忆内容本身，
 * 不进数据库就不用迁移、也不进备份的数据语义里。
 */
@Serializable
data class MemoryRecallPrefs(
    val categoryOrder: List<String> = emptyList(),
    val triggers: Map<String, List<String>> = emptyMap(),
    val topK: Int = 8,
    val perCategoryQuota: Int = 3
)

private val memoryTriggerMapSerializer =
    MapSerializer(String.serializer(), ListSerializer(String.serializer()))

fun encodeMemoryCategoryOrder(order: List<String>): String =
    if (order.isEmpty()) "" else personaJson.encodeToString(ListSerializer(String.serializer()), order)

fun decodeMemoryCategoryOrder(raw: String?): List<String> {
    if (raw.isNullOrBlank()) return emptyList()
    return runCatching {
        personaJson.decodeFromString(ListSerializer(String.serializer()), raw)
    }.getOrDefault(emptyList()).map { it.trim() }.filter { it.isNotEmpty() }
}

fun encodeMemoryTriggers(triggers: Map<String, List<String>>): String =
    if (triggers.isEmpty()) "" else personaJson.encodeToString(memoryTriggerMapSerializer, triggers)

fun decodeMemoryTriggers(raw: String?): Map<String, List<String>> {
    if (raw.isNullOrBlank()) return emptyMap()
    return runCatching {
        personaJson.decodeFromString(memoryTriggerMapSerializer, raw)
    }.getOrDefault(emptyMap())
        .mapValues { (_, words) -> words.map { it.trim() }.filter { it.isNotEmpty() } }
        .filterValues { it.isNotEmpty() }
}

/**
 * 快速开始默认供应商（UX Batch 1.5；1.23.35 改为 DeepSeek Flash 优先）。
 *
 * 冷启动时若用户从未配过任何供应商（既没有 apiKey 也没有 providerConfigs，
 * 且 provider_id 未落库），就预置一份「开箱即用」的配置，避免首启就被 API Key 报错挡住：
 *  - 首选 DeepSeek，默认模型 `deepseek-flash`（任务书 3.2）；
 *  - DeepSeek 预设不可用时退到第一个可用预设。
 *
 * 已配过或显式选择过供应商的用户原样返回，绝不用默认值覆盖用户数据；
 * 用户已保存的模型/风格偏好也不在这里改写。
 *
 * @param isNewUser 仅当持久化层确认「provider_id 未落库」时为 true。默认 true 仅为兼容
 *   既有纯函数调用方；生产路径必须传入真实判定结果。
 */
fun applyQuickStartDefaults(settings: AppSettings, isNewUser: Boolean = true): AppSettings {
    if (!isNewUser) return settings
    val hasAnyCredential = settings.apiKey.isNotBlank() ||
        settings.providerConfigs.any { it.apiKey.isNotBlank() || it.baseUrl.isNotBlank() }
    if (hasAnyCredential) return settings
    return DefaultModelPolicy.applyNewUserDefaults(settings)
}

data class ModelOption(
    val providerId: String,
    val providerName: String,
    val model: String
)

/**
 * 当前供应商是否回传思考过程。
 *
 * 取值口径与 [availableModels] 一致：开关是**条目级**的，不在全局槽位里。
 * 找不到条目时按关处理——宁可少发字段，也不要向不认识它的端点投毒。
 */
fun replayReasoningFor(settings: AppSettings): Boolean =
    settings.providerConfigs
        .firstOrNull { it.providerId == settings.providerId }
        ?.replayReasoning
        ?: false

/** 已配置（有 Key，或插件供应商已启用）供应商下可用的模型列表。 */
fun availableModels(settings: AppSettings): List<ModelOption> {
    val configs = LinkedHashMap<String, ProviderConfig>()
    // 插件供应商不需要 apiKey（账号在插件里）；其余仍要求有 Key，避免空 Key 预设混进浮层。
    settings.providerConfigs
        .filter {
            it.enabled && (if (isPluginProviderId(it.providerId)) {
                it.pluginAvailable
            } else {
                it.apiKey.isNotBlank()
            })
        }
        .forEach { configs[it.providerId] = it }
    // 当前供应商的 Key 存在全局字段里，单独并入。
    // 必须在已有条目上盖槽位字段（mergeProviderConfig），不能整只重建：
    // 重建会把 displayName 清空，自建供应商在浮层里就退回预设名「自定义」。
    // 但该供应商在自己的条目里被显式停用（enabled=false）时不并入——否则停用的供应商
    // 仍会借全局槽位的 Key 混进浮层，用户停不掉它。
    val currentConfig = settings.providerConfigs.firstOrNull { it.providerId == settings.providerId }
    val currentUsable = if (isPluginProviderId(settings.providerId)) {
        currentConfig?.let { it.enabled && it.pluginAvailable } == true
    } else {
        settings.apiKey.isNotBlank() && currentConfig?.enabled != false
    }
    if (currentUsable) {
        val existing = configs[settings.providerId]
        configs[settings.providerId] = if (isPluginProviderId(settings.providerId)) {
            existing ?: ProviderConfig(providerId = settings.providerId, model = settings.model)
        } else {
            mergeProviderConfig(
                existing ?: ProviderConfig(providerId = settings.providerId),
                settings
            )
        }
    }
    return configs.values.flatMap { cfg ->
        val preset = ProviderPreset.byId(cfg.providerId)
        val name = cfg.displayName.takeIf { it.isNotBlank() }
            ?: preset.displayName.ifBlank { cfg.providerId }
        val models = cfg.models.ifEmpty {
            listOf(cfg.model.ifBlank { preset.defaultModel }).filter { it.isNotBlank() }
        }
        models.map { ModelOption(cfg.providerId, name, it) }
    }
}

private val personaJson = WireJson.parsing

fun encodeToolSet(set: Set<String>): String =
    personaJson.encodeToString(ListSerializer(String.serializer()), set.toList())

fun decodeToolSet(raw: String?): Set<String>? {
    if (raw.isNullOrBlank()) return null
    return runCatching {
        personaJson.decodeFromString(ListSerializer(String.serializer()), raw).toSet()
    }.getOrNull()
}

/** 把助手（可空）的覆盖项合并到底层设置上。 */
fun PersonaEntity?.mergeInto(base: AppSettings): AppSettings {
    if (this == null) return base
    return base.copy(
        model = model?.takeIf { it.isNotBlank() } ?: base.model,
        temperature = temperature ?: base.temperature,
        streamEnabled = streamEnabled ?: base.streamEnabled,
        maxToolRounds = maxToolRounds ?: base.maxToolRounds,
        thinkingLevel = thinkingLevel
            ?.let { runCatching { ThinkingLevel.valueOf(it) }.getOrNull() }
            ?: base.thinkingLevel,
        subAgentModel = subAgentModel ?: base.subAgentModel,
        subAgentTools = subAgentToolsJson ?: base.subAgentTools,
        subAgentMaxRounds = subAgentMaxRounds ?: base.subAgentMaxRounds
    )
}

/** 将助手（可空）的覆盖项（含工具集）应用到全局设置，得到该助手实际生效的设置。 */
fun effectiveSettings(base: AppSettings, persona: PersonaEntity?): AppSettings =
    persona.mergeInto(base).copy(enabledTools = persona.effectiveTools(base.enabledTools))

/**
 * 工具集差集：`added = after - before`，`removed = before - after`。
 *
 * 用途：把「读旧值 → 整体写回」改成 `addEnabledTools` / `removeEnabledTools` 两组原子增删，
 * 这样并发的另一次改动（例如插件刷新同时启用工具）不会被整份覆盖掉。
 */
fun toolSetDelta(before: Set<String>, after: Set<String>): Pair<Set<String>, Set<String>> =
    (after - before) to (before - after)

/** 助手启用的工具集；未设置时用全局。 */
fun PersonaEntity?.effectiveTools(base: Set<String>): Set<String> {
    if (this == null) return base
    val raw = enabledToolsJson ?: return base
    return decodeToolSet(raw) ?: base
}

enum class ToolPermission(@StringRes val labelRes: Int, @StringRes val descriptionRes: Int) {
    ALLOW(R.string.perm_allow, R.string.perm_allow_desc),
    ASK(R.string.perm_ask, R.string.perm_ask_desc),
    DENY(R.string.perm_deny, R.string.perm_deny_desc);
}
