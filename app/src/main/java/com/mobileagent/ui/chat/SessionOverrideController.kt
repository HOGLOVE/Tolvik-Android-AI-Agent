package com.mobileagent.ui.chat

import com.mobileagent.R
import com.mobileagent.data.prefs.*
import com.mobileagent.data.repo.ChatRepository
import com.mobileagent.model.PerfMode
import com.mobileagent.model.SessionOverride
import com.mobileagent.model.ThinkingLevel
import com.mobileagent.model.ToolTransportPreference
import com.mobileagent.model.resolveProviderSlot
import com.mobileagent.model.saveCurrentProviderInto
import com.mobileagent.model.selectModelInto
import com.mobileagent.util.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 会话级运行参数覆盖控制器（模型 / 思考档 / 执行节奏 / 图像与视频模型 / 搜索与工具传输模式）。
 *
 * 从 `ChatViewModel` 抽出，统一维护「有会话写会话覆盖、空态回写全局默认」的一致策略。
 */
internal class SessionOverrideController(
    private val scope: CoroutineScope,
    private val settingsStore: SettingsStore,
    private val chatRepository: ChatRepository,
    private val state: MutableStateFlow<ChatUiState>,
    private val str: (Int, Array<out Any>) -> String
) {
    fun toggleSearchMode() {
        scope.launch {
            val next = !state.value.settings.searchEnabled
            settingsStore.setSearchEnabled(next)
        }
    }

    fun setToolTransportPreference(preference: ToolTransportPreference) {
        scope.launch { settingsStore.setToolTransportPreference(preference) }
    }

    fun setThinkingLevel(level: ThinkingLevel) {
        scope.launch { writeSessionOverride(thinkingLevel = level) }
    }

    fun setModel(model: String) {
        scope.launch { writeSessionOverride(model = model) }
    }

    fun setPerfMode(mode: PerfMode) {
        scope.launch { writeSessionOverride(perfMode = mode) }
    }

    fun clearSessionOverride() {
        scope.launch {
            val id = state.value.sessionId ?: return@launch
            chatRepository.updateRunOverrides(id, SessionOverride.NONE)
            state.update { if (it.sessionId == id) it.copy(sessionOverride = SessionOverride.NONE) else it }
        }
    }

    fun clearModelOverride() {
        scope.launch {
            val id = state.value.sessionId ?: return@launch
            val next = state.value.sessionOverride.copy(providerId = null, model = null)
            chatRepository.updateRunOverrides(id, next)
            state.update { if (it.sessionId == id) it.copy(sessionOverride = next) else it }
        }
    }

    fun clearThinkingOverride() {
        scope.launch {
            val id = state.value.sessionId ?: return@launch
            val next = state.value.sessionOverride.copy(thinkingLevel = null)
            chatRepository.updateRunOverrides(id, next)
            state.update { if (it.sessionId == id) it.copy(sessionOverride = next) else it }
        }
    }

    fun setImageModel(model: String) {
        scope.launch {
            val id = state.value.sessionId ?: return@launch
            val next = state.value.sessionOverride.copy(imageModel = model.trim().ifBlank { null })
            chatRepository.updateRunOverrides(id, next)
            state.update { if (it.sessionId == id) it.copy(sessionOverride = next) else it }
        }
    }

    fun clearImageModelOverride() {
        scope.launch {
            val id = state.value.sessionId ?: return@launch
            val next = state.value.sessionOverride.copy(imageModel = null)
            chatRepository.updateRunOverrides(id, next)
            state.update { if (it.sessionId == id) it.copy(sessionOverride = next) else it }
        }
    }

    fun setVideoModel(model: String) {
        scope.launch {
            val id = state.value.sessionId ?: return@launch
            val next = state.value.sessionOverride.copy(videoModel = model.trim().ifBlank { null })
            chatRepository.updateRunOverrides(id, next)
            state.update { if (it.sessionId == id) it.copy(sessionOverride = next) else it }
        }
    }

    fun clearVideoModelOverride() {
        scope.launch {
            val id = state.value.sessionId ?: return@launch
            val next = state.value.sessionOverride.copy(videoModel = null)
            chatRepository.updateRunOverrides(id, next)
            state.update { if (it.sessionId == id) it.copy(sessionOverride = next) else it }
        }
    }

    /**
     * 在对话内选模型（会话级）：写回目标供应商条目记忆 + 写本会话覆盖；
     * 空态（没有会话）下退回全局设置。
     */
    fun chooseModel(providerId: String, model: String) {
        val current = state.value.settings
        val target = providerId.trim().ifBlank { current.providerId }
        val name = model.trim()
        scope.launch {
            try {
                val configs = selectModelInto(
                    saveCurrentProviderInto(current.providerConfigs, current),
                    target,
                    name
                )
                val targetCfg = configs.firstOrNull { it.providerId == target }
                if (target != current.providerId &&
                    (targetCfg == null || targetCfg.apiKey.isBlank() || targetCfg.baseUrl.isBlank())
                ) {
                    state.update {
                        it.copy(
                            error = str(R.string.chat_model_switch_failed, arrayOf(str(R.string.chat_need_api_key, emptyArray())))
                        )
                    }
                    return@launch
                }
                settingsStore.setProviderConfigs(configs)
                val sessionId = state.value.sessionId
                if (sessionId == null) {
                    if (target != current.providerId) {
                        settingsStore.switchProviderSlot(resolveProviderSlot(configs, target))
                    }
                    settingsStore.setModel(name)
                } else {
                    val next = state.value.sessionOverride.merge(providerId = target, model = name)
                    chatRepository.updateRunOverrides(sessionId, next)
                    state.update { if (it.sessionId == sessionId) it.copy(sessionOverride = next) else it }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.error("ChatViewModel", "切换模型失败（provider=$target, model=$name）", error)
                state.update {
                    it.copy(
                        error = str(
                            R.string.chat_model_switch_failed,
                            arrayOf(error.message ?: str(R.string.chat_unknown_error, emptyArray()))
                        )
                    )
                }
            }
        }
    }

    private suspend fun writeSessionOverride(
        providerId: String? = null,
        model: String? = null,
        thinkingLevel: ThinkingLevel? = null,
        perfMode: PerfMode? = null
    ) {
        val id = state.value.sessionId
        if (id == null) {
            when {
                model != null -> settingsStore.setModel(model)
                thinkingLevel != null -> settingsStore.setThinkingLevel(thinkingLevel)
                perfMode != null -> settingsStore.setPerfMode(perfMode)
            }
            return
        }
        val next = state.value.sessionOverride.merge(
            providerId = providerId ?: state.value.sessionOverride.providerId,
            model = model ?: state.value.sessionOverride.model,
            thinkingLevel = thinkingLevel ?: state.value.sessionOverride.thinkingLevel,
            perfMode = perfMode ?: state.value.sessionOverride.perfMode
        )
        chatRepository.updateRunOverrides(id, next)
        state.update { if (it.sessionId == id) it.copy(sessionOverride = next) else it }
    }
}
