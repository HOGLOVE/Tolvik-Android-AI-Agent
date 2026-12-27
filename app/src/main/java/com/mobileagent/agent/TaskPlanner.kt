package com.mobileagent.agent

import com.mobileagent.agent.sidecar.SidecarPrompts
import com.mobileagent.agent.sidecar.effectiveSidecarPrompts
import com.mobileagent.model.AppSettings
import com.mobileagent.model.ModelTask
import com.mobileagent.model.roleModelFor
import com.mobileagent.model.withRoleModel
import com.mobileagent.model.ROLE_SYSTEM
import com.mobileagent.model.ROLE_USER
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.WireMessage
import com.mobileagent.net.supportsTemperature
import com.mobileagent.util.AppLog
import com.mobileagent.util.WireJson
import com.mobileagent.util.parseHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 任务规划旁路（P2-7②）：建档之后、模型动手之前，先用便宜模型把任务拆成步骤，
 * 写进 [com.mobileagent.model.TaskStateEntity.planJson]。
 *
 * 为什么需要：P2-7① 只在状态块里「要求」模型自己调 task(plan)，实测覆盖率很低——
 * 模型把那段当背景说明直接跳过。这里替它把计划做出来，模型第一轮就能看到步骤表。
 *
 * 与 [SummaryManager] 同构：只持有构造参数 [clientFactory]，无 android 依赖，
 * 不写数据库（写库由 [AgentRunner] 负责），失败安全（失败返回 null，绝不阻断主流程）。
 */
internal open class TaskPlanner(
    private val clientFactory: (baseUrl: String, apiKey: String, apiPath: String, headers: Map<String, String>) -> OpenAiClient,
    private val settingsClientFactory: ((AppSettings) -> OpenAiClient)? = null
) {
    /**
     * 生成步骤描述列表；失败返回 null（不阻断对话）。
     *
     * @param userText 任务原文（= 任务目标）
     * @param texts 提示词注入源（文案不硬编码在本类）
     * @param settings 取模型与连接参数（模型取值链与 [SummaryManager.compressContext] 一致）
     */
    suspend open fun plan(
        userText: String,
        texts: AgentTexts,
        settings: AppSettings
    ): List<String>? = runCatching {
        val modelSettings = settings.withRoleModel(settings.roleModelFor(ModelTask.PLAN))
        val model = modelSettings.model
        val client = settingsClientFactory?.invoke(modelSettings) ?: clientFactory(
            modelSettings.baseUrl,
            modelSettings.apiKey,
            modelSettings.apiPath,
            parseHeaders(modelSettings.extraHeaders)
        )
        // 提示词优先级：用户在设置里的覆盖 > texts 注入的实现 > SidecarPrompts.Default。
        // effectiveSidecarPrompts() 的 base 参数就是为此留的：默认 AgentTexts 的
        // plannerPrompt 直接等于 SidecarPrompts.Default.plan（见 AgentTexts.Default），
        // 所以无覆盖时行为与新增开关前逐字节一致；而测试/子代理注入的 texts 也不会被
        // 「默认实现」悄悄顶掉。
        val base = SidecarPrompts.Default.copy(plan = texts.plannerPrompt)
        val prompt = settings.effectiveSidecarPrompts(base).plan(userText)
        val response = client.chatCancellable(
            ChatRequest(
                model = model,
                // 首条必须是 system（与 SummaryManager / MemorySidecar 同一判据）：
                // 部分上游对 messages[0].role != "system" 回 400 code=11128。
                messages = listOf(
                    WireMessage(role = ROLE_SYSTEM, content = JsonPrimitive(PLAN_SYSTEM_PROMPT)),
                    WireMessage(role = ROLE_USER, content = JsonPrimitive(prompt))
                ),
                temperature = if (supportsTemperature(model)) 0.2 else null,
                stream = false
            )
        )
        val raw = response.choices.firstOrNull()?.message?.content
            .let { (it as? JsonPrimitive)?.contentOrNull }
            .orEmpty()
        parseSteps(raw).takeIf { it.isNotEmpty() }
    }.getOrElse { error ->
        // 取消不是「规划失败」：原样抛出，否则用户停止生成后本流程还会继续跑
        if (error is CancellationException) throw error
        AppLog.error("planner", "任务规划失败：${error.message ?: error::class.simpleName}")
        null
    }

    companion object {
        /** 最多采纳多少条步骤（防模型给出巨型计划吃满状态块预算）。 */
        const val MAX_STEPS = 12

        /**
         * 规划请求的 system 段；职责同 [SummaryManager.SUMMARY_SYSTEM_PROMPT]——
         * 满足上游「首条必须是 system」的校验（否则 400 code=11128）。
         * 规划格式与任务原文仍在 user 段，用户覆盖 `sidecarPrompts[plan]` 不受影响。
         */
        internal const val PLAN_SYSTEM_PROMPT: String =
            "你是任务规划器。严格按用户消息中给出的格式输出步骤，不要输出任何额外解释。"

        private val json = WireJson.tolerant

        /** 解析模型返回的步骤列表；坏数据一律当「没规划出来」，不抛。 */
        fun parseSteps(raw: String): List<String> {
            val cleaned = stripFence(raw).trim()
            if (cleaned.isEmpty()) return emptyList()
            // ① 整体就是数组：["a","b"]
            decodeArray(cleaned)?.let { return it }
            // ② 整体是对象：{"steps":["a","b"]}
            decodeObjectSteps(cleaned)?.let { return it }
            // ③ 数组夹在解释文字里：取第一个 [ 到最后一个 ]
            val start = cleaned.indexOf('[')
            val end = cleaned.lastIndexOf(']')
            if (start >= 0 && end > start) decodeArray(cleaned.substring(start, end + 1))?.let { return it }
            return emptyList()
        }

        /** 去掉模型爱加的 ```json / ``` 围栏。 */
        private fun stripFence(raw: String): String {
            var text = raw.trim()
            if (!text.startsWith("```")) return text
            text = text.removePrefix("```")
            val newline = text.indexOf('\n')
            // 围栏语言标记（json / javascript 等）独占第一行时整行丢掉
            if (newline >= 0 && !text.substring(0, newline).contains('{') && !text.substring(0, newline).contains('[')) {
                text = text.substring(newline + 1)
            }
            val end = text.lastIndexOf("```")
            if (end >= 0) text = text.substring(0, end)
            return text.trim()
        }

        private fun decodeArray(text: String): List<String>? = runCatching {
            json.decodeFromString(ListSerializer(String.serializer()), text)
        }.getOrNull()?.map { it.trim() }?.filter { it.isNotEmpty() }

        private fun decodeObjectSteps(text: String): List<String>? = runCatching {
            val obj = json.decodeFromString(JsonObject.serializer(), text)
            val steps = obj["steps"] ?: obj["plan"] ?: return null
            json.decodeFromString(
                ListSerializer(String.serializer()),
                steps.toString()
            )
        }.getOrNull()?.map { it.trim() }?.filter { it.isNotEmpty() }
    }
}
