package com.mobileagent.agent.sidecar

import com.mobileagent.data.repo.MemoryCandidate
import com.mobileagent.data.repo.parseMemoryCandidates
import com.mobileagent.model.AppSettings
import com.mobileagent.model.ModelTask
import com.mobileagent.model.ROLE_SYSTEM
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.roleModelFor
import com.mobileagent.model.withRoleModel
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.supportsTemperature
import com.mobileagent.net.WireMessage
import com.mobileagent.util.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 记忆抽取的模型调用（P1 第 2 步从 [com.mobileagent.ui.chat.ChatViewModel.extractOneBlock] 抽出）。
 *
 * 只做一件事：喂 prompt 给 [ModelTask.MEMORY] 的模型，把返回文本解析成候选列表。
 * **不**读写任何仓库：游标推进（`setMemoryCursor`）、`decideIngest` / `applyIngest` 的落库决策
 * 全部留在 ViewModel —— 那里才有 persona、已有记忆池与会话游标的上下文。
 *
 * 解析复用 [parseMemoryCandidates]（`data.repo`，签名与单测口径不变）：它是纯函数，
 * 与 [MemoryCandidate] 的类定义同包，迁到这里只会造成两份实现互相漂移。
 */
internal sealed interface MemoryExtractResult {
    data class Success(val candidates: List<MemoryCandidate>) : MemoryExtractResult
    data object Failure : MemoryExtractResult
}

internal class MemorySidecar(
    private val clientFor: (AppSettings) -> OpenAiClient,
) {
    companion object {
        /**
         * 记忆抽取请求的 system 段。
         *
         * 只放「身份 + 输出纪律」，**不放抽取规则与素材**：规则与素材属于用户可在设置里覆盖的
         * `sidecarPrompts[memory]`（见 [SidecarPrompts.memory]），放进 system 会让覆盖失效。
         * 这里的内容刻意保持极简——它的唯一硬性职责是满足上游「首条消息必须是 system」的校验。
         */
        internal const val MEMORY_SYSTEM_PROMPT: String =
            "你是对话记忆抽取器。严格按用户消息中给出的格式与规则输出，不要输出任何额外解释。"
    }
    /**
     * 从一段 transcript 里抽 0–3 条长期记忆候选；请求失败或输出无法解析时返回空列表。
     *
     * [existingBlock] 是调用方拼好的「当前记忆库」块，随 prompt 一起送入，
     * 让模型判断该覆盖哪条 / 该废弃哪条，而不是只会追加。
     */
    suspend fun extract(
        modelSettings: AppSettings,
        transcript: String,
        existingBlock: String
    ): List<MemoryCandidate> = when (val res = extractResult(modelSettings, transcript, existingBlock)) {
        is MemoryExtractResult.Success -> res.candidates
        MemoryExtractResult.Failure -> emptyList()
    }

    /**
     * 区分「抽取成功但无候选」与「请求/解析失败」，避免失败时推进会话记忆游标。
     */
    suspend fun extractResult(
        modelSettings: AppSettings,
        transcript: String,
        existingBlock: String
    ): MemoryExtractResult {
        // 幂等解析：调用方已按 ModelTask.MEMORY 取过时结果不变，单独调用也拿得到任务模型。
        val settings = modelSettings.withRoleModel(modelSettings.roleModelFor(ModelTask.MEMORY))
        return try {
            val response = clientFor(settings).chatCancellable(
                ChatRequest(
                    model = settings.model,
                    // 首条必须是 system：部分上游对 messages[0].role != "system"
                    // 直接回 400 code=11128「first message is not system prompt」，
                    // 旁路会被 catch 吞成空列表——表现为「记忆抽取一直静默失败」。
                    // 这里把角色与输出纪律放进 system，指令正文与素材仍留在 user（用户可覆盖的那份）。
                    messages = listOf(
                        WireMessage(
                            role = ROLE_SYSTEM,
                            content = JsonPrimitive(MEMORY_SYSTEM_PROMPT)
                        ),
                        WireMessage(
                            role = ROLE_USER,
                            content = JsonPrimitive(settings.effectiveSidecarPrompts().memory(existingBlock, transcript))
                        )
                    ),
                    temperature = if (supportsTemperature(settings.model)) 0.3 else null,
                    stream = false
                )
            )
            val text = (response.choices.firstOrNull()?.message?.content as? JsonPrimitive)?.contentOrNull.orEmpty()
            MemoryExtractResult.Success(parseMemoryCandidates(text))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 抽取是后台旁路：失败不打断对话，也不在这里补落库（随后由 ViewModel 决定游标）。
            AppLog.info(
                "memory",
                "extract-failed sidecar=memory reason=${e.message ?: e::class.simpleName}"
            )
            MemoryExtractResult.Failure
        }
    }
}