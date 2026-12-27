package com.mobileagent.ui.chat

import com.mobileagent.data.repo.ChatRepository
import com.mobileagent.model.MessageEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 会话分支：从某条消息分叉、以及分支与原会话的差异对比（1.23.43 从 ChatViewModel 抽出）。
 *
 * 只依赖 [ChatRepository] 与一个切会话回调，与消息流、运行状态无交集；
 * 会话标题文案由调用方注入（R.string 在 UI 层解析，控制器保持纯 JVM 可测）。
 */
internal class ChatBranchController(
    private val repository: ChatRepository,
    private val scope: CoroutineScope,
    /** 新会话没有可用标题时的兜底文案。 */
    private val fallbackTitle: String,
    /** 分支标题后缀，参数是原会话标题。 */
    private val branchTitle: (String) -> String,
    private val onSwitchSession: (Long) -> Unit
) {

    private val _diff = MutableStateFlow<BranchDiffState?>(null)
    val diff: StateFlow<BranchDiffState?> = _diff.asStateFlow()

    /** 加载代次：快速连续 load 时，旧任务的结果不得覆盖新任务的面板。 */
    private var loadGeneration = 0
    private var loadJob: Job? = null

    /** 从所选消息处创建分支并切换过去。 */
    fun branchFrom(currentSessionId: Long?, message: MessageEntity) {
        val sessionId = currentSessionId ?: return
        scope.launch {
            val newId = repository.branchSession(
                sessionId,
                message.id,
                fallbackTitle
            ) { base -> branchTitle(base) }
            onSwitchSession(newId)
        }
    }

    /** 载入分支差异：分支不存在或没有来源会话时清空对比面板。 */
    fun load(sessionId: Long) {
        val generation = ++loadGeneration
        loadJob?.cancel()
        // 切换会话/重新加载时先清空，异常分支直接 return 也不会残留上一次的 diff。
        _diff.value = null
        loadJob = scope.launch {
            val branch = repository.getSession(sessionId) ?: return@launch
            val baseId = branch.branchFromId ?: return@launch
            val base = repository.getSession(baseId) ?: return@launch
            val baseMessages = repository.sessionMessages(baseId)
            val branchMessages = repository.sessionMessages(sessionId)
            // 只有最新一次 load 才允许写入结果，避免旧会话的异步结果覆盖当前面板。
            if (generation != loadGeneration) return@launch
            _diff.value = BranchDiffState(
                baseTitle = base.title,
                branchTitle = branch.title,
                diff = diffMessages(baseMessages, branchMessages)
            )
        }
    }
}
