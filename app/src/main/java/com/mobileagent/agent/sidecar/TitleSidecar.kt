package com.mobileagent.agent.sidecar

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
 * 自动会话标题的模型调用（P1 第 2 步从 [com.mobileagent.ui.chat.ChatViewModel] 抽出）。
 *
 * 只负责「问模型要一句话 + 清洗成合法标题」这一段，**不**碰任何会话策略：
 * `AutoTitleGate`、次数上限、`claimTitleAttempt` 的 CAS、落库与人工标题保护全部留在 ViewModel。
 * 因此这里没有 sessionId / attempts 上下文，失败一律 [generate] 返回 null 由调用方决定兜底与终态。
 *
 * [clientFor] 与 [com.mobileagent.agent.SummaryManager.settingsClientFactory] 同一注入风格：
 * 生产用 `locator.createPooledProviderClientForSettings`，单测可喂一个不触网的假 client。
 */
internal class TitleSidecar(
    private val clientFor: (AppSettings) -> OpenAiClient,
) {
    /**
     * 按 [ModelTask.TITLE] 的模型生成标题；失败（异常 / 空内容 / 清洗后为空）返回 null。
     *
     * [modelSettings] 通常已由调用方按角色解析过；这里再解析一次是幂等的（
     * [withRoleModel] 对同一引用重复应用结果不变），单独调用该组件时也能拿到任务模型。
     */
    suspend fun generate(modelSettings: AppSettings, userText: String, assistantText: String): String? {
        val settings = modelSettings.withRoleModel(modelSettings.roleModelFor(ModelTask.TITLE))
        return try {
            val response = clientFor(settings).chatCancellable(
                ChatRequest(
                    model = settings.model,
                    // 首条必须是 system（与 SummaryManager / TaskPlanner / MemorySidecar 同一判据），
                    // 否则 WorkBuddy 等严格校验渠道直接回 400 code=11128。
                    messages = listOf(
                        WireMessage(
                            role = ROLE_SYSTEM,
                            content = JsonPrimitive("You generate a concise session title (no quotes, no trailing punctuation). Output only the title.")
                        ),
                        WireMessage(
                            role = ROLE_USER,
                            content = JsonPrimitive(settings.effectiveSidecarPrompts().title(userText, assistantText))
                        )
                    ),
                    temperature = if (supportsTemperature(settings.model)) 0.2 else null,
                    stream = false,
                    // 96：中文标题在 48 token 上常被截成半句。仍不传 reasoningEffort，
                    // 保持 null（供应商之间对 reasoning_effort 的取值容忍度不同，自拼会 400）。
                    maxTokens = 160
                )
            )
            val message = response.choices.firstOrNull()?.message
            // 推理模型有时把内容放在 reasoning_content、content 为空；两条都空才是真空。
            // 不再回退到 reasoningContent：避免思考模型在 maxTokens 耗尽时把思考草稿直接当标题。
            val raw = (message?.content as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            if (raw == null) {
                AppLog.info("chat-title", "empty-content sidecar=title reason=raw-blank")
                null
            } else {
                cleanGeneratedSessionTitle(raw).also { cleaned ->
                    if (cleaned == null) {
                        AppLog.info("chat-title", "empty-content sidecar=title reason=cleaned-out")
                    }
                }
            }
        } catch (e: CancellationException) {
            // 取消不是「标题生成失败」：原样抛出让调用方的协程正常结束。
            throw e
        } catch (e: Exception) {
            AppLog.info("chat-title", "http-error sidecar=title reason=${e.message ?: e::class.simpleName}")
            null
        }
    }
}