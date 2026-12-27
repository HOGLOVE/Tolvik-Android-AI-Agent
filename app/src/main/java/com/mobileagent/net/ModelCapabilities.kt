package com.mobileagent.net

import com.mobileagent.util.WireJson
import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * /models 可选返回的模型能力。字段全部可空：OpenAI 兼容代理常常只返回 id，
 * 解析缺失或未知字段不应影响模型列表和普通聊天。
 */
data class ModelCapabilities(
    val id: String,
    val contextWindowTokens: Int? = null,
    val maxOutputTokens: Int? = null,
    val inputModalities: List<String> = emptyList(),
    val outputModalities: List<String> = emptyList(),
    val supportedEfforts: List<String> = emptyList(),
    val defaultEffort: String? = null,
    val apiCapabilities: JsonObject? = null,
    // ---- 1.23.34 统一模型元数据（3.1）：null = 未声明，走解析器的安全默认，绝不视为 false ----
    val supportsStreaming: Boolean? = null,
    val supportsTools: Boolean? = null,
    val supportsParallelTools: Boolean? = null,
    val supportsVision: Boolean? = null,
    val supportsReasoning: Boolean? = null,
    val supportsJsonMode: Boolean? = null,
    /** Provider 声明的规范 id（网关别名场景）；null = 自身即规范 id。 */
    val canonicalId: String? = null
)

/** 进程内能力缓存；过期/缺失时调用方可刷新，刷新失败仍使用手动值或保守回落。 */
object ModelCapabilitiesCache {
    private data class Entry(
        val baseUrl: String,
        val scope: String,
        val value: ModelCapabilities,
        val expiresAtMs: Long
    )
    @Serializable
    private data class PersistedEntry(
        val baseUrl: String,
        val scope: String,
        val expiresAtMs: Long,
        val model: ModelInfo
    )
    private const val MAX_PERSISTED_ENTRIES = 256
    private val cacheLock = Any()
    private val entries = ConcurrentHashMap<String, Entry>()
    @Volatile private var preferences: android.content.SharedPreferences? = null
    private val persistenceJson = WireJson.encoding

    /** 在 Application.onCreate 调用；缓存只保存模型公开元数据与 Key 指纹，不保存 API Key。 */
    fun attach(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences("model_capabilities", Context.MODE_PRIVATE)
        preferences = prefs
        val raw = prefs.getString("snapshots_v1", null) ?: return
        val nowMs = System.currentTimeMillis()
        synchronized(cacheLock) {
            runCatching {
                persistenceJson.decodeFromString(ListSerializer(PersistedEntry.serializer()), raw)
            }.getOrNull()?.forEach { saved ->
                if (saved.expiresAtMs > nowMs) {
                    saved.model.toCapabilities()?.let { capability ->
                        val normalizedUrl = saved.baseUrl.trim().trimEnd('/').lowercase()
                        entries[key(normalizedUrl, capability.id, saved.scope)] =
                            Entry(normalizedUrl, saved.scope, capability, saved.expiresAtMs)
                    }
                }
            }
        }
    }

    fun put(
        baseUrl: String,
        values: Iterable<ModelInfo>,
        nowMs: Long = System.currentTimeMillis(),
        scope: String = ""
    ) {
        val normalizedUrl = baseUrl.trim().trimEnd('/').lowercase()
        val expires = nowMs + CACHE_TTL_MS
        val prefix = cachePrefix(normalizedUrl, scope)
        val models = values.toList().mapNotNull { it.toCapabilities() }
        synchronized(cacheLock) {
            // 一次成功的目录刷新应替换旧快照，不能让已经从 /models 消失的模型继续命中旧能力。
            entries.keys.filter { it.startsWith(prefix) }.forEach { entries.remove(it) }
            models.forEach { value ->
                entries[key(normalizedUrl, model = value.id, scope = scope)] =
                    Entry(normalizedUrl, scope, value, expires)
            }
            persist(nowMs)
        }
    }

    /** 自动刷新是否仍缺少可用于预算/协议决策的字段；仅有模型 ID 不视为有效能力元数据。 */
    fun hasUsefulCapabilities(
        baseUrl: String,
        model: String,
        nowMs: Long = System.currentTimeMillis(),
        scope: String = ""
    ): Boolean = get(baseUrl, model, nowMs, scope)?.hasUsefulMetadata() == true

    /**
     * 自动刷新采用合并而非替换：代理可能只返回部分能力字段，或只返回模型 ID。
     * 缺失字段保留之前仍有效的值，避免一次降级的 /models 响应抹掉已有窗口信息。
     */
    fun merge(
        baseUrl: String,
        values: Iterable<ModelInfo>,
        nowMs: Long = System.currentTimeMillis(),
        scope: String = ""
    ) {
        val normalizedUrl = baseUrl.trim().trimEnd('/').lowercase()
        val expires = nowMs + CACHE_TTL_MS
        val incomingList = values.mapNotNull { it.toCapabilities() }
        synchronized(cacheLock) {
            incomingList.forEach { incoming ->
                val cacheKey = key(normalizedUrl, incoming.id, scope)
                val previous = entries[cacheKey]?.takeIf { it.expiresAtMs > nowMs }?.value
                entries[cacheKey] = Entry(
                    normalizedUrl,
                    scope,
                    ModelCapabilities(
                        id = incoming.id,
                        contextWindowTokens = incoming.contextWindowTokens ?: previous?.contextWindowTokens,
                        maxOutputTokens = incoming.maxOutputTokens ?: previous?.maxOutputTokens,
                        inputModalities = incoming.inputModalities.ifEmpty { previous?.inputModalities.orEmpty() },
                        outputModalities = incoming.outputModalities.ifEmpty { previous?.outputModalities.orEmpty() },
                        supportedEfforts = incoming.supportedEfforts.ifEmpty { previous?.supportedEfforts.orEmpty() },
                        defaultEffort = incoming.defaultEffort ?: previous?.defaultEffort,
                        apiCapabilities = incoming.apiCapabilities ?: previous?.apiCapabilities,
                        supportsStreaming = incoming.supportsStreaming ?: previous?.supportsStreaming,
                        supportsTools = incoming.supportsTools ?: previous?.supportsTools,
                        supportsParallelTools = incoming.supportsParallelTools ?: previous?.supportsParallelTools,
                        supportsVision = incoming.supportsVision ?: previous?.supportsVision,
                        supportsReasoning = incoming.supportsReasoning ?: previous?.supportsReasoning,
                        supportsJsonMode = incoming.supportsJsonMode ?: previous?.supportsJsonMode,
                        canonicalId = incoming.canonicalId ?: previous?.canonicalId
                    ),
                    expires
                )
            }
            persist(nowMs)
        }
    }

    fun get(
        baseUrl: String,
        model: String,
        nowMs: Long = System.currentTimeMillis(),
        scope: String = ""
    ): ModelCapabilities? {
        val k = key(baseUrl, model, scope)
        val entry = entries[k] ?: return null
        if (entry.expiresAtMs <= nowMs) {
            entries.remove(k, entry)
            return null
        }
        return entry.value
    }

    /**
     * 解析模型上下文窗口（token 数），四级优先级，先命中先返回：
     *
     * 1. [manualOverride]：用户在设置里填的手动值（`> 0` 才生效）；
     * 2. /models 缓存里声明的 `context_window`（同样 `> 0` 才生效）；
     * 3. [HeuristicContextWindows]：按模型名关键词推断的启发式兜底；
     * 4. 全部未知时返回 0。
     *
     * **启发式只在「手动与缓存都没有」的完全未知场景兜底**：命中不了高置信度时一律返回 0，
     * 把预算决定权交回上层 ContextBudgetManager（未知时套 16K token / 48K 字符的保守预算）。
     * 宁可返回 0 也不抬高预算——猜大了会导致上下文超限被服务端整段拒绝，代价远高于猜小了。
     */
    fun resolveContextWindow(
        baseUrl: String,
        model: String,
        manualOverride: Int,
        scope: String = ""
    ): Int = manualOverride.takeIf { it > 0 }
        ?: get(baseUrl, model, scope = scope)?.contextWindowTokens?.takeIf { it > 0 }
        ?: HeuristicContextWindows.of(model).takeIf { it > 0 }
        ?: 0

    /** 不把 Key、自定义认证头存入缓存键；用 SHA-256 同时隔离 API 路径、账号、请求头与供应商。 */
    fun scope(
        apiPath: String,
        apiKey: String,
        extraHeaders: String = "",
        providerId: String = ""
    ): String {
        // 只持久化指纹；Key、自定义认证头均不进入缓存键明文。
        // providerId 与 headers 同样参与隔离，避免同一网关上的不同协议/账号串用能力数据。
        val material = listOf(
            apiPath.trim().trim('/'),
            apiKey.trim(),
            extraHeaders.trim(),
            providerId.trim()
        ).joinToString("\u0000")
        return MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }

    fun clear() {
        synchronized(cacheLock) {
            entries.clear()
            preferences?.edit()?.remove("snapshots_v1")?.apply()
        }
    }

    private fun pruneMemory(nowMs: Long = System.currentTimeMillis()) {
        entries.entries.removeIf { it.value.expiresAtMs <= nowMs }
        if (entries.size > MAX_PERSISTED_ENTRIES) {
            val dropCount = entries.size - MAX_PERSISTED_ENTRIES
            entries.entries
                .sortedBy { it.value.expiresAtMs }
                .take(dropCount)
                .forEach { entries.remove(it.key) }
        }
    }

    private fun persist(nowMs: Long = System.currentTimeMillis()) {
        pruneMemory(nowMs)
        val prefs = preferences ?: return
        val snapshots = entries.values
            .filter { it.expiresAtMs > nowMs }
            .sortedByDescending { it.expiresAtMs }
            .take(MAX_PERSISTED_ENTRIES)
            .map { entry ->
                val value = entry.value
                PersistedEntry(
                    baseUrl = entry.baseUrl,
                    scope = entry.scope,
                    expiresAtMs = entry.expiresAtMs,
                    model = ModelInfo(
                        id = value.id,
                        contextWindow = value.contextWindowTokens,
                        maxOutputTokens = value.maxOutputTokens,
                        inputModalities = value.inputModalities,
                        outputModalities = value.outputModalities,
                        effort = ModelEffort(value.supportedEfforts, value.defaultEffort),
                        apiCapabilities = value.apiCapabilities,
                        supportsStreaming = value.supportsStreaming,
                        supportsTools = value.supportsTools,
                        supportsParallelTools = value.supportsParallelTools,
                        supportsVision = value.supportsVision,
                        supportsReasoning = value.supportsReasoning,
                        supportsJsonMode = value.supportsJsonMode,
                        canonicalId = value.canonicalId
                    )
                )
            }
        runCatching {
            prefs.edit().putString(
                "snapshots_v1",
                persistenceJson.encodeToString(ListSerializer(PersistedEntry.serializer()), snapshots)
            ).apply()
        }
    }

    private fun cachePrefix(baseUrl: String, scope: String): String =
        baseUrl.trim().trimEnd('/').lowercase() + "|" + scope + "|"

    private fun key(baseUrl: String, model: String, scope: String): String =
        cachePrefix(baseUrl, scope) + model.trim().lowercase()

    const val CACHE_TTL_MS = 24L * 60L * 60L * 1000L
}

/**
 * 能力目录是否已满足上下文预算决策。
 * 其他字段（输出上限、模态、effort、协议能力）各有用途，但不能替代上下文窗口；
 * 代理只返回其中任意一个字段时，调用方仍应继续尝试补齐目录。
 */
internal fun ModelCapabilities.hasUsefulMetadata(): Boolean =
    contextWindowTokens?.let { it > 0 } == true

/**
 * 将用户选择的 effort 与模型目录能力对齐。
 * 用户设置优先：未公布 supported_levels 时保持旧模型族规则；公布后只发送明确支持的值。
 * 用户选择不受支持时按强度选择最近的受支持等级；OFF 若不受支持则省略参数，
 * 不擅自替用户打开思考。只有调用方没有指定等级时才采用模型声明的默认值。
 */
/** 能力目录未声明模态时保持兼容；一旦声明则以其为准，避免向不支持的模型发送图片。 */
internal fun supportsInputModality(capabilities: ModelCapabilities?, modality: String): Boolean {
    val declared = capabilities?.inputModalities.orEmpty().map { it.trim().lowercase() }.filter { it.isNotBlank() }
    return declared.isEmpty() || modality.trim().lowercase() in declared
}

internal fun resolveReasoningEffort(
    model: String,
    requestedLevel: String?,
    capabilities: ModelCapabilities?
): String? {
    val requested = reasoningEffortFor(model, requestedLevel)
    val supported = capabilities?.supportedEfforts
        ?.map { it.trim().lowercase() }
        ?.filter { it.isNotBlank() }
        ?.distinct()
        .orEmpty()
    if (supported.isEmpty()) return requested
    if (requested != null && requested.lowercase() in supported) return requested

    // 用户显式关思考（none）：不静默升级为声明默认档（1.23.32 修）。
    // 通用模型的 none 会被 reasoningEffortFor 折叠成 null，若不在此区分「显式 OFF」
    // 与「未设置」，模型声明 default=high 时会把用户明确关掉的思考强行打开。
    // 1.23.35：DeepSeek Flash 族把 OFF 显式映射为 "none"；即使 /models 只声明
    // high/max，也必须发送 none —— 省略参数会落回服务端默认思考，等于违背用户关闭意图。
    if (requestedLevel.equals("none", ignoreCase = true)) {
        return if (requested == "none" || "none" in supported) "none" else null
    }

    if (requested == null) {
        val declaredDefault = capabilities?.defaultEffort?.trim()?.lowercase()
        return declaredDefault?.takeIf { it in supported }
    }
    if (requested.equals("none", ignoreCase = true)) return null

    val rank = mapOf("none" to 0, "low" to 1, "minimal" to 1, "medium" to 2, "high" to 3, "max" to 4, "maximum" to 4)
    val target = rank[requested.lowercase()] ?: return null
    // 距离相同时就高不就低（1.23.32 修）：medium 在 [low, high] 间取 high，
    // 与 ChatParamPolicy 对 kimi-k3 的 medium→high 先例一致；取 low 会让用户
    // 明显感到「思考变笨」。
    return supported
        .filter { it in rank }
        .minWithOrNull(compareBy<String> { kotlin.math.abs(rank.getValue(it) - target) }.thenByDescending { rank.getValue(it) })
}

internal fun ModelInfo.toCapabilities(): ModelCapabilities? {
    val modelId = id?.takeIf { it.isNotBlank() } ?: return null
    return ModelCapabilities(
        id = modelId,
        contextWindowTokens = contextWindow?.takeIf { it > 0 },
        maxOutputTokens = maxOutputTokens?.takeIf { it > 0 },
        // 平铺别名与嵌套字段等价；两者都给时以既有嵌套字段为准（旧口径优先，避免歧义）。
        inputModalities = inputModalities ?: supportsInputModalities.orEmpty(),
        outputModalities = outputModalities ?: supportsOutputModalities.orEmpty(),
        supportedEfforts = effort?.supportedLevels?.ifEmpty { null } ?: reasoningEffortLevels.orEmpty(),
        defaultEffort = effort?.defaultLevel,
        apiCapabilities = apiCapabilities,
        supportsStreaming = supportsStreaming,
        supportsTools = supportsTools,
        supportsParallelTools = supportsParallelTools,
        supportsVision = supportsVision,
        supportsReasoning = supportsReasoning,
        supportsJsonMode = supportsJsonMode,
        canonicalId = canonicalId
    )
}
