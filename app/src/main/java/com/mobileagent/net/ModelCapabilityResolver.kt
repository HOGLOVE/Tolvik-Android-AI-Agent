package com.mobileagent.net

import com.mobileagent.model.AppSettings
import com.mobileagent.util.WireJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 模型元数据来源（1.23.34，任务书 3.2）。
 *
 * 优先级固定为 USER > PROVIDER > CATALOG > DEFAULT，逐字段独立解析：
 * - USER：用户显式配置（设置页上下文窗口、[AppSettings.modelCapabilityOverrides]）。
 *   用户给出的字段永远不被自动覆盖；未给出的字段不构成「用户来源」。
 * - PROVIDER：/models 返回并经 [ModelCapabilitiesCache] 合并缓存的模型自身元数据。
 * - CATALOG：项目内置模型目录 [ModelCatalog]（数据表，不是执行链路里的模型名特判）。
 * - DEFAULT：通用安全默认。null 表示「未知」，调用方必须走保守路径，不得视为 false/0 生效值。
 *
 * 冲突规则：高优先级来源**提供了该字段**才胜出；缺失字段不覆盖低优先级的有效值。
 * 每个字段的最终来源记录在 [ResolvedModelCapabilities.sources]，可解释、可测试。
 */
enum class CapabilitySource { USER, PROVIDER, CATALOG, DEFAULT }

/** 一次解析的结果：最终能力值 + 每字段来源。纯值对象，模型切换后重新解析即天然失效。 */
data class ResolvedModelCapabilities(
    /** 实际发送给接口的原始模型 id（别名不改写请求）。 */
    val modelId: String,
    /** 目录/别名归一化后的规范 id；未命中目录时为归一化的原始 id。 */
    val canonicalId: String,
    val capabilities: ModelCapabilities,
    val sources: Map<String, CapabilitySource>
) {
    fun sourceOf(field: String): CapabilitySource = sources[field] ?: CapabilitySource.DEFAULT

    /** 逐字段来源摘要（请求追踪 budget_sources 用）：只含字段名与来源标签。 */
    fun sourceSummary(): String = sources.entries
        .sortedBy { it.key }
        .joinToString(",") { (field, source) -> "$field=${source.name.lowercase()}" }

    /** 可观测性（3.6）：一行解释最终值来自哪里；不含 Key/认证头/聊天内容。 */
    fun explain(): String = buildString {
        append("model=").append(modelId)
        if (canonicalId != modelId.trim().lowercase()) append(" canonical=").append(canonicalId)
        append(" window=").append(capabilities.contextWindowTokens ?: "unknown")
        append("(").append(sourceOf(FIELD_CONTEXT_WINDOW).name.lowercase()).append(")")
        append(" max_output=").append(capabilities.maxOutputTokens ?: "unknown")
        append("(").append(sourceOf(FIELD_MAX_OUTPUT).name.lowercase()).append(")")
        FLAG_FIELDS.forEach { field ->
            val value = flagValue(field) ?: return@forEach
            append(" ").append(field).append("=").append(value)
            append("(").append(sourceOf(field).name.lowercase()).append(")")
        }
        if (capabilities.inputModalities.isNotEmpty()) {
            append(" input_modalities=").append(capabilities.inputModalities.joinToString("/"))
            append("(").append(sourceOf(FIELD_INPUT_MODALITIES).name.lowercase()).append(")")
        }
        if (capabilities.supportedEfforts.isNotEmpty()) {
            append(" efforts=").append(capabilities.supportedEfforts.joinToString("/"))
            append("(").append(sourceOf(FIELD_EFFORT_LEVELS).name.lowercase()).append(")")
        }
    }

    private fun flagValue(field: String): Boolean? = when (field) {
        FIELD_SUPPORTS_STREAMING -> capabilities.supportsStreaming
        FIELD_SUPPORTS_TOOLS -> capabilities.supportsTools
        FIELD_SUPPORTS_PARALLEL_TOOLS -> capabilities.supportsParallelTools
        FIELD_SUPPORTS_VISION -> capabilities.supportsVision
        FIELD_SUPPORTS_REASONING -> capabilities.supportsReasoning
        FIELD_SUPPORTS_JSON_MODE -> capabilities.supportsJsonMode
        else -> null
    }

    companion object {
        const val FIELD_CONTEXT_WINDOW = "context_window"
        const val FIELD_MAX_OUTPUT = "max_output_tokens"
        const val FIELD_SUPPORTS_STREAMING = "supports_streaming"
        const val FIELD_SUPPORTS_TOOLS = "supports_tools"
        const val FIELD_SUPPORTS_PARALLEL_TOOLS = "supports_parallel_tools"
        const val FIELD_SUPPORTS_VISION = "supports_vision"
        const val FIELD_SUPPORTS_REASONING = "supports_reasoning"
        const val FIELD_SUPPORTS_JSON_MODE = "supports_json_mode"
        const val FIELD_EFFORT_LEVELS = "reasoning_effort_levels"
        const val FIELD_DEFAULT_EFFORT = "default_effort"
        const val FIELD_INPUT_MODALITIES = "supports_input_modalities"
        const val FIELD_OUTPUT_MODALITIES = "supports_output_modalities"
        val FLAG_FIELDS = listOf(
            FIELD_SUPPORTS_STREAMING, FIELD_SUPPORTS_TOOLS, FIELD_SUPPORTS_PARALLEL_TOOLS,
            FIELD_SUPPORTS_VISION, FIELD_SUPPORTS_REASONING, FIELD_SUPPORTS_JSON_MODE
        )
    }
}

/**
 * 内置模型目录（1.23.34，3.2）：**纯数据表**，仅在 Provider 未提供元数据且用户未配置时兜底。
 *
 * 约束：
 * - 目录只按归一化 id / 别名精确命中，不做子串/族猜测——自定义模型 id（my-proxy-model 等）
 *   不会命中任何条目，走通用默认，绝不被错误拒绝或套用别的模型的能力。
 * - 数值取各官方文档的保守口径；目录条目缺字段时该字段继续落到 DEFAULT，不假设全模型同能力。
 * - 执行链路（AgentRunner 等）不出现模型名分支：它们只消费解析结果。
 */
object ModelCatalog {
    data class Entry(
        val id: String,
        val aliases: List<String> = emptyList(),
        val contextWindowTokens: Int? = null,
        val maxOutputTokens: Int? = null,
        val supportsStreaming: Boolean? = null,
        val supportsTools: Boolean? = null,
        val supportsParallelTools: Boolean? = null,
        val supportsVision: Boolean? = null,
        val supportsReasoning: Boolean? = null,
        val supportsJsonMode: Boolean? = null,
        val supportedEfforts: List<String> = emptyList(),
        val defaultEffort: String? = null,
        val inputModalities: List<String> = emptyList(),
        val outputModalities: List<String> = emptyList(),
        /** 字段来源说明（维护/审计用，不参与解析）。 */
        val sourceNote: String = "",
        /** 核验日期（维护/审计用，不参与解析）；未知字段留空。 */
        val verifiedAt: String = ""
    )

    private val catalogEntries: List<Entry> = listOf(
        Entry(
            id = "gpt-4o", aliases = listOf("gpt-4o-2024-11-20", "gpt4o"),
            contextWindowTokens = 128_000, maxOutputTokens = 16_384,
            supportsStreaming = true, supportsTools = true, supportsParallelTools = true,
            supportsVision = true, supportsReasoning = false, supportsJsonMode = true,
            inputModalities = listOf("text", "image"), outputModalities = listOf("text")
        ),
        Entry(
            id = "gpt-4o-mini", aliases = listOf("gpt-4o-mini-2024-07-18", "gpt4o-mini"),
            contextWindowTokens = 128_000, maxOutputTokens = 16_384,
            supportsStreaming = true, supportsTools = true, supportsParallelTools = true,
            supportsVision = true, supportsReasoning = false, supportsJsonMode = true,
            inputModalities = listOf("text", "image"), outputModalities = listOf("text")
        ),
        Entry(
            id = "gpt-4.1", contextWindowTokens = 1_047_576, maxOutputTokens = 32_768,
            supportsStreaming = true, supportsTools = true, supportsParallelTools = true,
            supportsVision = true, supportsReasoning = false, supportsJsonMode = true,
            inputModalities = listOf("text", "image"), outputModalities = listOf("text")
        ),
        Entry(
            id = "gpt-4.1-mini", contextWindowTokens = 1_047_576, maxOutputTokens = 32_768,
            supportsStreaming = true, supportsTools = true, supportsParallelTools = true,
            supportsVision = true, supportsReasoning = false, supportsJsonMode = true,
            inputModalities = listOf("text", "image"), outputModalities = listOf("text")
        ),
        Entry(
            id = "o3", contextWindowTokens = 200_000, maxOutputTokens = 100_000,
            supportsStreaming = true, supportsTools = true, supportsParallelTools = true,
            supportsVision = true, supportsReasoning = true, supportsJsonMode = true,
            supportedEfforts = listOf("low", "medium", "high"), defaultEffort = "medium",
            inputModalities = listOf("text", "image"), outputModalities = listOf("text")
        ),
        Entry(
            id = "o4-mini", contextWindowTokens = 200_000, maxOutputTokens = 100_000,
            supportsStreaming = true, supportsTools = true, supportsParallelTools = true,
            supportsVision = true, supportsReasoning = true, supportsJsonMode = true,
            supportedEfforts = listOf("low", "medium", "high"), defaultEffort = "medium",
            inputModalities = listOf("text", "image"), outputModalities = listOf("text")
        ),
        Entry(
            id = "deepseek-chat", contextWindowTokens = 65_536, maxOutputTokens = 8_192,
            supportsStreaming = true, supportsTools = true, supportsParallelTools = true,
            supportsVision = false, supportsReasoning = false, supportsJsonMode = true,
            inputModalities = listOf("text"), outputModalities = listOf("text")
        ),
        Entry(
            id = "deepseek-reasoner", contextWindowTokens = 65_536, maxOutputTokens = 32_768,
            supportsStreaming = true, supportsTools = true, supportsParallelTools = false,
            supportsVision = false, supportsReasoning = true, supportsJsonMode = true,
            inputModalities = listOf("text"), outputModalities = listOf("text")
        ),
        // 1.23.35 整合修复 T04：DeepSeek Flash 静态兜底。
        // 来源：DeepSeek 官方 Models & Pricing 与 Thinking Mode 文档，核验日期 2026-11-17。
        // 1M=1,048,576；384K=393,216（沿用 DeepSeek 文档 64K=65,536 的 K=1024 口径）。
        // 并行工具官方未声明 → null（通用保守默认 false），不猜测。
        Entry(
            id = "deepseek-flash",
            aliases = listOf(
                "deepseek-v4-flash",
                "deepseek-v4-flash-vision-exp",
                "deepseek-v4.1-flash"
            ),
            contextWindowTokens = 1_048_576,
            maxOutputTokens = 393_216,
            supportsStreaming = true,
            supportsTools = true,
            supportsVision = true,
            supportsReasoning = true,
            supportsJsonMode = true,
            supportedEfforts = listOf("high", "max"),
            defaultEffort = "high",
            inputModalities = listOf("text", "image"),
            outputModalities = listOf("text"),
            sourceNote = "DeepSeek 官方 Models & Pricing / Thinking Mode 文档：" +
                "1M context、384K max output、Vision ✓、effort high/max（默认 high）；" +
                "并行工具未声明",
            verifiedAt = "2026-11-17"
        ),
        Entry(
            id = "kimi-k2", aliases = listOf("kimi-k2-0905-preview", "moonshot-kimi-k2"),
            contextWindowTokens = 131_072, maxOutputTokens = 16_384,
            supportsStreaming = true, supportsTools = true, supportsParallelTools = true,
            supportsVision = false, supportsReasoning = false, supportsJsonMode = true,
            inputModalities = listOf("text"), outputModalities = listOf("text")
        ),
        Entry(
            id = "moonshot-v1-8k", contextWindowTokens = 8_192, maxOutputTokens = 4_096,
            supportsStreaming = true, supportsTools = true, supportsVision = false,
            inputModalities = listOf("text"), outputModalities = listOf("text")
        ),
        Entry(
            id = "moonshot-v1-32k", contextWindowTokens = 32_768, maxOutputTokens = 4_096,
            supportsStreaming = true, supportsTools = true, supportsVision = false,
            inputModalities = listOf("text"), outputModalities = listOf("text")
        ),
        Entry(
            id = "moonshot-v1-128k", contextWindowTokens = 131_072, maxOutputTokens = 4_096,
            supportsStreaming = true, supportsTools = true, supportsVision = false,
            inputModalities = listOf("text"), outputModalities = listOf("text")
        ),
        Entry(
            id = "claude-3-5-sonnet",
            aliases = listOf("claude-3-5-sonnet-20241022", "claude-3.5-sonnet", "claude-3-5-sonnet-latest"),
            contextWindowTokens = 200_000, maxOutputTokens = 8_192,
            supportsStreaming = true, supportsTools = true, supportsParallelTools = true,
            supportsVision = true, supportsReasoning = false, supportsJsonMode = false,
            inputModalities = listOf("text", "image"), outputModalities = listOf("text")
        ),
        Entry(
            id = "qwen-plus", contextWindowTokens = 131_072, maxOutputTokens = 8_192,
            supportsStreaming = true, supportsTools = true, supportsParallelTools = true,
            supportsVision = false, supportsJsonMode = true,
            inputModalities = listOf("text"), outputModalities = listOf("text")
        ),
        Entry(
            id = "qwen-max", contextWindowTokens = 32_768, maxOutputTokens = 8_192,
            supportsStreaming = true, supportsTools = true, supportsParallelTools = true,
            supportsVision = false, supportsJsonMode = true,
            inputModalities = listOf("text"), outputModalities = listOf("text")
        )
    )

    private val byId: Map<String, Entry> = buildMap {
        catalogEntries.forEach { entry ->
            put(entry.id, entry)
            entry.aliases.forEach { alias -> put(alias, entry) }
        }
    }

    /**
     * 模型 id 归一化：小写、去空白、剥掉 providerId@ 前缀与 vendor/ 路径前缀，
     * 再剥常见版本后缀。
     *
     * 1.23.36（D）：此前只做小写与前缀处理，`DeepSeek-V4.1-Flash-1017` 这类带构建号/
     * 日期的 id 匹配不到 `deepseek-v4.1-flash` 目录条目，context window / max output /
     * vision / effort 全部落到 DEFAULT，预算与能力判定整体退化。
     * 只剥「4 位或 8 位纯数字」「preview / latest」两类后缀，避免误伤 `o3-mini`、
     * `glm-4.6` 这类本身带连字符或小数的合法 id。只用于查找，请求仍发原始 id。
     */
    fun normalize(modelId: String): String {
        var id = modelId.trim().lowercase()
        val at = id.lastIndexOf('@')
        if (at >= 0) id = id.substring(at + 1)
        val slash = id.lastIndexOf('/')
        if (slash >= 0) id = id.substring(slash + 1)
        while (true) {
            val next = MODEL_VERSION_SUFFIX.replace(id, "")
            if (next == id || next.isBlank()) break
            id = next
        }
        return id.trim()
    }

    /** 精确命中（含别名）；自定义 id 未命中返回 null，绝不猜测。 */
    fun lookup(modelId: String): Entry? = byId[normalize(modelId)]
}

private val overrideJson = WireJson.parsing

/** 可剥离的版本后缀：构建号 `-1017`、日期 `-20241022`、`-preview` / `-latest`。 */
private val MODEL_VERSION_SUFFIX = Regex("-(?:\\d{4}|\\d{8}|preview|latest)$")

/**
 * 读取某模型在能力覆盖表里的 `max_output_tokens`；未配置返回 null。
 * 供设置页回显当前生效值，避免用户「改了但不知道改成了多少」。
 */
internal fun maxOutputOverrideOf(raw: String, model: String): Int? {
    if (raw.isBlank()) return null
    val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
    val target = ModelCatalog.normalize(model)
    val targetCanonical = ModelCatalog.lookup(model)?.id
    val entry = obj.entries.firstOrNull { (key, _) ->
        ModelCatalog.normalize(key) == target ||
            (targetCanonical != null && ModelCatalog.lookup(key)?.id == targetCanonical)
    }?.value as? JsonObject ?: return null
    return entry["maxOutputTokens"]?.let { element ->
        (element as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
    }?.takeIf { it > 0 }
}

/**
 * 在能力覆盖表里设置/清除某模型的 `max_output_tokens`，保留其它模型与其它字段。
 *
 * `value = null` 表示删除该字段（回落到 Provider / 内置目录）。写入后
 * [resolveModelCapabilities] 会以 USER 来源生效——预算计划与请求预检读的是同一份解析结果，
 * 不需要额外同步（1.23.36 D：此前 UI 没有这个入口，用户只能被动接受 32,768 预留）。
 */
internal fun upsertMaxOutputOverride(raw: String, model: String, value: Int?): String {
    val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        ?: JsonObject(emptyMap())
    val key = model.trim()
    val target = ModelCatalog.normalize(key)
    val targetCanonical = ModelCatalog.lookup(key)?.id
    val existingKey = obj.keys.firstOrNull { candidate ->
        ModelCatalog.normalize(candidate) == target ||
            (targetCanonical != null && ModelCatalog.lookup(candidate)?.id == targetCanonical)
    } ?: key
    val entry = obj[existingKey] as? JsonObject ?: JsonObject(emptyMap())
    val nextEntry = if (value == null) {
        JsonObject(entry - "maxOutputTokens")
    } else {
        JsonObject(entry + ("maxOutputTokens" to JsonPrimitive(value)))
    }
    val nextObj = if (nextEntry.isEmpty()) JsonObject(obj - existingKey) else JsonObject(obj + (existingKey to nextEntry))
    return if (nextObj.isEmpty()) "" else nextObj.toString()
}

/**
 * 解析用户覆盖表：键为模型 id（归一化匹配），值为部分 ModelInfo 字段。
 * 任何解析失败都返回 null——用户配置写坏不能让整个请求失败（任务书 3.1-6）。
 */
private fun userOverrideFor(settings: AppSettings, model: String): ModelInfo? {
    val raw = settings.modelCapabilityOverrides
    if (raw.isBlank()) return null
    return runCatching {
        val obj = overrideJson.parseToJsonElement(raw) as? JsonObject ?: return null
        val target = ModelCatalog.normalize(model)
        val targetCanonical = ModelCatalog.lookup(model)?.id
        val entry = obj.entries.firstOrNull { (key, _) ->
            // 归一化精确匹配；别名键（如 GPT4O）经目录规范 id 也能命中同一模型。
            ModelCatalog.normalize(key) == target ||
                (targetCanonical != null && ModelCatalog.lookup(key)?.id == targetCanonical)
        }?.value as? JsonObject ?: return null
        // 覆盖表按模型 id 键控，条目内通常不再写 id；补上 id 才能走统一的 toCapabilities。
        overrideJson.decodeFromString(ModelInfo.serializer(), entry.toString()).copy(id = model)
    }.getOrNull()
}

/**
 * 统一解析入口（1.23.34，3.2）：USER > PROVIDER > CATALOG > DEFAULT，逐字段取第一个有效值。
 *
 * 纯函数式读取（缓存 + 设置 + 静态目录），无粘性状态：模型/供应商切换后用新设置重新调用
 * 即得到新结果，不会沿用上一个模型的能力（任务书兼容项 5/6）。
 */
internal fun resolveModelCapabilities(
    settings: AppSettings,
    model: String = settings.model,
    nowMs: Long = System.currentTimeMillis()
): ResolvedModelCapabilities {
    val scope = ModelCapabilitiesCache.scope(settings.apiPath, settings.apiKey, settings.extraHeaders, settings.providerId)
    val normalized = ModelCatalog.normalize(model)
    // Provider 缓存按原始 id 命中；别名场景下再按规范 id 试一次（目录命中时）。
    val rawProvider = ModelCapabilitiesCache.get(settings.baseUrl, model, nowMs, scope)
    // Provider 显式声明的 canonical_id（网关别名）：目录与缓存都可以按它再查一次。
    val declaredCanonical = rawProvider?.canonicalId?.takeIf { it.isNotBlank() }
    val catalog = ModelCatalog.lookup(model) ?: declaredCanonical?.let { ModelCatalog.lookup(it) }
    val provider = rawProvider
        ?: catalog?.let { ModelCapabilitiesCache.get(settings.baseUrl, it.id, nowMs, scope) }
    val user = userOverrideFor(settings, model)
    val userCaps = user?.toCapabilities()

    val sources = mutableMapOf<String, CapabilitySource>()
    fun <T> pick(field: String, userVal: T?, providerVal: T?, catalogVal: T?, defaultVal: T?): T? {
        val (value, source) = when {
            userVal != null -> userVal to CapabilitySource.USER
            providerVal != null -> providerVal to CapabilitySource.PROVIDER
            catalogVal != null -> catalogVal to CapabilitySource.CATALOG
            else -> defaultVal to CapabilitySource.DEFAULT
        }
        sources[field] = source
        return value
    }

    // 用户手动窗口（设置页）与覆盖表同属 USER；手动窗口是既有口径，优先于覆盖表里的 window。
    val manualWindow = settings.contextWindowTokens.takeIf { it > 0 }
    val window = pick(
        ResolvedModelCapabilities.FIELD_CONTEXT_WINDOW,
        manualWindow ?: userCaps?.contextWindowTokens,
        provider?.contextWindowTokens?.takeIf { it > 0 },
        catalog?.contextWindowTokens?.takeIf { it > 0 },
        null
    )
    val maxOutput = pick(
        ResolvedModelCapabilities.FIELD_MAX_OUTPUT,
        userCaps?.maxOutputTokens,
        provider?.maxOutputTokens?.takeIf { it > 0 },
        catalog?.maxOutputTokens?.takeIf { it > 0 },
        null
    )
    val streaming = pick(ResolvedModelCapabilities.FIELD_SUPPORTS_STREAMING, userCaps?.supportsStreaming, provider?.supportsStreaming, catalog?.supportsStreaming, true)
    val tools = pick(ResolvedModelCapabilities.FIELD_SUPPORTS_TOOLS, userCaps?.supportsTools, provider?.supportsTools, catalog?.supportsTools, true)
    // 并行工具属高风险能力：未知模型/缺失字段时保守默认 false，不得乐观开启
    // （合并计划书 4.1）；目录/Provider/用户显式声明 true 时照常生效。
    val parallel = pick(ResolvedModelCapabilities.FIELD_SUPPORTS_PARALLEL_TOOLS, userCaps?.supportsParallelTools, provider?.supportsParallelTools, catalog?.supportsParallelTools, false)
    // vision/reasoning/json 的通用默认是「未知」（null）：未知不得当成 false 拦截旧 Provider。
    val vision = pick(ResolvedModelCapabilities.FIELD_SUPPORTS_VISION, userCaps?.supportsVision, provider?.supportsVision, catalog?.supportsVision, null)
    val reasoning = pick(ResolvedModelCapabilities.FIELD_SUPPORTS_REASONING, userCaps?.supportsReasoning, provider?.supportsReasoning, catalog?.supportsReasoning, null)
    val jsonMode = pick(ResolvedModelCapabilities.FIELD_SUPPORTS_JSON_MODE, userCaps?.supportsJsonMode, provider?.supportsJsonMode, catalog?.supportsJsonMode, null)
    val efforts = pick(
        ResolvedModelCapabilities.FIELD_EFFORT_LEVELS,
        userCaps?.supportedEfforts?.ifEmpty { null },
        provider?.supportedEfforts?.ifEmpty { null },
        catalog?.supportedEfforts?.ifEmpty { null },
        emptyList()
    ).orEmpty()
    val defaultEffort = pick(
        ResolvedModelCapabilities.FIELD_DEFAULT_EFFORT,
        userCaps?.defaultEffort, provider?.defaultEffort, catalog?.defaultEffort, null
    )
    val inputModalities = pick(
        ResolvedModelCapabilities.FIELD_INPUT_MODALITIES,
        userCaps?.inputModalities?.ifEmpty { null },
        provider?.inputModalities?.ifEmpty { null },
        catalog?.inputModalities?.ifEmpty { null },
        emptyList()
    ).orEmpty()
    val outputModalities = pick(
        ResolvedModelCapabilities.FIELD_OUTPUT_MODALITIES,
        userCaps?.outputModalities?.ifEmpty { null },
        provider?.outputModalities?.ifEmpty { null },
        catalog?.outputModalities?.ifEmpty { null },
        emptyList()
    ).orEmpty()

    return ResolvedModelCapabilities(
        modelId = model,
        canonicalId = catalog?.id ?: declaredCanonical?.let { ModelCatalog.normalize(it) } ?: normalized,
        capabilities = ModelCapabilities(
            id = model,
            contextWindowTokens = window,
            maxOutputTokens = maxOutput,
            inputModalities = inputModalities,
            outputModalities = outputModalities,
            supportedEfforts = efforts,
            defaultEffort = defaultEffort,
            apiCapabilities = userCaps?.apiCapabilities ?: provider?.apiCapabilities,
            supportsStreaming = streaming,
            supportsTools = tools,
            supportsParallelTools = parallel,
            supportsVision = vision,
            supportsReasoning = reasoning,
            supportsJsonMode = jsonMode
        ),
        sources = sources
    )
}

/**
 * 图像输入是否可发送（统一口径，1.23.34）：
 * - 用户显式声明 supports_vision → 以用户为准（不被目录/Provider 的模态表静默覆盖）；
 * - 显式声明了输入模态 → 以模态表为准（与既有 [supportsInputModality] 一致）；
 * - 未声明模态但声明了 supports_vision → 以它为准；
 * - 两者都未声明 → 放行（旧 Provider 兼容：不能因元数据缺失拒绝请求）。
 */
internal fun supportsImageInput(resolved: ResolvedModelCapabilities): Boolean {
    if (resolved.sourceOf(ResolvedModelCapabilities.FIELD_SUPPORTS_VISION) == CapabilitySource.USER) {
        resolved.capabilities.supportsVision?.let { return it }
    }
    val declared = resolved.capabilities.inputModalities.map { it.trim().lowercase() }.filter { it.isNotBlank() }
    if (declared.isNotEmpty()) return "image" in declared
    return resolved.capabilities.supportsVision ?: true
}