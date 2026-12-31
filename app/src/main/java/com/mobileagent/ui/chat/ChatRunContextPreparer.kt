package com.mobileagent.ui.chat

import com.mobileagent.ServiceLocator
import com.mobileagent.agent.SkillCatalog
import com.mobileagent.agent.currentRunRecallConfigOr
import com.mobileagent.data.prefs.memoryRecallConfig
import com.mobileagent.data.workspace.Workspace
import com.mobileagent.model.AppSettings
import com.mobileagent.model.Attachment
import com.mobileagent.model.PersonaEntity
import com.mobileagent.model.SESSION_TITLE_STATE_PENDING
import com.mobileagent.util.AppLog
import com.mobileagent.util.runCatchingCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * 一轮对话的初始化结果：本轮提示词、注入的记忆与自动命名资格（从 [ChatViewModel] 抽出）。
 *
 * 字段赋值顺序即原局部变量的求值顺序，不要重排（自动命名资格必须在写库前取）。
 */
internal class RunContext(
    /** 本轮允许自动命名时带上库里的旧 (state, attempts)；null = 本轮没资格。 */
    val autoTitleGate: AutoTitleGate?,
    val personaPrompt: String,
    val memories: List<String>,
    val injectedCount: Int,
    /**
     * 本轮相关技能的注入文本（1.23.97）：由 [SkillCatalog.renderRelevant] 渲染，
     * 空串 = 本轮无命中，不注入。不拼进 [personaPrompt]，走独立 system 消息通道以保护前缀缓存。
     */
    val skillRelevantText: String
)

/**
 * 组装单轮对话运行上下文（自动命名资格、文本附件镜像、技能/插件提示词与记忆检索）的协作者。
 */
internal class ChatRunContextPreparer(
    private val locator: ServiceLocator,
    private val scope: CoroutineScope,
    private val attachmentManager: ChatAttachmentManager,
    private val expandPromptVars: (String, AppSettings, PersonaEntity?) -> String
) {
    suspend fun prepare(
        sessionId: Long,
        text: String,
        attachments: List<Attachment>,
        settings: AppSettings,
        activePersona: PersonaEntity?,
        workspace: Workspace
    ): RunContext {
        val autoTitleGate = try {
            locator.chatRepository.getSession(sessionId)?.let { session ->
                when {
                    session.titleState != SESSION_TITLE_STATE_PENDING -> null
                    session.titleAttempts >= ChatPostProcessor.MAX_TITLE_ATTEMPTS -> {
                        AppLog.info(
                            "chat-title",
                            "gate=skip session=$sessionId state=${session.titleState} " +
                                "attempts=${session.titleAttempts} reason=attempts-exhausted"
                        )
                        null
                    }
                    else -> AutoTitleGate(session.titleState, session.titleAttempts)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.error(
                "chat-title",
                "gate=skip session=$sessionId reason=read-failed detail=${e.message ?: e::class.simpleName}",
                e
            )
            null
        }
        attachmentManager.mirrorTextAttachmentsToWorkspace(attachments, workspace)
        val skills = locator.extensionRepository.enabledSkills()
        val skillCatalog = SkillCatalog.render(skills)
        val skillRelevantText = SkillCatalog.renderRelevant(
            SkillCatalog.selectRelevant(skills, text)
        )
        val pluginBlock = locator.extensionRepository.enabledPluginPrompts()
            .joinToString("") { "\n\n$it" }
        val personaPrompt = expandPromptVars(
            activePersona?.systemPrompt?.takeIf { it.isNotBlank() } ?: settings.systemPrompt,
            settings,
            activePersona
        ) + skillCatalog + pluginBlock
        val recallConfig = currentRunRecallConfigOr { locator.settingsStore.memoryRecallConfig() }
        val recalled = locator.memoryRepository.selectDetailed(
            locator.memoryRepository.enabledFor(activePersona),
            text,
            recallConfig
        )
        val memories = recalled.map { it.memory.content }
        locator.rememberRunMemories(sessionId, memories)
        val injectedCount = memories.size
        if (recalled.isNotEmpty()) {
            val usedIds = recalled.map { it.memory.id }
            scope.launch {
                runCatchingCancellable { locator.memoryRepository.bumpUsage(usedIds) }
            }
        }
        return RunContext(autoTitleGate, personaPrompt, memories, injectedCount, skillRelevantText)
    }
}
