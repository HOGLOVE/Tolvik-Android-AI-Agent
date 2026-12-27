package com.mobileagent.net

import com.mobileagent.util.AppLog
import com.mobileagent.util.WireJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

@Serializable
data class ChatRequest(
    val model: String,
    val messages: List<WireMessage>,
    /** 部分推理模型（如 kimi-k3）只收固定 temperature，对它们传 null 省略字段（explicitNulls=false 不序列化）。 */
    val temperature: Double? = 0.7,
    val stream: Boolean = false,
    val tools: List<WireTool>? = null,
    @SerialName("reasoning_effort") val reasoningEffort: String? = null,
    @SerialName("stream_options") val streamOptions: StreamOptions? = null,
    /** 测试连接等场景限制回复长度；null = 不限制（explicitNulls=false 时不序列化）。 */
    @SerialName("max_tokens") val maxTokens: Int? = null,
    /** OpenAI 前缀缓存路由键；仅对白名单端点下发（默认 null，不序列化以兼容严格校验中转站）。 */
    @SerialName("prompt_cache_key") val promptCacheKey: String? = null
)

/** 流式请求的附选项：让服务端在最后一块里回报 token 用量。 */
@Serializable
data class StreamOptions(
    @SerialName("include_usage") val includeUsage: Boolean = true
)

/** token 用量（不同供应商字段名不同，两种都兼容）。 */
@Serializable
data class WireUsage(
    @SerialName("prompt_tokens") val promptTokens: Int = 0,
    @SerialName("completion_tokens") val completionTokens: Int = 0,
    @SerialName("prompt_cache_hit_tokens") val promptCacheHitTokens: Int = 0,
    @SerialName("prompt_tokens_details") val promptTokensDetails: PromptTokensDetails? = null,
    @SerialName("cache_creation_input_tokens") val cacheCreationTokens: Int = 0
) {
    val cachedTokens: Int
        get() = maxOf(promptCacheHitTokens, promptTokensDetails?.cachedTokens ?: 0)
}

@Serializable
data class PromptTokensDetails(
    @SerialName("cached_tokens") val cachedTokens: Int = 0
)

@Serializable
data class WireMessage(
    val role: String,
    /** 纯文本时为 JsonPrimitive，多模态（含图片）时为 JsonArray。 */
    val content: JsonElement? = null,
    @SerialName("reasoning_content") val reasoningContent: String? = null,
    val reasoning: String? = null,
    @SerialName("tool_calls") val toolCalls: List<WireToolCall>? = null,
    @SerialName("tool_call_id") val toolCallId: String? = null,
    val name: String? = null,
    /** DeepSeek server-side web tool trace; must be replayed verbatim on later turns. */
    @SerialName("server_tool_calls") val serverToolCalls: JsonElement? = null,
    /** Provider citation annotations; kept opaque to preserve unknown extension fields. */
    val annotations: JsonElement? = null
)

@Serializable
data class WireToolCall(
    val id: String,
    val type: String = "function",
    val function: WireFunctionCall
)

@Serializable
data class WireFunctionCall(
    val name: String,
    val arguments: String
)

@Serializable
data class WireTool(
    val type: String = "function",
    val function: WireFunctionSpec? = null
)

@Serializable
data class WireFunctionSpec(
    val name: String,
    val description: String,
    val parameters: kotlinx.serialization.json.JsonObject
)

// ---------- 流式响应 ----------

@Serializable
data class StreamResponse(
    val choices: List<StreamChoice> = emptyList(),
    val usage: WireUsage? = null
)

@Serializable
data class StreamChoice(
    val index: Int = 0,
    val delta: StreamDelta = StreamDelta(),
    @SerialName("finish_reason") val finishReason: String? = null,
    /** DeepSeek server-side web-tool progress event, parallel to `delta`. */
    @SerialName("server_tool_event") val serverToolEvent: JsonElement? = null
)

@Serializable
data class StreamDelta(
    val role: String? = null,
    val content: String? = null,
    @SerialName("reasoning_content") val reasoningContent: String? = null,
    val reasoning: String? = null,
    @SerialName("tool_calls") val toolCalls: List<StreamToolCallDelta>? = null,
    @SerialName("server_tool_calls") val serverToolCalls: JsonElement? = null,
    val annotations: JsonElement? = null
)

@Serializable
data class StreamToolCallDelta(
    val index: Int = 0,
    val id: String? = null,
    val type: String? = null,
    val function: StreamFunctionDelta? = null
)

@Serializable
data class StreamFunctionDelta(
    val name: String? = null,
    val arguments: String? = null
)

// ---------- 非流式响应 ----------

@Serializable
data class NonStreamResponse(
    val choices: List<NonStreamChoice> = emptyList(),
    val usage: WireUsage? = null
)

@Serializable
data class NonStreamChoice(
    val index: Int = 0,
    val message: WireMessage = WireMessage(role = "assistant"),
    @SerialName("finish_reason") val finishReason: String? = null
)

// ---------- 模型列表 ----------

@Serializable
data class ModelListResponse(
    val data: List<ModelInfo> = emptyList()
)

@Serializable
data class ModelInfo(
    val id: String? = null,
    val name: String? = null,
    @SerialName("context_window") val contextWindow: Int? = null,
    @SerialName("max_output_tokens") val maxOutputTokens: Int? = null,
    @SerialName("input_modalities") val inputModalities: List<String>? = null,
    @SerialName("output_modalities") val outputModalities: List<String>? = null,
    val effort: ModelEffort? = null,
    @SerialName("api_capabilities") val apiCapabilities: JsonObject? = null,
    // ---- 1.23.34 统一模型元数据：全部可空，旧 Provider 只回 id 时行为完全不变 ----
    @SerialName("supports_streaming") val supportsStreaming: Boolean? = null,
    @SerialName("supports_tools") val supportsTools: Boolean? = null,
    @SerialName("supports_parallel_tools") val supportsParallelTools: Boolean? = null,
    @SerialName("supports_vision") val supportsVision: Boolean? = null,
    @SerialName("supports_reasoning") val supportsReasoning: Boolean? = null,
    @SerialName("supports_json_mode") val supportsJsonMode: Boolean? = null,
    /** reasoning_effort_levels：effort.supported_levels 的平铺别名，两者都缺才算未声明。 */
    @SerialName("reasoning_effort_levels") val reasoningEffortLevels: List<String>? = null,
    /** supports_input_modalities / supports_output_modalities：input/output_modalities 的别名。 */
    @SerialName("supports_input_modalities") val supportsInputModalities: List<String>? = null,
    @SerialName("supports_output_modalities") val supportsOutputModalities: List<String>? = null,
    /** 模型别名指向的规范 id（网关自定义展示名场景）；缺省表示该 id 本身即规范 id。 */
    @SerialName("canonical_id") val canonicalId: String? = null
)

@Serializable
data class ModelEffort(
    @SerialName("supported_levels") val supportedLevels: List<String> = emptyList(),
    @SerialName("default_level") val defaultLevel: String? = null
)

// ---------- 语音转写 ----------

@Serializable
data class TranscriptionResponse(
    val text: String = ""
)

// ---------- 向量嵌入 ----------

/** POST /embeddings 的响应体。 */
@Serializable
data class EmbeddingResponse(
    val data: List<EmbeddingItem> = emptyList()
)

@Serializable
data class EmbeddingItem(
    val index: Int = 0,
    val embedding: List<Float> = emptyList()
)

// ---------- 图像生成 ----------

@Serializable
data class ImageResponse(
    val data: List<ImageData> = emptyList()
)

@Serializable
data class ImageData(
    val url: String? = null,
    @SerialName("b64_json") val b64Json: String? = null
)

private val wireJson = WireJson.parsing

/** 解析 assistant 消息里持久化的 tool_calls。 */
fun decodeWireToolCalls(raw: String?): List<WireToolCall> {
    if (raw.isNullOrBlank()) return emptyList()
    return runCatching {
        wireJson.decodeFromString(ListSerializer(WireToolCall.serializer()), raw)
    }.getOrElse {
        // 1.24.10：历史 tool_calls 解析失败会被当成「无工具调用」直接收尾，必须留下痕迹
        AppLog.warn("ChatDtos", "decodeWireToolCalls 解析失败，降级为空列表：${it.message}；raw=${raw.take(200)}")
        emptyList()
    }
}
