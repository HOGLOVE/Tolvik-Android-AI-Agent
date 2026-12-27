@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.mobileagent.net

import com.mobileagent.model.PluginProviderSpec
import com.mobileagent.util.WireJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 把「插件声明的模型供应商」包装成宿主认识的 [OpenAiClient]。
 *
 * 宿主**不知道**对面是 WorkBuddy 还是什么别的东西：对话、模型列表全部
 * 转发到插件 JS 的 `providerChat` / `providerModels`。账号、上游地址、
 * 身份头都留在插件里。
 *
 * JS 契约（可选函数不实现时走默认行为）：
 * - `providerChat(requestJson)` → OpenAI 兼容的非流式响应 JSON，或 `{error:"…"}`
 * - `providerModels()` → `["id1","id2"]` 或 `{models:[…]}`
 * - `providerStream(requestJson)` → 可选 SSE 入口；宿主通过 `host.httpStream` 转发增量事件
 * - `providerStart()` / `providerStop()` → 生命周期（可缺省）
 *
 * 超时：对话 5 分钟（推理模型思考很久）；模型列表 60 秒。
 * JS 侧应使用 `host.httpLong` 发上游请求，别用 30 秒的 `host.http`。
 */
class PluginProviderClient(
    val providerId: String,
    private val displayName: String,
    private val spec: PluginProviderSpec?,
    private val callJs: (name: String, argsJson: String?, timeoutMs: Long) -> String?,
    private val callJsStreaming: ((name: String, argsJson: String?, timeoutMs: Long, onEvent: (String) -> Unit) -> String?)? = null,
    private val cancelJsCall: () -> Unit = {},
    /**
     * 一次对话的墙钟上限（毫秒）。默认 300_000 与此前的硬编码一致，调用方可按供应商调整；
     * 宿主只给上限，插件自己的超时/重试/并发由插件实现。
     */
    private val chatTimeoutMs: Long = 300_000L,
) : OpenAiClient(baseUrl = "http://plugin.local", apiKey = "") {

    private val chatJson = WireJson.wire

    private val modelsTimeoutMs: Long = 60_000L

    override fun chat(request: ChatRequest): NonStreamResponse {
        val payload = chatJson.encodeToString(ChatRequest.serializer(), request)
        val raw = callJs("providerChat", payload, chatTimeoutMs)
            ?: throw IOException("插件供应商 $displayName 未实现 providerChat")
        val el = runCatching { chatJson.parseToJsonElement(raw) }.getOrNull()
            ?: throw IOException("providerChat 返回不是 JSON：${raw.take(200)}")
        if (el is JsonObject) {
            extractPluginError(el)?.let { err ->
                throw IOException("插件供应商失败: ${err.take(500)}")
            }
        }
        return runCatching {
            chatJson.decodeFromString(NonStreamResponse.serializer(), raw)
        }.getOrElse {
            throw IOException("providerChat 返回解析失败: ${it.message}\n${raw.take(300)}")
        }
    }

    @OptIn(InternalCoroutinesApi::class)
    override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse =
        withJsCallCancellation {
            withContext(Dispatchers.IO) { chat(request) }
        }

    /**
     * Rhino/OkHttp 桥接是同步调用，普通协程取消无法打断 execute()。
     * 在 Job 进入 cancelling 状态时立即 cancel 当前 OkHttp Call；IO 返回后
     * withContext 会按协程语义抛出 CancellationException，而不会把取消伪装成供应商故障。
     */
    @OptIn(InternalCoroutinesApi::class)
    private suspend fun <T> withJsCallCancellation(block: suspend () -> T): T {
        val job = currentCoroutineContext()[Job]
        val handle = job?.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
            if (cause is kotlinx.coroutines.CancellationException) cancelJsCall()
        }
        return try {
            block()
        } finally {
            handle?.dispose()
        }
    }

    /**
     * 插件可选实现 providerStream(requestJson)。宿主通过 host.httpStream 逐行读取 SSE，
     * host.streamEmit 实时把增量送回 Flow；未实现 providerStream 的旧插件仍走非流式兼容路径。
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override fun stream(request: ChatRequest): Flow<StreamEvent> = channelFlow {
        val streamCall = callJsStreaming
        if (streamCall == null) {
            emitBufferedFallback(request)
            return@channelFlow
        }
        val payload = chatJson.encodeToString(
            ChatRequest.serializer(),
            request.copy(stream = true, streamOptions = request.streamOptions ?: StreamOptions(includeUsage = true))
        )
        val maxBufferChars = 2 * 1024 * 1024
        val content = StringBuilder()
        val reasoning = StringBuilder()
        val completed = AtomicBoolean(false)
        val channelClosed = AtomicBoolean(false)
        val streamedError = AtomicReference<String?>(null)
        val eventSink: (String) -> Unit = eventSink@ { eventRaw ->
            if (completed.get() || channelClosed.get()) return@eventSink
            val event = runCatching { chatJson.parseToJsonElement(eventRaw) as? JsonObject }.getOrNull()
                ?: return@eventSink
            val type = (event["type"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            when (type) {
                "content" -> {
                    val text = (event["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    if (text.isNotEmpty()) {
                        val remain = maxBufferChars - content.length
                        if (remain > 0) content.append(if (text.length <= remain) text else text.substring(0, remain))
                        if (trySendBlocking(StreamEvent.Content(text)).isFailure) {
                            channelClosed.set(true)
                            cancelJsCall()
                            return@eventSink
                        }
                    }
                }
                "reasoning" -> {
                    val text = (event["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    if (text.isNotEmpty()) {
                        val remain = maxBufferChars - reasoning.length
                        if (remain > 0) reasoning.append(if (text.length <= remain) text else text.substring(0, remain))
                        if (trySendBlocking(StreamEvent.Reasoning(text)).isFailure) {
                            channelClosed.set(true)
                            cancelJsCall()
                            return@eventSink
                        }
                    }
                }
                "error" -> streamedError.compareAndSet(null, (event["message"] as? JsonPrimitive)?.contentOrNull ?: "插件流式请求失败")
                "response" -> {
                    if (streamedError.get() != null) return@eventSink
                    val responseElement = event["response"] ?: return@eventSink
                    val response = runCatching {
                        chatJson.decodeFromJsonElement(NonStreamResponse.serializer(), responseElement)
                    }.getOrElse {
                        streamedError.compareAndSet(null, "插件流式最终响应解析失败: ${it.message}")
                        return@eventSink
                    }
                    val choice = response.choices.firstOrNull()
                    val message = choice?.message
                    val responseContent = ((message?.content as? JsonPrimitive)?.contentOrNull).orEmpty()
                        .ifBlank { if (message?.toolCalls.isNullOrEmpty()) content.toString() else "" }
                    if (trySendBlocking(
                            StreamEvent.Completed(
                                content = responseContent,
                                toolCalls = message?.toolCalls.orEmpty(),
                                finishReason = choice?.finishReason,
                                usage = response.usage
                            )
                        ).isFailure
                    ) {
                        channelClosed.set(true)
                        cancelJsCall()
                        return@eventSink
                    }
                    completed.set(true)
                }
            }
        }
        val raw = withJsCallCancellation {
            withContext(Dispatchers.IO) {
                streamCall.invoke("providerStream", payload, chatTimeoutMs, eventSink)
            }
        }
        if (channelClosed.get()) return@channelFlow
        streamedError.get()?.let { throw IOException(it) }
        if (raw == null) {
            // 旧版插件没有 providerStream；只有尚未收到任何增量时才安全回退。
            if (completed.get() || content.isNotEmpty() || reasoning.isNotEmpty()) {
                throw IOException("插件流式调用异常结束，已收到部分增量，拒绝重放以免重复输出")
            }
            emitBufferedFallback(request)
            return@channelFlow
        }
        val rawElement = runCatching { chatJson.parseToJsonElement(raw) }.getOrNull()
        if (rawElement is JsonObject) {
            extractPluginError(rawElement)?.let { throw IOException(it.take(500)) }
        }
        if (!completed.get()) throw IOException("插件流式响应未正常结束（缺少 response 事件）")
    // SSE 事件来自同步 JNI/JS 回调；使用有界缓冲 + trySendBlocking 施加背压，
    // 既避免 Channel.UNLIMITED 无界堆积，也避免消费者变慢时丢弃 token delta。
    }.flowOn(Dispatchers.IO).buffer(256)

    private suspend fun kotlinx.coroutines.channels.ProducerScope<StreamEvent>.emitBufferedFallback(request: ChatRequest) {
        val resp = withJsCallCancellation {
            withContext(Dispatchers.IO) { chat(request.copy(stream = false, streamOptions = null)) }
        }
        val choice = resp.choices.firstOrNull()
        val message = choice?.message
        message?.reasoningContent?.takeIf { it.isNotEmpty() }?.let { send(StreamEvent.Reasoning(it)) }
        message?.reasoning?.takeIf { it.isNotEmpty() }?.let { send(StreamEvent.Reasoning(it)) }
        val content = (message?.content as? JsonPrimitive)?.contentOrNull.orEmpty()
        if (content.isNotEmpty()) send(StreamEvent.Content(content))
        send(
            StreamEvent.Completed(
                content = content,
                toolCalls = message?.toolCalls.orEmpty(),
                finishReason = choice?.finishReason,
                usage = resp.usage
            )
        )
    }

    override fun listModelInfo(): List<ModelInfo> = listModels().map { ModelInfo(id = it) }

    override fun listModels(): List<String> {
        if (spec?.supportsModelList == false) return emptyList()
        val raw = callJs("providerModels", null, modelsTimeoutMs)
            ?: throw IOException("插件供应商 $displayName 未实现 providerModels")
        val el = runCatching { chatJson.parseToJsonElement(raw) }.getOrNull()
            ?: throw IOException("providerModels 返回不是 JSON：${raw.take(200)}")
        if (el is JsonObject) {
            extractPluginError(el)?.let { err ->
                throw IOException("拉取模型失败: ${err.take(500)}")
            }
        }
        val arr = when (el) {
            is JsonArray -> el
            is JsonObject -> el["models"] as? JsonArray
            else -> null
        } ?: throw IOException("providerModels 应返回字符串数组")
        return arr.mapNotNull { item ->
            when (item) {
                is JsonPrimitive -> item.content.takeIf { it.isNotBlank() }
                is JsonObject -> (item["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                else -> null
            }
        }.filter { it.isNotBlank() }.distinct().sorted()
    }

    /** 当前供应商显示名（设置页 / 模型浮层用）。 */
    fun displayLabel(): String = displayName

    private fun extractPluginError(obj: JsonObject): String? {
        val raw = obj["error"] ?: return null
        return when (raw) {
            is JsonPrimitive -> raw.contentOrNull?.takeIf { it.isNotBlank() }
            is JsonObject -> (raw["message"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: raw.toString().takeIf { it.isNotBlank() }
            else -> raw.toString().takeIf { it.isNotBlank() }
        }
    }
}
