package com.mobileagent.ui.chat

import com.mobileagent.agent.sidecar.MemoryExtractResult
import com.mobileagent.agent.sidecar.MemorySidecar
import com.mobileagent.agent.sidecar.SidecarKind
import com.mobileagent.agent.sidecar.TitleSidecar
import com.mobileagent.agent.sidecar.isSidecarEnabled
import com.mobileagent.data.repo.ChatRepository
import com.mobileagent.data.repo.MEMORY_MAX_PROMPT_ITEMS
import com.mobileagent.data.repo.MemoryRepository
import com.mobileagent.data.repo.decideIngest
import com.mobileagent.model.AppSettings
import com.mobileagent.model.ModelTask
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.SESSION_TITLE_SOURCE_AUTO
import com.mobileagent.model.SESSION_TITLE_SOURCE_FALLBACK
import com.mobileagent.model.SESSION_TITLE_STATE_FAILED
import com.mobileagent.model.SESSION_TITLE_STATE_PENDING
import com.mobileagent.model.STATUS_OK
import com.mobileagent.model.roleModelFor
import com.mobileagent.model.withRoleModel
import com.mobileagent.util.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * 一次自动命名的资格快照：从数据库读出的旧 (titleState, titleAttempts)。
 *
 * 两个值都要一路传到 [ChatPostProcessor.generateSessionTitle]：它们既是 CAS
 * （[com.mobileagent.data.db.SessionDao.claimTitleAttempt]）的期望值，也是「这轮到底该不该调模型」的唯一判据。
 */
internal data class AutoTitleGate(val state: String, val attempts: Int)

/**
 * 对话回合结束后的异步后处理：自动/手动标题生成 + 长期记忆增量提炼。
 *
 * 从 `ChatViewModel` 抽出，保持标题状态机与记忆游标策略与主会话状态流解耦。
 * `titleSidecarProvider` / `memorySidecarProvider` 采用懒读取回调，保证单元测试在
 * ViewModel 构造后替换 `internal var titleSidecar / memorySidecar` 时立即生效。
 */
internal class ChatPostProcessor(
    private val scope: CoroutineScope,
    private val chatRepository: ChatRepository,
    private val memoryRepository: MemoryRepository,
    private val titleSidecarProvider: () -> TitleSidecar,
    private val memorySidecarProvider: () -> MemorySidecar,
    private val effectiveSettings: () -> AppSettings
) {
    /**
     * 第 1 轮成功后按真实问答生成标题（幂等）。
     *
     * 顺序刻意是「先抢 CAS 再动模型」：抢不到（并发另一轮、同轮重复回调、用户刚改过名）直接返回，
     * 不重复烧一次请求。抢到后库里 attempts 已经是「旧值 + 1」，后续用它判失败上限。
     */
    fun generateSessionTitle(
        sessionId: Long,
        userText: String,
        assistantMessageId: Long,
        settings: AppSettings,
        gate: AutoTitleGate,
        allowUserOverride: Boolean = false
    ) {
        if (!settings.isSidecarEnabled(SidecarKind.TITLE)) {
            AppLog.info(
                "chat-title",
                "disabled session=$sessionId reason=sidecar-switch-off state=${gate.state}"
            )
            return
        }
        if (userText.isBlank()) {
            AppLog.info(
                "chat-title",
                "skip=blank-user-text session=$sessionId state=${gate.state} attempts=${gate.attempts}"
            )
            return
        }
        scope.launch {
            val assistant = try {
                chatRepository.sessionMessages(sessionId)
                    .firstOrNull { it.id == assistantMessageId && it.role == ROLE_ASSISTANT }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.error(
                    "chat-title",
                    "skip=assistant-read-failed session=$sessionId reason=${e.message ?: e::class.simpleName}", e
                )
                null
            }
            if (assistant == null || assistant.status != STATUS_OK || assistant.content.isBlank()) {
                AppLog.info(
                    "chat-title",
                    "skip=assistant-unusable session=$sessionId state=${gate.state} attempts=${gate.attempts}"
                )
                return@launch
            }
            val claimed = try {
                chatRepository.claimTitleAttempt(sessionId, gate.state, gate.attempts)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.error(
                    "chat-title",
                    "claim-failed session=$sessionId reason=exception detail=${e.message ?: e::class.simpleName}", e
                )
                return@launch
            }
            if (!claimed) {
                AppLog.info("chat-title", "skip=claim-failed session=$sessionId attempts=${gate.attempts}")
                return@launch
            }
            val attemptsUsed = gate.attempts + 1

            var failure: String? = null
            val modelSettings = settings.withRoleModel(settings.roleModelFor(ModelTask.TITLE))
            val aiTitle = titleSidecarProvider().generate(modelSettings, userText, assistant.content).also { ai ->
                if (ai == null) {
                    failure = "no-title"
                    AppLog.info("chat-title", "no-title session=$sessionId attempts=$attemptsUsed")
                }
            }

            val fallback = fallbackSessionTitle(userText)
            val title = aiTitle ?: fallback
            if (title != null) {
                commitGeneratedTitle(
                    sessionId = sessionId,
                    title = title,
                    source = if (aiTitle != null) SESSION_TITLE_SOURCE_AUTO else SESSION_TITLE_SOURCE_FALLBACK,
                    attemptsUsed = attemptsUsed,
                    allowUserOverride = allowUserOverride
                )
                return@launch
            }
            if (attemptsUsed >= MAX_TITLE_ATTEMPTS) {
                runCatching { chatRepository.markTitleFailed(sessionId) }
                    .onFailure { e ->
                        if (e is CancellationException) throw e
                        AppLog.error("chat-title", "mark-failed-exception session=$sessionId", e)
                    }
                AppLog.info(
                    "chat-title",
                    "fail session=$sessionId reason=${failure ?: "no-title"} attempts=$attemptsUsed state=$SESSION_TITLE_STATE_FAILED"
                )
            } else {
                AppLog.info(
                    "chat-title",
                    "fail session=$sessionId reason=${failure ?: "no-title"} attempts=$attemptsUsed state=$SESSION_TITLE_STATE_PENDING"
                )
            }
        }
    }

    private suspend fun commitGeneratedTitle(
        sessionId: Long,
        title: String,
        source: String,
        attemptsUsed: Int,
        allowUserOverride: Boolean = false
    ) {
        val committed = try {
            chatRepository.commitAutoTitle(
                sessionId, title, source, allowUserOverride = allowUserOverride
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.error(
                "chat-title",
                "commit-failed session=$sessionId source=$source reason=${e.message ?: e::class.simpleName}", e
            )
            return
        }
        if (committed) {
            AppLog.info("chat-title", "done session=$sessionId source=$source len=${title.length} attempts=$attemptsUsed")
        } else {
            AppLog.info("chat-title", "skip=commit-rejected session=$sessionId source=$source reason=user-renamed")
        }
    }

    /** 用户手动「重新生成标题」（抽屉长按菜单入口）。 */
    fun regenerateSessionTitle(sessionId: Long, overwriteUserTitle: Boolean = false) {
        scope.launch {
            val reset = try {
                chatRepository.resetTitleForRegeneration(sessionId, overwriteUserTitle)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.error(
                    "chat-title",
                    "regenerate-skip session=$sessionId reason=reset-failed detail=${e.message ?: e::class.simpleName}", e
                )
                return@launch
            }
            if (reset == 0) {
                val titleSource = try {
                    chatRepository.getSession(sessionId)?.titleSource
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLog.error(
                        "chat-title",
                        "regenerate-skip session=$sessionId reason=session-read-failed " +
                            "detail=${e.message ?: e::class.simpleName}", e
                    )
                    return@launch
                }
                if (titleSource == "user") {
                    AppLog.info(
                        "chat-title",
                        "regenerate-skip session=$sessionId reason=user-source-locked hint=needs-confirm " +
                            "overwriteUser=$overwriteUserTitle"
                    )
                } else {
                    AppLog.info(
                        "chat-title",
                        "regenerate-skip session=$sessionId reason=missing-session " +
                            "overwriteUser=$overwriteUserTitle"
                    )
                }
                return@launch
            }
            val messages = try {
                chatRepository.sessionMessages(sessionId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.error(
                    "chat-title",
                    "regenerate-skip session=$sessionId reason=messages-read-failed detail=${e.message ?: e::class.simpleName}", e
                )
                return@launch
            }
            val userText = messages.firstOrNull { it.role == ROLE_USER }?.content
            val assistantMessageId = messages.lastOrNull {
                it.role == ROLE_ASSISTANT && it.status == STATUS_OK && it.content.isNotBlank()
            }?.id
            if (userText.isNullOrBlank() || assistantMessageId == null) {
                AppLog.info(
                    "chat-title",
                    "regenerate-skip session=$sessionId reason=no-user-text-or-assistant " +
                        "state=$SESSION_TITLE_STATE_PENDING attempts=0"
                )
                return@launch
            }
            AppLog.info(
                "chat-title",
                "regenerate session=$sessionId state=$SESSION_TITLE_STATE_PENDING attempts=0 " +
                    "overwriteUser=$overwriteUserTitle"
            )
            generateSessionTitle(
                sessionId = sessionId,
                userText = userText,
                assistantMessageId = assistantMessageId,
                settings = effectiveSettings(),
                gate = AutoTitleGate(SESSION_TITLE_STATE_PENDING, 0),
                allowUserOverride = overwriteUserTitle
            )
        }
    }

    /** 对话结束后自动抽取 0–3 条长期记忆（默认关；失败静默）。 */
    fun summarizeMemories(sessionId: Long, settings: AppSettings, personaId: Long?) {
        if (!settings.isSidecarEnabled(SidecarKind.MEMORY)) return
        scope.launch {
            runCatching {
                val cursor = chatRepository.memoryCursor(sessionId)
                val fresh = chatRepository.sessionMessages(sessionId)
                    .filter { it.role == ROLE_USER || it.role == ROLE_ASSISTANT }
                    .filter { it.id > cursor }
                if (fresh.size < 2) return@launch
                val blocks = buildList<Pair<String, Long>> {
                    var current = StringBuilder()
                    var blockMaxId = 0L
                    for (m in fresh.asReversed()) {
                        val line = "${m.role}: ${m.content.take(EXTRACT_PER_MSG_CHARS)}\n"
                        if (current.length + line.length > EXTRACT_BLOCK_CHARS && current.isNotEmpty()) {
                            add(current.toString() to blockMaxId)
                            current = StringBuilder()
                            blockMaxId = 0L
                            if (size >= EXTRACT_MAX_BLOCKS) break
                        }
                        current.append(line)
                        if (m.id > blockMaxId) blockMaxId = m.id
                    }
                    if (current.isNotEmpty() && size < EXTRACT_MAX_BLOCKS) {
                        add(current.toString() to blockMaxId)
                    }
                }.asReversed()
                if (blocks.isEmpty()) return@launch

                val modelSettings = settings.withRoleModel(settings.roleModelFor(ModelTask.MEMORY))
                val existing = try {
                    memoryRepository.enabledFor(personaId)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }.take(MEMORY_MAX_PROMPT_ITEMS)
                val existingBlock = if (existing.isEmpty()) {
                    "当前记忆库为空。"
                } else {
                    "当前记忆库（[id] 内容）：\n" +
                        existing.joinToString("\n") { "[${it.id}] ${it.content}" }
                }
                var lastSucceededId: Long? = null
                for ((transcript, blockMaxId) in blocks) {
                    val ok = extractOneBlock(
                        transcript = transcript,
                        existingBlock = existingBlock,
                        settings = modelSettings,
                        personaId = personaId
                    )
                    if (!ok) break
                    if (blockMaxId > (lastSucceededId ?: 0L)) {
                        lastSucceededId = blockMaxId
                    }
                }
                lastSucceededId?.let { id ->
                    runCatching { chatRepository.setMemoryCursor(sessionId, id) }
                        .onFailure { if (it is CancellationException) throw it }
                }
            }.onFailure { if (it is CancellationException) throw it }
        }
    }

    private suspend fun extractOneBlock(
        transcript: String,
        existingBlock: String,
        settings: AppSettings,
        personaId: Long?
    ): Boolean {
        if (!settings.isSidecarEnabled(SidecarKind.MEMORY)) return false
        val result = memorySidecarProvider().extractResult(settings, transcript, existingBlock)
        val candidates = when (result) {
            is MemoryExtractResult.Success -> result.candidates
            MemoryExtractResult.Failure -> return false
        }
        val pool = try {
            memoryRepository.enabledFor(personaId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        candidates.forEach { candidate ->
            runCatching {
                memoryRepository.applyIngest(
                    decideIngest(candidate, pool),
                    personaId
                )
            }.onFailure { if (it is CancellationException) throw it }
        }
        return true
    }

    internal companion object {
        const val MAX_TITLE_ATTEMPTS = 3
        const val EXTRACT_BLOCK_CHARS = 6_000
        const val EXTRACT_PER_MSG_CHARS = 1_200
        const val EXTRACT_MAX_BLOCKS = 3
    }
}
