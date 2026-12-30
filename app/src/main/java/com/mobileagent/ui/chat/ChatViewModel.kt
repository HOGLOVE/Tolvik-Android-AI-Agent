package com.mobileagent.ui.chat

import com.mobileagent.data.prefs.themeSettings

import com.mobileagent.data.prefs.*
import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineStart
import com.mobileagent.R
import com.mobileagent.ServiceLocator
import com.mobileagent.data.repo.ChatRepository
import com.mobileagent.agent.AgentEvent
import com.mobileagent.agent.SubAgentRun
import com.mobileagent.agent.sidecar.MemorySidecar
import com.mobileagent.agent.sidecar.TitleSidecar
import com.mobileagent.agent.currentRunRecallConfigOr
import com.mobileagent.data.task.TaskSnapshot
import com.mobileagent.data.task.TaskStateBlock
import com.mobileagent.data.task.TaskStep
import com.mobileagent.agent.ToolDecision
import com.mobileagent.util.humanizeError
import com.mobileagent.util.AppLog
import com.mobileagent.util.SearchQuery
import com.mobileagent.util.mergePromptIntoInput
import com.mobileagent.model.ToolTransportPreference
import com.mobileagent.model.AppSettings
import com.mobileagent.model.Attachment
import com.mobileagent.model.DEFAULT_PERSONA_ID
import com.mobileagent.model.decodeAttachments
import com.mobileagent.model.effectiveTools
import com.mobileagent.model.mergeInto
import com.mobileagent.model.ThinkingLevel
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.PerfMode
import com.mobileagent.model.PersonaEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.STATUS_OK
import com.mobileagent.model.SessionEntity
import com.mobileagent.model.SESSION_TITLE_STATE_PENDING
import com.mobileagent.model.SessionOverride
import com.mobileagent.model.runOverride
import com.mobileagent.model.withRunOverrides
import com.mobileagent.model.ToolCallEntity
import com.mobileagent.net.NativeToolProgress
import com.mobileagent.share.SharePayload
import com.mobileagent.voice.Speaker
import com.mobileagent.voice.appendVoiceText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

data class ChatUiState(
    val sessionId: Long? = null,
    val sessions: List<SessionEntity> = emptyList(),
    /** 处于「被手动停止、尚未完成」状态的会话 id（抽屉里打 ⚡ 徽标）。 */
    val interruptedSessionIds: Set<Long> = emptySet(),
    val messages: List<MessageEntity> = emptyList(),
    val toolCalls: List<ToolCallEntity> = emptyList(),
    val input: String = "",
    val running: Boolean = false,
    val currentRound: Int = 0,
    val maxRounds: Int = 0,
    val error: String? = null,
    val settings: AppSettings = AppSettings(),
    val sidebarOpen: Boolean = false,
    val pendingConfirmation: PendingConfirmation? = null,
    val runningTool: String? = null,
    /**
     * 当前会话活跃任务的计划步骤（任务进度条数据源）。
     * 只存内存：它随 TaskStateEntity 实时刷新，不进消息表；会话切走即清空，
     * 避免上一会话的进度条画到下一个会话上。
     */
    val taskSteps: List<TaskStep> = emptyList(),
    /** 当前助手消息正在执行的供应商原生工具进度。 */
    val nativeToolProgress: NativeToolProgress? = null,
    /**
     * 本轮 reasoning 增量累积（仅内存、不落库）：Round 边界清空。
     * 只用来给气泡实时渲染「正在想」的草稿，与正文 [MessageEntity.content] 无关。
     */
    val thinkingDraft: String = "",
    /**
     * 当前思考段是否仍在流式输出。
     *
     * ToolStart / 首个正文 Delta / Round / 收尾之后置 false：思考已经结束，卡片该收成一行，
     * 不能因为草稿还没清空就继续显示「思考中…」。
     */
    val thinkingStreaming: Boolean = false,
    /** 已结束思考段的耗时（毫秒）；未结束或没有思考段时为 null。 */
    val thinkingMs: Long? = null,
    val pendingAttachments: List<Attachment> = emptyList(),
    /** 模型转写进行中。 */
    val voiceBusy: Boolean = false,
    val personas: List<PersonaEntity> = emptyList(),
    val subAgentRuns: List<SubAgentRun> = emptyList(),

    /** 待发送的引用目标（长按消息 → 引用）；发送后清空。 */
    val quoted: QuotedMessage? = null,
    /**
     * 「待发送」队列：AI 执行期间用户发送的消息只入队不执行，任务结束自动续发。
     * 仅存内存，进程被杀即丢。
     */
    val queuedMessages: List<QueuedMessage> = emptyList(),

    /**
     * 每条助手消息「本轮注入了几条长期记忆」：messageId → 条数。
     *
     * 只存内存、不落库：这是透明度信息（气泡 meta 行的「记忆 n」），进程重启后消息照常显示，
     * 只是不再带这个计数。条目上限 [MAX_INJECTED_MEMORY_ENTRIES]，超出丢最旧，避免长会话无限增长。
     */
    val injectedMemoryCounts: Map<Long, Int> = emptyMap(),

    /**
     * 当前会话的运行配置覆盖（1.23.42）：模型 / 思考档 / 执行节奏。
     * 空 = 全部继承全局。切换会话时从 sessions 行重算，不写全局设置。
     */
    val sessionOverride: SessionOverride = SessionOverride.NONE,
    /** 当前会话正在执行任务时锁定的工作区名称；非运行中为 null（顶栏跟随全局激活工作区）。 */
    val lockedWorkspaceName: String? = null
) {
    /**
     * 本会话实际生效的设置（全局 + 覆盖）。
     * UI 显示与派发都读它，避免「输入栏显示 Kimi、实际请求打 DeepSeek」这类错位。
     */
    val effectiveSettings: AppSettings get() = settings.withRunOverrides(sessionOverride)
}

/** 引用回复的目标消息快照。 */
data class QuotedMessage(
    val id: Long,
    val role: String,
    val summary: String
)

data class PendingConfirmation(
    val toolName: String,
    val argsJson: String,
    val respond: (ToolDecision) -> Unit,
    /** 文件类工具的 diff 预演；null 时浮层只显示参数 JSON。 */
    val diffPreview: String? = null,
    /** 只接受「本次允许」：设置类工具按次确认，隐藏「本会话总是允许」。 */
    val perCallOnly: Boolean = false
)

class ChatViewModel(app: Application) : AndroidViewModel(app) {

    private val app: Application get() = getApplication()

    private val locator = ServiceLocator.from(app)

    /**
     * 旁路模型调用组件（P1 第 2 步抽出）：标题生成与记忆抽取各自独立，默认按 [locator] 现有的
     * pooled client 工厂构造，单测可替换成不触网的假实现。
     *
     * 用可替换字段而不是构造参数：`ChatViewModel(app)` 是 AndroidViewModel 的既有构造契约，
     * 加参数会波及 `viewModel()` 工厂与所有调用点。
     */
    internal var titleSidecar: TitleSidecar =
        TitleSidecar { settings -> locator.createPooledProviderClientForSettings(settings) }

    /** 记忆抽取的旁路组件，注入方式同 [titleSidecar]。 */
    internal var memorySidecar: MemorySidecar =
        MemorySidecar { settings -> locator.createPooledProviderClientForSettings(settings) }

    /**
     * 自动命名不需要进程内去重集合了：DB v35 起 [com.mobileagent.data.db.SessionDao.claimTitleAttempt]
     * 用 (titleState, titleAttempts) 做 CAS，同一轮重复回调 / 两轮并发 / 用户手动重新生成
     * 都只有一方能抢到，抢不到直接跳过。以前那套「永久去重 Set」还会把重新生成拦住。
     */

    private fun str(id: Int, vararg args: Any): String = app.getString(id, *args)

    private val _state = MutableStateFlow(ChatUiState())
    val state: StateFlow<ChatUiState> = _state.asStateFlow()

    /** 重算「当前会话是否在跑」：UI 的 running 是**会话级**语义，不是全局。 */
    private fun syncRunning() {
        _state.update {
            val isRunning = runs.isRunning(it.sessionId)
            it.copy(
                running = isRunning,
                lockedWorkspaceName = if (isRunning) it.sessionId?.let(runWorkspaceNames::get) else null
            )
        }
    }

    /**
     * 只在该会话仍是当前会话时改 UI 状态。
     *
     * 后台会话的轮次/工具名/待确认不能画到用户正在看的另一个会话上（问题 2 的核心坑）。
     */
    private inline fun updateFor(sessionId: Long, crossinline block: (ChatUiState) -> ChatUiState) {
        _state.update { st -> if (st.sessionId == sessionId) block(st) else st }
    }

    /**
     * 通知栏只在当前会话运行时刷新，避免并发会话互相覆盖通知内容。
     *
     * 顺带把会话名带过去当副标题：并发跑过两个会话时，光看「对话正在运行」分不清是哪一段。
     * 标题从已加载的会话列表里取，取不到就留空（通知里不显示副标题，不去额外查库）。
     */
    private fun notifyProgress(sessionId: Long, round: Int, max: Int, tool: String?) {
        val snapshot = _state.value
        if (snapshot.sessionId != sessionId) return
        // 把「停止」回调挂到 RunBridge，通知卡片的停止按钮才能真的停住这次运行；
        // 运行结束由 ChatProgressNotifier.cancel 统一注销（三条结束路径都会经过它）。
        // launch 包一层是为了兼容 cancelSessionRun 的 suspend 签名与否。
        RunBridge.register { sid -> viewModelScope.launch { cancelSessionRun(sid) } }
        ChatProgressNotifier.show(
            app, sessionId, round, max, tool,
            sessionTitle = snapshot.sessions.firstOrNull { it.id == sessionId }?.title,
            // 步骤与聊天气泡共用同一份投影（state.taskSteps）：通知里的「第 x/y 步」
            // 必须与用户退出前看到的进度条是同一个数，否则退后台就「跳步」。
            steps = snapshot.taskSteps,
            status = if (snapshot.running) "running" else "finished"
        )
    }

    /**
     * 每会话一份运行占位（1.21.50，问题 2），替代原来的单个 `runJob`。
     * 换会话不再互相打断；并发上限由 [RunController] 卡住，超出的转排队。
     */
    private val runs = RunController()
    /**
     * 各会话最后一次收到 AgentEvent 的时刻（毫秒时间戳），供僵死看门狗判定。
     * 任何事件都在 [handleRunEvent] 入口刷新；新任务 reserve 时也会写入起点。
     */
    private val lastEventAtMs = ConcurrentHashMap<Long, Long>()
    /** 运行任务的助手归属快照：助手被级联删除时，用它取消该助手名下的后台任务。 */
    private val runPersonaIds = ConcurrentHashMap<Long, Long>()
    private val runWorkspaceNames = ConcurrentHashMap<Long, String>()
    /** 最近观察到的会话归属，切换助手后仍保留，供后台排队任务派发时识别归属。 */
    private val knownSessionPersonaIds = ConcurrentHashMap<Long, Long>()
    private var messagesJob: Job? = null
    private var toolCallsJob: Job? = null
    /** 活跃任务步骤的订阅：会话级单一状态，切会话/清空时随消息、工具行一起取消。 */
    private var taskStateJob: Job? = null

    // ---- 三块独立职责（1.23.43 从本类抽出）----
    /** 语音：TTS 生命周期与转写 IO；错误文案回写到 state。 */
    private val speech by lazy {
        ChatSpeechController(
            createSpeaker = { Speaker(app) },
            onError = { message -> _state.update { it.copy(error = message) } }
        )
    }
    /** 分支：分叉与差异对比；切换会话仍走 VM 的公开入口。 */
    private val branches by lazy {
        ChatBranchController(
            repository = locator.chatRepository,
            scope = viewModelScope,
            fallbackTitle = str(R.string.chat_fallback_session),
            branchTitle = { base -> str(R.string.chat_branch_suffix, base) },
            onSwitchSession = { id -> selectSession(id) }
        )
    }
    /** 收藏：消息收藏与常用模型偏好。 */
    private val favorites by lazy {
        ChatFavoritesController(locator.favoriteRepository, locator.settingsStore, viewModelScope)
    }

    /** 附件：选择、校验与清理（第 4 阶段从本类抽出）。 */
    private val attachmentManager by lazy {
        ChatAttachmentManager(
            app = getApplication(),
            scope = viewModelScope,
            workspaceProvider = locator.workspaceProvider,
            updatePending = { transform ->
                _state.update { it.copy(pendingAttachments = transform(it.pendingAttachments)) }
            },
            reportCopyFailed = { failed ->
                _state.update {
                    it.copy(error = str(R.string.attachment_copy_failed, failed.joinToString("、")))
                }
            }
        )
    }
    /** 流式事件收集、思考节流与取消收尾（第 4 阶段从本类抽出）。 */
    private val streamController by lazy {
        ChatStreamController(
            scope = viewModelScope,
            updateFor = { sessionId, block -> updateFor(sessionId, block) },
            currentState = { _state.value },
            onProgress = { sessionId, round, max, tool ->
                notifyProgress(sessionId, round, max, tool)
            }
        )
    }
    /** 回合后处理：自动/手动标题生成与长期记忆增量提炼。 */
    private val postProcessor by lazy {
        ChatPostProcessor(
            scope = viewModelScope,
            chatRepository = locator.chatRepository,
            memoryRepository = locator.memoryRepository,
            titleSidecarProvider = { titleSidecar },
            memorySidecarProvider = { memorySidecar },
            effectiveSettings = { _state.value.effectiveSettings }
        )
    }
    /** 会话级运行参数覆盖：模型 / 思考档 / 执行节奏 / 图像与视频模型。 */
    private val sessionOverrides by lazy {
        SessionOverrideController(
            scope = viewModelScope,
            settingsStore = locator.settingsStore,
            chatRepository = locator.chatRepository,
            state = _state,
            str = { id, args -> str(id, *args) }
        )
    }

    /**
     * 下一次发送要带入的未完成任务上下文（分享入口「带到当前会话」设入，发送后即清空）。
     * 只带一次：用户可能顺手改掉分享来的文本，第二次发送就不该再重复注入。
     */
    private var carryOver: TaskSnapshot? = null
    private var carryOverSessionId: Long? = null

    /**
     * 失败原因（会话 id → 摘要）：只给结束通知换「已中断」文案用。
     *
     * 真正的收尾在 [releaseRunSlot]（finally 里本会话槽位已释放之后），所以失败那一处只登记、
     * 在那里取走。正常完成与用户主动停止不写，取走为 null 时仍走默认「已结束」摘要。
     */
    private val failReasons = ConcurrentHashMap<Long, String>()

    /** 当前会话已加载的消息窗口大小（可“加载更早”翻倍）。 */
    private var messageLimit = ChatRepository.MESSAGE_PAGE

    private val _hasEarlier = MutableStateFlow(false)
    val hasEarlier: StateFlow<Boolean> = _hasEarlier.asStateFlow()

    private val _totalMessages = MutableStateFlow(0)
    val totalMessages: StateFlow<Int> = _totalMessages.asStateFlow()

    /** 待定位的消息 id（由搜索等处设入，界面滚到位后清除）。 */
    private val _scrollToMessageId = MutableStateFlow<Long?>(null)
    val scrollToMessageId: StateFlow<Long?> = _scrollToMessageId.asStateFlow()

    /** 抽屉会话列表的订阅句柄与其绑定的助手 id（切换助手时整条重订阅）。 */
    private var sessionsJob: Job? = null
    private var sessionsPersonaId: Long = DEFAULT_PERSONA_ID

    init {
        // 僵死看门狗：事件流中断（网络半开、上游卡死）时 runDispatch 的 finally 迟迟不走，
        // 会话会一直卡在「执行中…」，后续消息全部被送进队列。定时巡检并把超时会话复位。
        // viewModelScope 随 ViewModel 销毁自动取消，无需手动收尾。
        viewModelScope.launch {
            var lastTickAt = monotonicNowMs()
            while (true) {
                delay(WATCHDOG_CHECK_INTERVAL_MS)
                val now = monotonicNowMs()
                watchdogTick(nowMs = now, prevTickAtMs = lastTickAt)
                lastTickAt = now
            }
        }
        viewModelScope.launch {
            // 首值即订阅会话列表；之后 activePersonaId 一变就整条重订阅并校正当前会话。
            var previous = DEFAULT_PERSONA_ID
            var seenFirst = false
            var wasConfigured = false
            locator.settingsStore.settings.collect { settings ->
                _state.update { it.copy(settings = settings) }
                val isConfigured = settings.isConfigured
                val personaId = settings.activePersonaId
                if (!seenFirst) {
                    seenFirst = true
                    previous = personaId
                    wasConfigured = isConfigured
                    subscribeSessions(personaId)
                } else {
                    if (personaId != previous) {
                        val from = previous
                        previous = personaId
                        onActivePersonaChanged(from, personaId)
                    }
                    // 缺 Key 期间入队的待发消息：用户补齐配置后立即尝试续发。
                    if (!wasConfigured && isConfigured && _state.value.queuedMessages.isNotEmpty()) {
                        drainAny()
                    }
                    wasConfigured = isConfigured
                }
            }
        }
        viewModelScope.launch {
            var previousPersonaIds: Set<Long>? = null
            locator.personaRepository.observeAll().collect { personas ->
                val currentPersonaIds = personas.mapTo(mutableSetOf()) { it.id }
                previousPersonaIds?.minus(currentPersonaIds)?.forEach(::cancelRunsForDeletedPersona)
                previousPersonaIds = currentPersonaIds
                _state.update { it.copy(personas = personas) }
            }
        }
        viewModelScope.launch {
            locator.subAgentRunner.runs.collect { runs ->
                _state.update { it.copy(subAgentRuns = runs) }
            }
        }
        viewModelScope.launch {
            // 进程重启对账：把上一次进程没写完的 streaming 消息收尾。
            // 必须与选会话在同一个协程里顺序执行——并发的 launch 之间没有先后保证，
            // 分开写会出现「消息流已发射、才去收尾」，界面仍会闪一下「…」。
            val startedAt = System.currentTimeMillis()
            // 不用 runCatching：它会吞掉协程取消（CancellationException）。
            val repaired = try {
                locator.chatRepository.reconcileStaleStreaming(startedAt)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.error("chat", "收尾残留 streaming 消息失败", e)
                0
            }
            if (repaired > 0) {
                AppLog.error("chat", "已收尾 $repaired 条进程重启前残留的未完成消息")
            }
            val activePersona = com.mobileagent.util.runCatchingCancellable {
                locator.settingsStore.settings.first().activePersonaId
            }.getOrDefault(DEFAULT_PERSONA_ID)
            val id = locator.chatRepository.currentOrNewSession(
                str(R.string.chat_default_session),
                activePersona
            )
            // 若冷启动通知已显式切到目标会话，则不再覆盖回默认会话。
            if (_state.value.sessionId == null) {
                selectSession(id)
            }
        }
    }

    /**
     * 订阅某个助手名下的会话列表（抽屉数据源）。
     *
     * 切助手必须整条重订阅：旧 Flow 的过滤条件写死在 observeByPersona 里，不重订阅
     * 会一直吐上一个助手的会话。
     */
    private fun subscribeSessions(personaId: Long) {
        sessionsJob?.cancel()
        sessionsPersonaId = personaId
        sessionsJob = viewModelScope.launch {
            locator.chatRepository.observeSessions(personaId).collect { sessions ->
                // 保留会话归属快照：切换助手后后台排队任务仍能正确归属到原助手。
                sessions.forEach { knownSessionPersonaIds[it.id] = it.personaId }
                // 当前会话的覆盖可能刚被本机另一处写入（设置页/恢复备份）改过，先同步更新 UI 再异步刷徽标。
                _state.update { st ->
                    val currentOverride = sessions.firstOrNull { it.id == st.sessionId }?.runOverride
                    st.copy(
                        sessions = sessions,
                        sessionOverride = currentOverride ?: st.sessionOverride
                    )
                }
                scheduleInterruptedBadgesRefresh(full = true)
            }
        }
    }

    /**
     * 活跃助手切换后的收尾：当前会话不属于新助手时换掉。
     *
     * 删除助手也走这里（其 activePersonaId 被重置为 -1）：此时旧助手已不存在，
     * 只能清空当前会话——不能让被删助手的会话继续留在界面上。
     */
    private var personaSwitchJob: Job? = null

    private fun onActivePersonaChanged(from: Long, to: Long) {
        subscribeSessions(to)
        personaSwitchJob?.cancel()
        personaSwitchJob = viewModelScope.launch {
            val current = _state.value.sessionId
            val belongs = current != null && com.mobileagent.util.runCatchingCancellable {
                locator.chatRepository.getSession(current)?.personaId == to
            }.getOrDefault(false)
            if (belongs || to != sessionsPersonaId) return@launch
            // 1.21.50（问题 2）：这里不再因为「当前会话在跑」而拒绝切换。
            // 每个 run 按 sessionId 独立占位，切走只是把界面挪开，旧任务照常跑、结果照常落库，
            // 切回来就能看到——这正是「切换助手后仍能并行执行新任务、且不影响旧任务」。
            // 旧会话随旧助手删除时取消其运行任务；工具结果写入还有事务内父消息检查兜底。
            // 旧助手被删（-1 是合法的默认桶，不查库）
            val fromDeleted = from >= 0 && com.mobileagent.util.runCatchingCancellable {
                locator.personaRepository.get(from) == null
            }.getOrDefault(false)
            if (to != sessionsPersonaId) return@launch
            if (fromDeleted) {
                // 删除助手会在 Room 事务中级联删除其会话；persona Flow 负责取消该助手所有运行，
                // 此处再兜底一次，确保活跃助手切换顺序不影响当前 UI 收尾。
                cancelRunsForDeletedPersona(from)
                clearSession()
                return@launch
            }
            val next = com.mobileagent.util.runCatchingCancellable {
                locator.chatRepository.observeSessions(to).first().firstOrNull()?.id
            }.getOrNull()
            if (to != sessionsPersonaId) return@launch
            if (next != null) selectSession(next) else clearSession()
        }
    }

    /** 清空当前会话（空态）：没有归属会话可显示时用。 */
    private fun clearSession() {
        openSessionJob?.cancel()
        messagesJob?.cancel()
        toolCallsJob?.cancel()
        taskStateJob?.cancel()
        _scrollToMessageId.value = null
        _totalMessages.value = 0
        _hasEarlier.value = false
        messageLimit = ChatRepository.MESSAGE_PAGE
        _state.update {
            it.copy(
                sessionId = null,
                messages = emptyList(),
                toolCalls = emptyList(),
                taskSteps = emptyList(),
                sidebarOpen = false,
                // 空态没有会话可覆盖，运行配置回到全局。
                sessionOverride = SessionOverride.NONE,
                // 会话级状态跟着清：running 是「当前会话在跑」的意思，没有会话就没有运行中
                running = false,
                lockedWorkspaceName = null,
                pendingConfirmation = null,
                currentRound = 0,
                maxRounds = 0,
                runningTool = null,
                nativeToolProgress = null,
                thinkingDraft = "",
                thinkingStreaming = false,
                thinkingMs = null
            )
        }
    }

    fun selectSession(id: Long) {
        openSessionJob?.cancel()
        messageLimit = ChatRepository.MESSAGE_PAGE
        // 仅清理被切走的旧会话终态卡片，避免误清其他并发会话的已完成子代理/团队卡片。
        val prevSessionId = _state.value.sessionId
        if (prevSessionId != null && prevSessionId != id) {
            locator.subAgentRunner.clearFinished(prevSessionId)
        }
        switchTo(id)
    }

    /** 供外部/通知 Intent 使用：只打开确实存在且属于用户可见会话（kind == user）的条目。 */
    fun selectUserSessionIfExists(id: Long) {
        viewModelScope.launch {
            val session = com.mobileagent.util.runCatchingCancellable {
                locator.chatRepository.getSession(id)
            }.getOrNull() ?: return@launch
            if (session.kind == com.mobileagent.model.SESSION_KIND_USER) {
                selectSession(id)
            }
        }
    }

    private var openSessionJob: Job? = null

    /** 打开会话并把窗口开到能覆盖目标消息，随后由界面滚动定位到它。 */
    fun openSessionAt(sessionId: Long, messageId: Long, createdAt: Long) {
        openSessionJob?.cancel()
        openSessionJob = viewModelScope.launch {
            val positionFromEnd = com.mobileagent.util.runCatchingCancellable {
                locator.chatRepository.messageCountAfter(sessionId, createdAt, messageId)
            }.getOrDefault(0)
            messageLimit = MessageWindow.requiredLimit(positionFromEnd, ChatRepository.MESSAGE_PAGE)
            switchTo(sessionId)
            _scrollToMessageId.value = messageId
        }
    }

    fun onScrolledToMessage() {
        _scrollToMessageId.value = null
    }

    /** 模型浮层里的收藏切换（与设置页共用同一份偏好）。 */
    fun toggleFavoriteModel(id: String) = favorites.toggleModel(id)

    private fun switchTo(id: Long) {
        _scrollToMessageId.value = null
        messagesJob?.cancel()
        toolCallsJob?.cancel()
        taskStateJob?.cancel()
        val override = _state.value.sessions.firstOrNull { it.id == id }?.runOverride
            ?: SessionOverride.NONE
        val targetRunning = runs.isRunning(id)
        val streamSnapshot = if (targetRunning) streamController.snapshotFor(id) else SessionStreamSnapshot()
        _state.update {
            it.copy(
                sessionId = id,
                sidebarOpen = false,
                messages = emptyList(),
                toolCalls = emptyList(),
                taskSteps = emptyList(),
                // 会话级运行配置跟着会话走：不重算会把上一个会话的模型/思考档带过来。
                sessionOverride = override,
                // 会话级运行状态按目标会话快照恢复：切回后台仍在执行的会话时不丢失轮次、运行工具与思考草稿。
                running = targetRunning,
                lockedWorkspaceName = runWorkspaceNames[id],
                pendingConfirmation = runs.pendingFor(id),
                currentRound = streamSnapshot.currentRound,
                maxRounds = streamSnapshot.maxRounds,
                runningTool = streamSnapshot.runningTool,
                nativeToolProgress = null,
                thinkingDraft = streamSnapshot.thinkingDraft,
                thinkingStreaming = streamSnapshot.thinkingStreaming,
                thinkingMs = null
            )
        }
        subscribeMessages(id)
        toolCallsJob = viewModelScope.launch {
            locator.chatRepository.observeToolCallsForSession(id).collect { calls ->
                _state.update { if (it.sessionId == id) it.copy(toolCalls = calls) else it }
            }
        }
        // 任务进度：与工具行同源（都按 sessionId 订阅），但步骤来自 TaskStateEntity.planJson。
        // 只在本会话仍处于前台时写 state——切换过程中的旧订阅晚到一帧也不能串到新会话。
        taskStateJob = viewModelScope.launch {
            locator.chatRepository.observeActiveTaskState(id).collect { st ->
                // 任务转终态后 DAO 的谓词（status='RUNNING'）不再命中，Flow 会再发一次 null。
                // 此时若照常 parseSteps(null) → orEmpty()，刚跑完的步骤会被空列表覆盖，
                // 进度条随即整块消失——这是「执行着执行着就没了」的主因（R3）。
                // 故 null 一律不覆盖，保留上一份非空快照；真正清空只在切会话/删会话时做。
                if (st == null) return@collect
                val steps = TaskStateBlock.parseSteps(st.planJson)
                // 空 plan 同样不能盖掉已有快照（任务被清理、planJson 被局部回写都可能给出空）
                if (steps.isEmpty() && _state.value.taskSteps.isNotEmpty()) return@collect
                // 只在仍是当前会话时写：并发会话的进度不能画到用户正在看的那个会话上
                _state.update { current ->
                    if (current.sessionId == id) current.copy(taskSteps = steps) else current
                }
            }
        }
    }

    /** 加载更早的消息（窗口翻倍）。 */
    fun loadEarlier() {
        val id = _state.value.sessionId ?: return
        messageLimit += ChatRepository.MESSAGE_PAGE
        subscribeMessages(id)
    }

    private fun subscribeMessages(sessionId: Long) {
        messagesJob?.cancel()
        messagesJob = viewModelScope.launch {
            refreshMessageCount(sessionId)
            locator.chatRepository.observeMessages(sessionId, messageLimit).collect { messages ->
                if (_state.value.sessionId != sessionId) return@collect
                _state.update { if (it.sessionId == sessionId) it.copy(messages = messages) else it }
                // 流式期间异步防抖刷新当前会话徽标，不阻塞消息流发射
                scheduleInterruptedBadgesRefresh(full = false)
            }
        }
    }

    /**
     * 重算「未完成」徽标。
     *
     * @param full true 时扫全部会话（会话表变化时用）；false 时只看当前会话
     *             （消息表变化时用——流式期间每条 delta 都会触发，不能全扫）。
     */
    private var badgeRefreshJob: Job? = null

    private fun scheduleInterruptedBadgesRefresh(full: Boolean) {
        if (!full && badgeRefreshJob?.isActive == true) return
        badgeRefreshJob?.cancel()
        badgeRefreshJob = viewModelScope.launch {
            refreshInterruptedBadges(full = full)
        }
    }

    private suspend fun refreshInterruptedBadges(full: Boolean) {
        if (full) {
            val ids = com.mobileagent.util.runCatchingCancellable {
                locator.chatRepository.recentInterruptedSessionIds(BADGE_SCAN_LIMIT)
            }.getOrNull()
            if (ids == null) return
            _state.update { it.copy(interruptedSessionIds = ids) }
            return
        }
        val id = _state.value.sessionId ?: return
        val interrupted = com.mobileagent.util.runCatchingCancellable { locator.chatRepository.isSessionInterrupted(id) }.getOrNull() ?: return
        _state.update { st ->
            if (st.sessionId != id) {
                st
            } else {
                val next = st.interruptedSessionIds.toMutableSet()
                if (interrupted) next.add(id) else next.remove(id)
                st.copy(interruptedSessionIds = next)
            }
        }
    }

    private suspend fun refreshMessageCount(sessionId: Long) {
        val total = com.mobileagent.util.runCatchingCancellable { locator.chatRepository.messageCount(sessionId) }.getOrDefault(0)
        if (_state.value.sessionId != sessionId) return
        _totalMessages.value = total
        _hasEarlier.value = total > messageLimit
    }

    fun onInputChange(text: String) {
        _state.update { it.copy(input = text) }
    }

    fun toggleSidebar() {
        _state.update { it.copy(sidebarOpen = !it.sidebarOpen) }
    }

    fun toggleSearchMode() = sessionOverrides.toggleSearchMode()

    fun setToolTransportPreference(preference: ToolTransportPreference) =
        sessionOverrides.setToolTransportPreference(preference)

    fun setThinkingLevel(level: ThinkingLevel) = sessionOverrides.setThinkingLevel(level)

    fun setModel(model: String) = sessionOverrides.setModel(model)

    fun setPerfMode(mode: PerfMode) = sessionOverrides.setPerfMode(mode)

    fun clearSessionOverride() = sessionOverrides.clearSessionOverride()

    fun clearModelOverride() = sessionOverrides.clearModelOverride()

    fun clearThinkingOverride() = sessionOverrides.clearThinkingOverride()

    fun setImageModel(model: String) = sessionOverrides.setImageModel(model)

    fun clearImageModelOverride() = sessionOverrides.clearImageModelOverride()

    fun setVideoModel(model: String) = sessionOverrides.setVideoModel(model)

    fun clearVideoModelOverride() = sessionOverrides.clearVideoModelOverride()

    fun setActivePersona(id: Long) {
        viewModelScope.launch {
            locator.settingsStore.setActivePersonaId(id)
            val persona = if (id >= 0) locator.personaRepository.get(id) else null
            persona?.workspaceUri?.let { uri -> locator.workspaceProvider.activate(uri) }
        }
    }

    fun regenerateSessionTitle(sessionId: Long, overwriteUserTitle: Boolean = false) =
        postProcessor.regenerateSessionTitle(sessionId, overwriteUserTitle)

    private fun expandPromptVars(text: String, settings: AppSettings, persona: PersonaEntity?): String {
        val now = java.util.Date()
        val locale = java.util.Locale.getDefault()
        val date = java.text.SimpleDateFormat("yyyy-MM-dd", locale).format(now)
        val time = java.text.SimpleDateFormat("HH:mm", locale).format(now)
        return text
            .replace("{{date}}", date)
            .replace("{{time}}", time)
            .replace("{{model}}", settings.model)
            .replace("{{assistant_name}}", persona?.name ?: str(R.string.assistant_picker_default))
    }

    fun chooseModel(providerId: String, model: String) = sessionOverrides.chooseModel(providerId, model)

    fun activateWorkspace(uri: String) {
        locator.workspaceProvider.activate(uri)
    }

    /** 从设置快照即时解析工作区显示名（纯内存计算，避免主线程触发 SAF 跨进程查询）。 */
    private fun resolveWorkspaceName(settings: AppSettings): String {
        val fallback = str(R.string.workspace_picker_internal)
        return when {
            settings.activeWorkspaceUri.isNotBlank() -> settings.workspaces
                .firstOrNull { it.uri == settings.activeWorkspaceUri }
                ?.name
                ?: fallback
            settings.activeLocalWorkspaceId.isNotBlank() -> settings.localWorkspaces
                .firstOrNull { it.id == settings.activeLocalWorkspaceId }
                ?.name
                ?: fallback
            else -> fallback
        }
    }

    fun addAttachments(uris: List<Uri>) = attachmentManager.addAttachments(uris)

    fun removePendingAttachment(index: Int) = attachmentManager.removePendingAttachment(index)

    fun newSession() {
        viewModelScope.launch {
            val id = locator.chatRepository.createSession(
                str(R.string.chat_default_session),
                sessionsPersonaId
            )
            selectSession(id)
        }
    }

    /**
     * 分享内容落地。
     *
     * @param intoCurrent true＝带到当前会话（把最近一次未完成任务的快照一并带上）；
     *                    false＝另开新会话（新会话历史为空，AgentRunner 会自动注入）
     */
    fun consumeShare(payload: SharePayload, intoCurrent: Boolean) {
        viewModelScope.launch {
            if (intoCurrent) {
                val targetSessionId = _state.value.sessionId
                carryOver = com.mobileagent.util.runCatchingCancellable { locator.chatRepository.recentInterruptedSnapshot() }.getOrNull()
                carryOverSessionId = targetSessionId
            } else {
                carryOver = null
                carryOverSessionId = null
                // 分享落地的新会话落在当前助手名下，否则切助手后它会从抽屉里消失
                val id = locator.chatRepository.createSession(
                    str(R.string.chat_default_session),
                    sessionsPersonaId
                )
                selectSession(id)
            }
            _state.update { it.copy(input = payload.text) }
            addAttachments(payload.uris)
        }
    }

    /**
     * 抽屉里「以此为上下文继续」：把中断会话的整段消息复制成一个新会话并切过去。
     * 用整段复制而不是快照注入——历史原样在手，模型能看到当时到底做到哪一步。
     */
    fun continueFromInterrupted(sessionId: Long) {
        viewModelScope.launch {
            val messages = locator.chatRepository.sessionMessages(sessionId)
            val last = messages.lastOrNull() ?: return@launch
            val newId = locator.chatRepository.branchSession(
                sessionId,
                last.id,
                str(R.string.chat_fallback_session)
            ) { base -> str(R.string.chat_branch_suffix, base) }
            selectSession(newId)
        }
    }

    /** 中断提示条「继续」：留在当前会话原地续推，不再复制新会话。 */
    fun resumeInterrupted(sessionId: Long) {
        if (runs.isRunning(sessionId)) return
        if (_state.value.sessionId != sessionId) return
        val prevDraft = _state.value.input
        val prevAttachments = _state.value.pendingAttachments
        val prevQuoted = _state.value.quoted
        val continueText = str(R.string.msg_interrupted_continue)
        _state.update {
            it.copy(
                input = continueText,
                pendingAttachments = emptyList(),
                quoted = null
            )
        }
        send()
        if (prevDraft.isNotBlank() || prevAttachments.isNotEmpty() || prevQuoted != null) {
            _state.update { st ->
                st.copy(
                    input = if (prevDraft.isNotBlank() && (st.input.isBlank() || st.input == continueText)) prevDraft else st.input,
                    pendingAttachments = if (prevAttachments.isNotEmpty() && st.pendingAttachments.isEmpty()) prevAttachments else st.pendingAttachments,
                    quoted = if (prevQuoted != null && st.quoted == null) prevQuoted else st.quoted
                )
            }
        }
    }

    /** 某个助手被删除时，取消它名下的运行（包括当前未选中的助手），并清理归属快照。 */
    private fun cancelRunsForDeletedPersona(personaId: Long) {
        runPersonaIds.filterValues { it == personaId }.keys.toList().forEach(::cancelSessionRun)
        knownSessionPersonaIds.entries.removeAll { it.value == personaId }
    }

    /** 删除数据前先取消该会话任务，并移除尚未执行的排队快照。 */
    private fun cancelSessionRun(sessionId: Long) {
        runs.clearPending(sessionId)?.respond?.invoke(ToolDecision.DENY)
        runs.cancel(sessionId)
        runPersonaIds.remove(sessionId)
        runWorkspaceNames.remove(sessionId)
        _state.update { st ->
            st.copy(
                queuedMessages = st.queuedMessages.filterNot { it.sessionId == sessionId },
                lockedWorkspaceName = if (st.sessionId == sessionId) null else st.lockedWorkspaceName
            )
        }
        syncRunning()
    }

    /** 取消并等待该会话旧运行槽位释放，防止编辑重发时被 runs.isRunning 静默丢弃。 */
    private suspend fun cancelSessionRunAndJoin(sessionId: Long) {
        val job = runs.activeJob(sessionId)
        cancelSessionRun(sessionId)
        job?.join()
    }

    fun deleteSession(id: Long) {
        viewModelScope.launch {
            cancelSessionRunAndJoin(id)
            locator.chatRepository.deleteSession(id)
            knownSessionPersonaIds.remove(id)
            if (_state.value.sessionId == id) {
                val next = locator.chatRepository.currentOrNewSession(
                    str(R.string.chat_default_session),
                    sessionsPersonaId
                )
                selectSession(next)
            }
        }
    }

    fun dismissError() {
        _state.update { it.copy(error = null) }
    }

    /** 仅当 [sessionId] 是当前界面正在查看的会话时才写入全局 error 条，防止后台会话报错串台。 */
    private fun reportSessionError(sessionId: Long, message: String?) {
        if (message.isNullOrBlank()) return
        if (_state.value.sessionId == sessionId) {
            _state.update { it.copy(error = message) }
        } else {
            AppLog.warn("chat", "后台会话 $sessionId 报错（当前显示 ${_state.value.sessionId}）：$message")
        }
    }

    /**
     * 错误横幅「降档重试」：把本会话思考档位降一档，然后重发最后一条用户提问。
     *
     * 与 [regenerate] 的差别只有两点：档位降一档、且**显式**把降档后的覆盖随本次派发
     * 传下去——`resolveDispatchConfig` 优先读 Room 会话行，刚写完库的 Flow 刷新还没到，
     * 不显式带就会拿旧档位重跑一次。已是最低档（LOW/OFF）时不再降，只提示。
     */
    private var retryJob: Job? = null

    fun retryLowerThinking() {
        val sessionId = _state.value.sessionId ?: return
        if (runs.isRunning(sessionId) || retryJob?.isActive == true) return
        retryJob = viewModelScope.launch {
            try {
            val current = _state.value.effectiveSettings.thinkingLevel
            val next = lowerThinkingLevel(current)
            if (next == null) {
                _state.update { if (it.sessionId == sessionId) it.copy(error = str(R.string.chat_thinking_already_lowest)) else it }
                return@launch
            }
            val lastUser = try {
                locator.chatRepository.sessionMessages(sessionId)
                    .lastOrNull { it.role == ROLE_USER }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                AppLog.error("chat", "降档重试：读取上一条提问失败", e)
                return@launch
            } ?: return@launch
            val config = resolveDispatchConfig(
                sessionId = sessionId,
                sessions = _state.value.sessions,
                knownPersonaIds = knownSessionPersonaIds,
                currentOverride = _state.value.sessionOverride
            )
            val override = config.override.merge(thinkingLevel = next)
            try {
                locator.chatRepository.updateRunOverrides(sessionId, override)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                AppLog.error("chat", "降档重试：写入会话覆盖失败", e)
                _state.update { if (it.sessionId == sessionId) it.copy(error = str(R.string.chat_retry_write_failed)) else it }
                return@launch
            }
            if (_state.value.sessionId == sessionId) {
                _state.update { it.copy(sessionOverride = override, error = null) }
            }
            if (runs.isRunning(sessionId)) return@launch
            if (!canStartDestructiveDispatch(sessionId, override, config.personaId)) return@launch
            AppLog.info("chat", "降档重试：思考档位 $current→$next，重发上一条提问")
            // 重发会再落一条用户消息，先把上一条连同其后的失败占位回复一起删掉，
            // 否则历史里出现两条一模一样的提问。
            locator.chatRepository.deleteMessagesFrom(sessionId, lastUser.id)
            val payload = buildSendPayload(
                sessionId = sessionId,
                typedText = lastUser.content,
                attachments = decodeAttachments(lastUser.attachmentsJson),
                quoted = null,
                override = override,
                personaId = config.personaId
            )
            launchDispatch(payload, fromInput = false)
            } finally {
                retryJob = null
            }
        }
    }

    fun copyMessage(message: MessageEntity) {
        val clipboard = getApplication<android.app.Application>()
            .getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                as? android.content.ClipboardManager
        runCatching {
            clipboard?.setPrimaryClip(
                android.content.ClipData.newPlainText("message", message.content)
            )
        }
    }

    /**
     * 组级删除的起点：一次提问产生的助手消息已合并成一个气泡，删最终回答时
     * 必须从组内首条开始删，否则中间轮会变成没有回答的孤儿气泡。
     */
    private fun deleteAnchorId(message: MessageEntity): Long {
        if (message.role != ROLE_ASSISTANT) return message.id
        val anchor = MessageGrouping.group(_state.value.messages)
            .filterIsInstance<AssistantRun>()
            .firstOrNull { it.containsId(message.id) }
            ?.anchorId
        return anchor ?: message.id
    }

    fun deleteMessage(message: MessageEntity) {
        val sessionId = message.sessionId
        viewModelScope.launch {
            // 工具调用记录引用助手消息；先中断并等待整轮会话结束，避免执行中的工具继续写已删除消息。
            cancelSessionRunAndJoin(sessionId)
            // 删除该消息及其之后的全部消息（避免留下断链的工具调用记录）
            locator.chatRepository.deleteMessagesFrom(sessionId, deleteAnchorId(message))
            locator.chatRepository.touchSession(sessionId)
        }
    }

    /** 正在执行破坏性重派发（regenerate / editMessage）的会话集合，防双击重入交错删消息。 */
    private val destructiveDispatchSessions = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

    fun regenerate(message: MessageEntity) {
        val sessionId = message.sessionId
        if (runs.isRunning(sessionId)) return
        if (!destructiveDispatchSessions.add(sessionId)) return

        // 找到该助手消息对应的用户提问，删掉问答后直接派发，避免覆盖输入框草稿或跨会话误发。
        viewModelScope.launch {
            val userMessage = locator.chatRepository
                .findLastUserMessageBefore(sessionId, message.id)
                ?: return@launch
            if (runs.isRunning(sessionId)) return@launch
            val config = resolveDispatchConfig(
                sessionId = sessionId,
                sessions = _state.value.sessions,
                knownPersonaIds = knownSessionPersonaIds,
                currentOverride = if (_state.value.sessionId == sessionId) _state.value.sessionOverride else SessionOverride.NONE
            )
            if (!canStartDestructiveDispatch(sessionId, config.override, config.personaId)) return@launch
            cancelSessionRunAndJoin(sessionId)
            locator.chatRepository.deleteMessagesFrom(sessionId, userMessage.id)
            val payload = buildSendPayload(
                sessionId = sessionId,
                typedText = userMessage.content,
                attachments = decodeAttachments(userMessage.attachmentsJson),
                quoted = null,
                override = config.override,
                personaId = config.personaId
            )
            launchDispatch(payload, fromInput = false)
        }.invokeOnCompletion { destructiveDispatchSessions.remove(sessionId) }
    }

    /**
     * 孤儿运行态自愈（「继续」入口）：槽位还占着，但绑定的 Job 已不存在或已不再活跃。
     *
     * 这种状态下来什么消息都会被 [send] 送进队列，而队列又因为槽位还在永不续发，
     * 表现为「发不出去 / 一直执行中」。复位运行态并返回 true；槽位正常时不动作。
     * 复位关闭 drain：调用方紧接着要直接派发新消息，不能先被队列里的旧条目抢走槽位。
     */
    private fun healOrphanRun(sessionId: Long): Boolean {
        if (!runs.isRunning(sessionId)) return false
        val job = runs.activeJob(sessionId)
        if (job != null && job.isActive) return false
        AppLog.info("chat", "会话 $sessionId 运行占位无活跃任务，自动复位")
        releaseRunSlot(sessionId, drain = false)
        return true
    }

    /**
     * 发送入口：AI 执行中改为入队（待发送），空闲时直接派发。
     *
     * 排队而不是丢弃，是为了让用户在等回复时还能继续往下说；也顺带修掉了
     * 「切到别的会话照样发不出去」（running 是 VM 级单标志，switchTo 不清它）。
     */
    fun send() {
        val sessionId = _state.value.sessionId ?: return
        // 孤儿占位先自愈，否则这条消息入队后再也无人续发（只能等看门狗超时）
        healOrphanRun(sessionId)
        // 只按**当前会话**判断在不在跑：别的会话在跑不再挡住这一条（问题 2）
        if (runs.isRunning(sessionId)) enqueue() else dispatch()
    }

    /** 运行中：把当前输入框内容固化成一条待发送快照入队。 */
    private fun enqueue() {
        val typedText = _state.value.input.trim()
        val attachments = _state.value.pendingAttachments
        val sessionId = _state.value.sessionId ?: return
        if (typedText.isEmpty() && attachments.isEmpty()) return

        val quoted = _state.value.quoted
        // 入队即快照：续发可能在别的会话的界面下发生（drainAny），不能等到那时再读界面
        val config = resolveDispatchConfig(
            sessionId = sessionId,
            sessions = _state.value.sessions,
            knownPersonaIds = knownSessionPersonaIds,
            currentOverride = _state.value.sessionOverride
        )
        val workspaceAtEnqueue = locator.workspaceProvider.current()
        val workspaceNameAtEnqueue = resolveWorkspaceName(_state.value.settings)
        _state.update { st ->
            st.copy(
                queuedMessages = ChatQueue.append(
                    st.queuedMessages,
                    QueuedMessage(
                        sessionId = sessionId,
                        text = typedText,
                        attachments = attachments,
                        quoted = quoted,
                        override = config.override,
                        personaId = config.personaId,
                        workspace = workspaceAtEnqueue,
                        workspaceName = workspaceNameAtEnqueue
                    )
                ),
                input = "",
                quoted = null,
                pendingAttachments = emptyList(),
                error = null
            )
        }
    }

    /**
     * 取消一条待发送（点待发送条上的 ×）。
     *
     * [index] 是**当前会话可见列表**的下标（Composer 只渲染当前会话的条目）。
     * 1.21.50 起队列里可能混着别的会话的条目，必须映射回全量条目再删，
     * 否则点会话 B 的第 0 条会删掉会话 A 的第 0 条。
     */
    fun removeQueued(index: Int) {
        _state.update { st ->
            val next = ChatQueue.removeVisibleAt(st.queuedMessages, st.sessionId, index)
            if (next === st.queuedMessages) return@update st
            st.copy(queuedMessages = next)
        }
    }

    /** 清空待发送队列（只清当前会话的：别的会话的排队条目不该被一起丢掉）。 */
    fun clearQueue() {
        _state.update { st ->
            st.copy(queuedMessages = st.queuedMessages.filter { it.sessionId != st.sessionId })
        }
    }

    /**
     * 任务结束后的自动续发（正常完成 / 报错 / 用户点停止，三条路径都算）。
     *
     * 用 viewModelScope 起新协程：finally 里不能沿用已取消的协程上下文跑网络。
     * 单条失败不会重复入队（入队只在用户主动发送时发生），故不会无限循环。
     */
    private fun drainQueue(sessionId: Long): Boolean {
        val queue = _state.value.queuedMessages
        if (!ChatQueue.shouldDrain(queue)) return false
        // 只续发**同会话**的条目：并发下会话 A 结束不能把会话 B 排队的消息发出去
        val head = ChatQueue.headFor(queue, sessionId) ?: return false
        // 该会话已经在跑（或并发已满）：等它自己结束时的 finally 再续
        if (runs.isRunning(sessionId) || runs.atCapacity()) return false
        viewModelScope.launch {
            // viewModelScope 无异常处理器：排队续发若在派发前置段抛错（会话被删/状态竞争）
            // 会炸穿进程而不是错误横幅，必须兜住（契约 §5.3.4 同款要求）
            runCatching {
                // 不再切会话：续发在后台跑，用户切回来能看到结果（并发下切页反而打断视线）。
                // 出队由 launchDispatch 在确认能发（已配 Key）之后做：
                // 在这里先弹掉的话，未配 Key 时这条消息就再也发不出去。
                dispatchOf(head)
            }.onFailure {
                // 取消不能被降级成失败：VM 清理时的取消要原样重抛（同 ToolRegistry 约定）
                if (it is kotlinx.coroutines.CancellationException) throw it
                AppLog.error("chat", "排队续发失败：${it.message ?: it::class.simpleName}", it)
            }
        }
        return true
    }

    /**
     * 有空位时按队列顺序续发**任意会话**的条目（问题 2）。
     *
     * 为什么需要它：并发满时新会话的发送被 [enqueuePayload] 转了排队，但那个会话自己
     * 并没有在跑，不会有 finally 去调 drainQueue(它)，只能靠某个会话结束时在这里兜一刀。
     */
    private fun drainAny() {
        if (runs.atCapacity()) return
        val next = _state.value.queuedMessages
            .firstOrNull { !runs.isRunning(it.sessionId) }
            ?: return
        viewModelScope.launch {
            runCatching {
                dispatchOf(next)
            }.onFailure {
                if (it is CancellationException) throw it
                AppLog.error("chat", "跨会话排队续发失败：${it.message ?: it::class.simpleName}", it)
            }
        }
    }

    /**
     * 真正执行一次发送。[sessionId] 为 null 时按当前会话；
     * 排队续发时显式传队首所属会话（可能不是当前会话）。
     */
    private fun dispatch(sessionId: Long? = _state.value.sessionId) {
        val targetSession = sessionId ?: return
        // 引用回复：取快照后立刻清空，避免引用条在失败/停止后仍挂在输入栏上方
        val config = resolveDispatchConfig(
            sessionId = targetSession,
            sessions = _state.value.sessions,
            knownPersonaIds = knownSessionPersonaIds,
            currentOverride = _state.value.sessionOverride
        )
        val payload = buildSendPayload(
            sessionId = targetSession,
            typedText = _state.value.input,
            attachments = _state.value.pendingAttachments,
            quoted = _state.value.quoted,
            override = config.override,
            personaId = config.personaId
        )
        _state.update { it.copy(quoted = null) }
        launchDispatch(payload, fromInput = true)
    }

    /**
     * 发送一条排队快照。
     *
     * 必须走这条入口而不是 `dispatch(sessionId)`：后者回读输入框，而输入框在入队时
     * 已被清空，排队消息会静默丢失（附件则会被重复带入下一条消息）。
     */
    private fun dispatchOf(item: QueuedMessage) {
        launchDispatch(
            buildSendPayload(
                item.sessionId,
                item.text,
                item.attachments,
                item.quoted,
                override = item.override,
                personaId = item.personaId,
                workspace = item.workspace,
                workspaceName = item.workspaceName
            ),
            fromInput = false,
            queueItem = item
        )
    }

    /**
     * 输入框发送与排队续发的公共后半段。
     *
     * [fromInput] 决定是否清理输入框与待发送附件：排队条目携带自己的附件，
     * 不能再去清输入框，否则会把用户新打的内容抹掉。
     */
    private fun launchDispatch(
        payload: SendPayload,
        fromInput: Boolean,
        queueItem: QueuedMessage? = null
    ) {
        val targetSession = payload.sessionId
        val typedText = payload.typedText
        val attachments = payload.attachments
        // 同会话已在跑：保持老口径「这一条不重复跑」（send() 会先把它入队）
        if (runs.isRunning(targetSession)) return
        if (payload.isEmpty()) return

        // 并发已满：转排队而不是丢弃，等某个会话跑完在 finally 里自动续发
        if (runs.atCapacity()) {
            if (queueItem == null) enqueuePayload(payload)
            reportSessionError(targetSession, str(R.string.chat_concurrency_limit, runs.size))
            return
        }

        // 空正文排查（1.21.35）：附件-only 与输入回写竞态都会让 text 为空。出现「用户
        // 消息变空」时先看这行，能分清究竟是哪个入口把空正文送进来的。
        AppLog.info(
            "chat",
            "派发 session=$targetSession typed=${typedText.length} text=${payload.text.length} " +
                "att=${attachments.size} fromInput=$fromInput"
        )

        // 助手默认值先合并，再叠加会话覆盖：用户在本会话显式选的模型/思考档优先级最高。
        // 顺序反了会被 persona 的 roleModel 盖掉，表现为「选了 Kimi 实际还在用助手的模型」。
        //
        // 助手与覆盖一律取 payload 快照（入队/发送时刻采集）：本条可能属于别的会话
        // （drainAny / 跨会话续发），回读 activePersonaId 或当前 sessionOverride 会把
        // 界面会话的模型、供应商 Key、人格串过来。
        val baseSettings = _state.value.settings
        val activePersona = payload.personaId?.let { id ->
            _state.value.personas.firstOrNull { it.id == id }
        }
        val settings = activePersona
            .mergeInto(baseSettings)
            .copy(enabledTools = activePersona.effectiveTools(baseSettings.enabledTools))
            .withRunOverrides(payload.override)
        if (!ChatQueue.canSend(settings.isConfigured)) {
            // 不出队：消息留在队列里，配好 Key 后立即续发
            reportSessionError(targetSession, str(R.string.chat_need_api_key))
            return
        }
        if (!runs.reserve(targetSession)) return
        if (queueItem != null) {
            // 仅在占位成功后按条目出队：避免并发满槽导致排队消息静默丢失
            _state.update { st ->
                st.copy(queuedMessages = ChatQueue.dropItem(st.queuedMessages, queueItem))
            }
        }
        val workspaceAtStart = payload.workspace ?: locator.workspaceProvider.current()
        val workspaceNameAtStart = payload.workspaceName ?: resolveWorkspaceName(baseSettings)
        try {
            // 立即注册停止桥并拉起前台保活服务（持有 PARTIAL_WAKE_LOCK + WifiLock），
            // 确保首轮刚发出去用户立刻退后台/息屏也不会被冻结断网。
            RunBridge.register { sid -> viewModelScope.launch { cancelSessionRun(sid) } }
            ChatKeepAliveService.start(app)
            // 看门狗起点：刚占位、首个事件还没到时要按「活跃」算，不能一上来就被判僵死
            lastEventAtMs[targetSession] = monotonicNowMs()
            runPersonaIds[targetSession] = payload.personaId
                ?: knownSessionPersonaIds[targetSession]
                ?: _state.value.sessions.firstOrNull { it.id == targetSession }?.personaId
                ?: baseSettings.activePersonaId
            runWorkspaceNames[targetSession] = workspaceNameAtStart
            _state.update { st ->
                val mine = st.sessionId == targetSession
                st.copy(
                    input = if (fromInput && mine) "" else st.input,
                    // 只清本会话的错误横幅：别把另一个会话刚报的错一起抹掉
                    error = if (mine) null else st.error,
                    currentRound = if (mine) 1 else st.currentRound,
                    pendingAttachments = if (fromInput && mine) emptyList() else st.pendingAttachments,
                    running = runs.isRunning(st.sessionId),
                    lockedWorkspaceName = if (mine) workspaceNameAtStart else st.lockedWorkspaceName,
                    // 新请求开始时清除上一轮完成的原生工具状态卡。
                    nativeToolProgress = if (mine) null else st.nativeToolProgress
                )
            }
            val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
                runDispatch(
                    sessionId = targetSession,
                    typedText = typedText,
                    text = payload.text,
                    attachments = attachments,
                    settings = settings,
                    activePersona = activePersona,
                    // 全局原样快照（P2②）：必须是这里捕获的 baseSettings，不是 _state.value.settings。
                    // 前者是「本条消息入队/发送时刻」的冻结值，本轮 run 内不再变；后者在运行中
                    // 用户改设置时会变，传它等于槽基准没冻结（图像/翻译/OCR 会半路换供应商）。
                    globalSettings = baseSettings,
                    workspace = workspaceAtStart
                )
            }
            runs.attach(targetSession, job)
            job.start()
        } catch (t: Throwable) {
            lastEventAtMs.remove(targetSession)
            runPersonaIds.remove(targetSession)
            runWorkspaceNames.remove(targetSession)
            runs.release(targetSession)
            if (runs.size == 0) {
                RunBridge.unregister()
                ChatKeepAliveService.stop(app)
            }
            syncRunning()
            throw t
        }
    }

    /** 破坏性删历史前预检：未配置 Key 或其他会话已占满并发槽位时，不删除既有对话记录。 */
    private fun canStartDestructiveDispatch(
        sessionId: Long,
        override: SessionOverride,
        personaId: Long?
    ): Boolean {
        val baseSettings = _state.value.settings
        val activePersona = personaId?.let { id ->
            _state.value.personas.firstOrNull { it.id == id }
        }
        val settings = activePersona
            .mergeInto(baseSettings)
            .copy(enabledTools = activePersona.effectiveTools(baseSettings.enabledTools))
            .withRunOverrides(override)
        if (!ChatQueue.canSend(settings.isConfigured)) {
            reportSessionError(sessionId, str(R.string.chat_need_api_key))
            return false
        }
        if (runs.atCapacity() && !runs.isRunning(sessionId)) {
            return false
        }
        return true
    }

    /**
     * 并发已满时的入队（问题 2）。
     *
     * 与 [enqueue] 的差别：这里拿到的是已经构造好的 [SendPayload]（可能来自排队续发以外的
     * 入口），所以按 payload 还原成队列条目；输入框只在「就是本会话发的」时清空。
     */
    private fun enqueuePayload(payload: SendPayload) {
        _state.update { st ->
            val mine = st.sessionId == payload.sessionId
            st.copy(
                queuedMessages = ChatQueue.append(
                    st.queuedMessages,
                    QueuedMessage(
                        sessionId = payload.sessionId,
                        text = payload.typedText,
                        attachments = payload.attachments,
                        quoted = payload.quoted,
                        // payload 已带发送时刻的快照，这里原样传下去，别二次采集
                        override = payload.override,
                        personaId = payload.personaId,
                        workspace = payload.workspace ?: locator.workspaceProvider.current(),
                        workspaceName = payload.workspaceName ?: resolveWorkspaceName(st.settings)
                    )
                ),
                input = if (mine) "" else st.input,
                pendingAttachments = if (mine) emptyList() else st.pendingAttachments,
                quoted = if (mine) null else st.quoted
            )
        }
    }

    /** 长按消息 → 引用：把目标消息快照挂到输入栏上方。 */
    fun quoteMessage(message: MessageEntity) {
        _state.update {
            it.copy(
                quoted = QuotedMessage(
                    id = message.id,
                    role = message.role,
                    summary = normalizeQuotedSummary(message.content)
                )
            )
        }
    }

    /** 取消引用（点引用条上的 ×）。 */
    fun clearQuote() {
        _state.update { it.copy(quoted = null) }
    }

    /**
     * 「＋」面板的「引用」：不指定消息时，引用当前会话最后一条助手回复
     * （用户最常见的诉求是「接着这句问」）。无助手回复则给出提示。
     */
    fun quoteLastReply() {
        val lastAssistant = _state.value.messages.lastOrNull { it.role == ROLE_ASSISTANT }
        if (lastAssistant == null) {
            _state.update { it.copy(error = str(R.string.chat_quote_no_reply)) }
            return
        }
        quoteMessage(lastAssistant)
    }

    /**
     * 插入一条快捷提示词到输入框（UX Batch 2.3）。
     *
     * 只插入、不发送：用户常要基于模板再改几句。
     * 插入位置 = 当前输入框文本的光标处；已有内容时补一个空格分隔，避免首尾粘连。
     */
    fun insertPrompt(body: String) {
        if (body.isBlank()) return
        _state.update { it.copy(input = mergePromptIntoInput(it.input, body)) }
    }

    /**
     * 停止**当前会话**这一条（A 口径）。
     *
     * 只取消当前会话的运行占位：别的会话在跑的任务不受影响（问题 2），
     * 本会话队列里的下一条会在 finally 里自动续发。
     */
    fun stop() {
        val sessionId = _state.value.sessionId
        // 挂起的待确认工具必须给答复：只 cancel job 的话，AgentRunner 里那个
        // suspendCancellableCoroutine 有可能拖到取消传递完成才结束，界面会先卡在浮层上。
        val pending = runs.clearPending(sessionId) ?: _state.value.pendingConfirmation
        if (sessionId != null) {
            runs.cancel(sessionId)
            streamController.clearSession(sessionId)
        }
        pending?.respond?.invoke(ToolDecision.DENY)
        // 光清 state 不够：子代理卡片来自 runner 侧的进程级 StateFlow，收集器下一帧就会把
        // 停止前的终态卡片写回来。先清掉 runner 侧的终态 run，再清 state。
        if (sessionId != null) locator.subAgentRunner.clearFinished(sessionId)
        // A 口径：停止只停当前这一条，本会话的队列继续执行。必须让用户看见，否则像「停不掉」。
        val queueContinues = ChatQueue.visible(_state.value.queuedMessages, sessionId).isNotEmpty()
        _state.update {
            val stillRunning = runs.isRunning(it.sessionId)
            it.copy(
                running = stillRunning,
                lockedWorkspaceName = if (stillRunning) it.sessionId?.let(runWorkspaceNames::get) else null,
                pendingConfirmation = null,
                runningTool = null,
                nativeToolProgress = null,
                currentRound = 0,
                thinkingDraft = "",
                thinkingStreaming = false,
                thinkingMs = null,
                subAgentRuns = if (sessionId == null) emptyList() else it.subAgentRuns.filterNot { r -> r.sessionId == sessionId },
                error = if (queueContinues) str(R.string.composer_queue_continues) else it.error
            )
        }
    }

    override fun onCleared() {
        speech.shutdown()
        // 多会话并行后不再有单个 runJob 兜底取消，这里显式砍掉所有会话的运行
        runs.cancelAll()
        // O3（1.21.8）：ViewModel 被销毁（退出对话页/ActionBar 栈清空/进程正常回收）时也撤掉
        // 常驻通知。runJob 会被 viewModelScope 一起取消，但其 finally 里的 cancel 不保证先于
        // 进程回收执行，这里补一刀；通知本已不在时 cancel 是空操作。
        ChatProgressNotifier.cancel(getApplication())
        super.onCleared()
    }

    /**
     * 终止单个子代理（1.19.3）。
     *
     * 与 [stop] 的区别：只砍这一个子代理，主对话继续跑，主代理会收到
     * 「被用户终止」而不是一条失败异常。
     */
    fun killSubAgent(runId: Long) {
        if (!locator.subAgentRunner.kill(runId)) return
        AppLog.info("chat", "用户终止子代理 runId=$runId")
    }

    /** 朗读一条助手回复（Markdown 会先整理成纯文本）。 */
    fun speak(text: String) = speech.speak(text)

    fun stopSpeaking() = speech.stop()

    /** 编辑消息：用户消息改后从该处重新生成；助手消息只改正文。 */
    fun editMessage(message: MessageEntity, text: String) {
        val sessionId = message.sessionId
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        if (message.role == ROLE_USER) {
            if (!destructiveDispatchSessions.add(sessionId)) return
            viewModelScope.launch {
                val config = resolveDispatchConfig(
                    sessionId = sessionId,
                    sessions = _state.value.sessions,
                    knownPersonaIds = knownSessionPersonaIds,
                    currentOverride = if (_state.value.sessionId == sessionId) _state.value.sessionOverride else SessionOverride.NONE
                )
                if (!canStartDestructiveDispatch(sessionId, config.override, config.personaId)) return@launch
                // 编辑用户消息会删除该消息之后的整段执行历史；先取消并等待同会话旧运行释放槽位，
                // 避免工具结果仍引用正在被级联删除的助手消息，也避免 launchDispatch 被旧槽位静默丢弃。
                cancelSessionRunAndJoin(sessionId)
                locator.chatRepository.deleteMessagesFrom(sessionId, message.id)
                val payload = buildSendPayload(
                    sessionId = sessionId,
                    typedText = trimmed,
                    attachments = decodeAttachments(message.attachmentsJson),
                    quoted = null,
                    override = config.override,
                    personaId = config.personaId
                )
                launchDispatch(payload, fromInput = false)
            }.invokeOnCompletion { destructiveDispatchSessions.remove(sessionId) }
        } else {
            viewModelScope.launch {
                locator.chatRepository.updateMessageContent(message.id, trimmed)
                locator.chatRepository.touchSession(sessionId)
            }
        }
    }

    /** 从所选消息处创建分支并切换过去。 */
    fun branchFrom(message: MessageEntity) = branches.branchFrom(_state.value.sessionId, message)

    /** 收藏一条消息（跨会话保存）。 */
    fun addFavorite(message: MessageEntity) = favorites.addMessage(message)

    // ---- 全局搜索 ----

    private val search by lazy { ChatSearchController(locator.chatRepository, viewModelScope) }

    val searchQuery: StateFlow<String> get() = search.query
    val searchResults: StateFlow<List<MessageEntity>> get() = search.results

    fun onSearchQueryChange(text: String) = search.onQueryChange(text)

    fun clearSearch() = search.clear()

    // ---- 分支对比 ----

    val branchDiff: StateFlow<BranchDiffState?> get() = branches.diff

    fun loadBranchDiff(sessionId: Long) = branches.load(sessionId)

    private val activeVoiceTranscriptions = java.util.concurrent.atomic.AtomicInteger(0)

    /** 模型转写：把录音文件上传到供应商的转写接口，结果追加到输入框。 */
    fun transcribeVoice(file: File, originSessionId: Long? = _state.value.sessionId) {
        val settings = _state.value.effectiveSettings
        val model = settings.sttModel.ifBlank {
            _state.update { it.copy(error = str(R.string.chat_need_stt_model)) }
            viewModelScope.launch(Dispatchers.IO) { runCatching { file.delete() } }
            return
        }

        // 结果属于发起录音时的会话：录音或转写期间用户可能切走（见 shouldApplyVoiceResult）
        activeVoiceTranscriptions.incrementAndGet()
        _state.update { it.copy(voiceBusy = true) }
        viewModelScope.launch {
            try {
                val result = com.mobileagent.util.runCatchingCancellable {
                    speech.transcribe(
                        createClient = {
                            locator.createPooledProviderClient(
                                settings.baseUrl, settings.apiKey, settings.apiPath,
                                com.mobileagent.util.parseHeaders(settings.extraHeaders)
                            )
                        },
                        file = file,
                        model = model
                    )
                }
                result.fold(
                    onSuccess = { text ->
                        val discardedMsg = str(R.string.chat_voice_result_discarded)
                        _state.update { st ->
                            if (shouldApplyVoiceResult(originSessionId, st.sessionId)) {
                                st.copy(input = appendVoiceText(st.input, text))
                            } else {
                                // 已切到别的会话：丢弃结果并告知，不写进不相干的输入框
                                st.copy(error = discardedMsg)
                            }
                        }
                    },
                    onFailure = { error ->
                        val errText = str(
                            R.string.chat_transcribe_failed,
                            error.message ?: str(R.string.chat_unknown_error)
                        )
                        _state.update { st ->
                            if (shouldApplyVoiceResult(originSessionId, st.sessionId)) {
                                st.copy(error = errText)
                            } else {
                                st
                            }
                        }
                    }
                )
            } finally {
                val remaining = activeVoiceTranscriptions.decrementAndGet().coerceAtLeast(0)
                _state.update { it.copy(voiceBusy = remaining > 0) }
                withContext(NonCancellable + Dispatchers.IO) { runCatching { file.delete() } }
            }
        }
    }

    fun resolveConfirmation(decision: ToolDecision) {
        val pending = _state.value.pendingConfirmation ?: return
        val sid = _state.value.sessionId
        // 归属表同步清掉，否则切回这个会话时浮层会「复活」成已答过的那一条
        runs.clearPending(sid)
        // 用户刚完成确认，刷新看门狗心跳，避免长思考后点允许立即被误判僵死取消。
        if (sid != null) {
            lastEventAtMs[sid] = monotonicNowMs()
        }
        pending.respond(decision)
        _state.update { it.copy(pendingConfirmation = null) }
    }


    /**
     * 真正跑一轮对话：组装人设/技能/记忆提示词，收集 AgentEvent 并回写到 state。
     *
     * 从 [dispatch] 的 launch 体内抽出，只为拆行数。事件分支、catch 顺序、
     * finally 里的状态复位与排队续发位置均未改动（三条退出路径都要走到 finally）。
     */
    private suspend fun runDispatch(
        sessionId: Long,
        typedText: String,
        text: String,
        attachments: List<Attachment>,
        settings: AppSettings,
        activePersona: PersonaEntity?,
        /**
         * 全局原样快照（P2②）：[launchDispatch] 捕获的 baseSettings，未经会话覆盖 /
         * persona 合并 / run 覆盖。只给角色工具当供应商槽基准，**不要**换成 settings
         * （那会把会话覆盖的模型带进槽判定），也不要在此回读 `_state.value.settings`。
         */
        globalSettings: AppSettings,
        /** 本轮启动瞬间冻结的工作区快照：传进 RunScope 与附件镜像，避免途中切换全局工作区导致串目录。 */
        workspace: com.mobileagent.data.workspace.Workspace
    ) {
        // 初始化和模型事件流必须共用一个 try/finally：初始化里的挂起调用也能被停止，
        // 若落在 finally 外，取消会遗留 RunController 占位，导致同会话后续消息永久入队。
        try {
            val theme = com.mobileagent.util.runCatchingCancellable { locator.settingsStore.themeSettings.first() }.getOrNull()
            var effectiveTypedText = typedText
            var effectiveText = text
            var effectiveAttachments = attachments
            if (theme != null &&
                theme.autoConvertLongTextToDoc &&
                LongTextDocumentConverter.shouldConvert(typedText, theme.longTextToDocThreshold)
            ) {
                val doc = attachmentManager.createTextAttachment(typedText)
                if (doc != null) {
                    val notice = str(R.string.chat_long_text_converted_notice, doc.name)
                    effectiveTypedText = notice
                    effectiveText = LongTextDocumentConverter.replaceBodyKeepingPrefix(text, typedText, notice)
                    effectiveAttachments = attachments.filterNot { LongTextDocumentConverter.isAutoConvertedName(it.name) } + doc
                }
            }
            // 记忆召回与相关技能匹配继续使用原始用户输入，避免转文档后丢失原文关键词；
            // 附件列表用 effectiveAttachments，确保新生成的文本文档同步镜像到工作区 .attachments/。
            val context = prepareRunContext(sessionId, text, effectiveAttachments, settings, activePersona, workspace)
            // carryOver 是一次性快照：取走即清空，避免下一轮重复注入同一段上下文
            val snapshot = if (carryOverSessionId == null || carryOverSessionId == sessionId) {
                carryOver.also {
                    carryOver = null
                    carryOverSessionId = null
                }
            } else {
                null
            }
            locator.runAgent(
                sessionId, effectiveText, settings, context.personaPrompt, effectiveAttachments, context.memories,
                carryOver = snapshot,
                outputLanguageInstruction = locator.outputLanguageInstruction(),
                // 引用前缀只进本轮请求：落库/历史/标题都用用户原话
                storedText = effectiveTypedText,
                // 助手归属随 run 走（P1）：本条可能属于别的会话，persona 已在 launchDispatch
                // 按 payload 快照选好，这里传的就是启动时那一个，不在 run 内回读全局。
                personaId = activePersona?.id,
                // 角色工具的供应商槽基准（P2②）：全局原样，冻结点在 launchDispatch。
                globalSettings = globalSettings,
                // 本轮相关技能（1.23.97）：按输入筛选、每轮不同，故走记忆同通道注入，
                // 不进 personaPrompt（那段要跨轮逐字一致才能命中前缀缓存）。
                skillRelevantText = context.skillRelevantText,
                // 工具执行期心跳（1.23.115）：run_team / spawn_agent / run_shell 这类
                // timeoutMs == null 的长工具执行时一条事件都不发，看门狗 120s 后会误判
                // 「僵死」并取消整条 run（连带子代理成员一起 CANCELED）。
                // 心跳只刷新存活时间戳，不产生事件、不动任何界面状态。
                onToolHeartbeat = { lastEventAtMs[sessionId] = monotonicNowMs() },
                workspace = workspace
            ).collect { event ->
                // 自动命名继续基于原始用户输入，避免首轮会话标题退化成通用转文档提示
                handleRunEvent(event, sessionId, typedText, settings, activePersona, context)
            }
        } catch (e: CancellationException) {
            // 用户点了停止：取消不是失败，不能弹错误横幅
            throw e
        } catch (e: Exception) {
            // 最后防线：请求层（AgentRunner）与工具层（ToolRegistry）都没接住的异常落到这里。
            // 以前只透传 e.message，message 为 null 时界面只剩兜底文案「运行失败」，
            // 且这里不落日志——错误日志页毫无线索，问题无从排查（1.19.7 现场踩坑）。
            AppLog.error("chat", "对话运行异常：${humanizeError(e)}", e)
            reportSessionError(
                sessionId,
                e.message?.takeIf { it.isNotBlank() }
                    ?: "${str(R.string.chat_run_failed)}（${e::class.simpleName ?: "未知错误"}，详见错误日志）"
            )
            // 失败态原因交给结束通知（正常完成 / 用户主动停止不登记）：message 为空时退回异常类名
            failReasons[sessionId] = e.message?.takeIf { it.isNotBlank() }
                ?: (e::class.simpleName ?: "运行失败")
        } finally {
            // 带上自己的 Job：看门狗/自愈若已强行复位并启动同会话新任务，这里不能再复位一次
            releaseRunSlot(sessionId, expectedJob = coroutineContext[Job])
        }
    }

    /**
     * 一轮对话的初始化结果：本轮提示词、注入的记忆与自动命名资格。
     *
     * 抽出来是为了让 [runDispatch] 只剩「初始化 → 收集事件 → 收尾」三段骨架。
     * 字段赋值顺序即原局部变量的求值顺序，不要重排（自动命名资格必须在写库前取）。
     */
    private class RunContext(
        /** 本轮允许自动命名时带上库里的旧 (state, attempts)；null = 本轮没资格。 */
        val autoTitleGate: AutoTitleGate?,
        val personaPrompt: String,
        val memories: List<String>,
        val injectedCount: Int,
        /**
         * 本轮相关技能的注入文本（1.23.97）：由 [SkillCatalog.renderRelevant] 渲染，
         * 空串 = 本轮无命中，不注入。**不拼进 [personaPrompt]**——那段是系统提示首段，
         * 要跨轮逐字一致才能命中前缀缓存；这段每轮按输入变化，走独立 system 消息通道。
         */
        val skillRelevantText: String
    )

    /**
     * 组装本轮提示词与注入记忆。
     *
     * 顺序与拆分前的 `runDispatch` 逐行一致：先取自动命名资格（此时标题还没被改），
     * 再镜像文本附件、拼技能/插件块、按检索结果注入记忆、登记去重基线、回写命中计数。
     */
    private suspend fun prepareRunContext(
        sessionId: Long,
        text: String,
        attachments: List<Attachment>,
        settings: AppSettings,
        activePersona: PersonaEntity?,
        workspace: com.mobileagent.data.workspace.Workspace
    ): RunContext {
        // 会话列表由 Room Flow 异步驱动，刚创建/切入的新会话可能尚未出现在 UI sessions 快照里。
        // 自动命名资格以数据库里的标题状态机为准（不再比标题字符串），否则首轮任务可能在 Finished 时被永久漏掉。
        val autoTitleGate = try {
            // 用 ?.let 而不是 `session == null ||`：else 分支要拿到非空行，智能转换不跨 when 的条件传播。
            locator.chatRepository.getSession(sessionId)?.let { session ->
                when {
                    // done / failed / user 都是终态，属于正常路径，这里不打日志免得每轮对话都刷一条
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
                "gate=skip session=$sessionId reason=read-failed detail=${e.message ?: e::class.simpleName}", e
            )
            null
        }
        // 文本附件在工作区里留一份副本，供模型在注入被截断后用 read_file 读全原文
        attachmentManager.mirrorTextAttachmentsToWorkspace(attachments, workspace)
        val skills = locator.extensionRepository.enabledSkills()
        // 技能目录进系统提示首段：必须跨轮逐字一致，否则前缀缓存逐轮失效。
        val skillCatalog = com.mobileagent.agent.SkillCatalog.render(skills)
        // 本轮相关技能走独立 system 消息（与记忆同通道）：这里按本轮输入筛选，
        // 每轮都不同，因此绝不能拼进上面的 personaPrompt。
        val skillRelevantText = com.mobileagent.agent.SkillCatalog.renderRelevant(
            com.mobileagent.agent.SkillCatalog.selectRelevant(skills, text)
        )
        val pluginBlock = locator.extensionRepository.enabledPluginPrompts()
            .joinToString("") { "\n\n$it" }
        val personaPrompt = expandPromptVars(
            activePersona?.systemPrompt?.takeIf { it.isNotBlank() } ?: settings.systemPrompt,
            settings,
            activePersona
        ) + skillCatalog + pluginBlock
        // 记忆按检索结果注入（TopK + 每类配额），不再整段塞全部启用记忆：
        // 全量注入既挤上下文，也容易把无关记忆带进回答。本轮输入就是检索信号；
        // 无命中时退化为「pinned → 类别顺序 → 更新时间」，保证常用偏好仍在。
        // run 内（含每轮重召回）用 run 启动时的检索配置快照，跑到一半改 TopK 不影响本轮；
        // 非 run 上下文（插件桥 / 单测）才回读实时 prefs，行为与改前一致。
        val recallConfig = currentRunRecallConfigOr { locator.settingsStore.memoryRecallConfig() }
        val recalled = locator.memoryRepository.selectDetailed(
            locator.memoryRepository.enabledFor(activePersona),
            text,
            recallConfig
        )
        val memories = recalled.map { it.memory.content }
        // 每轮重召回（1.21.34 P1）：把首轮注入行按会话交给 ServiceLocator，供第 2+ 轮去重。
        // 1.21.41（P2-8）：原为进程级单槽，两个会话并发会互相覆盖去重基线。
        locator.rememberRunMemories(sessionId, memories)
        // M5′（1.21.22）：记下本轮注入条数，Finished 拿到 messageId 后写进 state，
        // 气泡 meta 行据此显示「记忆 n」（仍受「显示消息元信息」开关门控）。
        val injectedCount = memories.size
        // 命中回写（1.21.18）：useCount / lastUsedAt 供检索的「常用优先」轻加权。
        // 不阻塞本轮请求，也允许失败——统计丢了只影响下一次排序，不影响这次回答。
        if (recalled.isNotEmpty()) {
            val usedIds = recalled.map { it.memory.id }
            viewModelScope.launch {
                com.mobileagent.util.runCatchingCancellable { locator.memoryRepository.bumpUsage(usedIds) }
            }
        }
        return RunContext(autoTitleGate, personaPrompt, memories, injectedCount, skillRelevantText)
    }

    /**
     * 单个 [AgentEvent] 的界面回写分支。
     *
     * 全部按 [sessionId] 归属更新：后台会话跑到第几轮不能改前台的轮次条。
     * `Finished` 里的自动命名 / 记忆摘要 / 「记忆 n」计数都只影响本条回复的展示与落库。
     */
    private suspend fun handleRunEvent(
        event: AgentEvent,
        sessionId: Long,
        typedText: String,
        settings: AppSettings,
        activePersona: PersonaEntity?,
        context: RunContext
    ) {
        // 看门狗心跳：收到任何事件（正文/思考/轮次/工具/进度/错误/结束）都算这条流还活着
        lastEventAtMs[sessionId] = monotonicNowMs()
        when (event) {
            // 流式事件（正文/思考/轮次/工具/进度）统一交给 ChatStreamController（第 4 阶段抽出）：
            // 缓冲隔离、节流与思考段收束逻辑见该类；这里只做事件分派。
            is AgentEvent.Delta -> streamController.onDelta(sessionId)
            is AgentEvent.ReasoningDelta -> streamController.onReasoningDelta(sessionId, event.text)
            is AgentEvent.Round -> streamController.onRound(sessionId, event.index, event.max)
            is AgentEvent.ToolStart -> streamController.onToolStart(sessionId, event.name, event.argsJson)
            is AgentEvent.ToolEnd -> streamController.onToolEnd(sessionId)
            is AgentEvent.ProviderToolProgress ->
                streamController.onProviderToolProgress(sessionId, event.progress)
            is AgentEvent.ConfirmTool -> {
                // 按会话归属：只有用户正看着这个会话时才弹浮层（问题 2 的并发坑）
                val pending = PendingConfirmation(
                    toolName = event.name,
                    argsJson = event.argsJson,
                    respond = event.respond,
                    diffPreview = event.diffPreview,
                    perCallOnly = event.perCallOnly
                )
                runs.putPending(sessionId, pending)
                updateFor(sessionId) { it.copy(pendingConfirmation = pending) }
            }
            is AgentEvent.AskUser -> {
                // UI 选择卡片尚未接入：安全取消，防止调用方协程永久挂起
                event.respond(com.mobileagent.agent.AskUserResponse(cancelled = true))
            }
            is AgentEvent.Error -> {
                reportSessionError(sessionId, event.message)
                // 运行因错误结束：登记原因，收尾时换成「已中断」文案。
                // 注意这里的 cancel 基本不会命中——事件收集还在进行时本会话槽位仍占着，
                // 真正撤通知在 releaseRunSlot；带 reason 只是为了兜住「槽位已释放后才收到 Error」。
                event.message?.takeIf { it.isNotBlank() }?.let { failReasons[sessionId] = it }
                // 只有全部会话都停了才撤通知，否则会把并发会话的进度一起抹掉
                if (runs.size == 0) ChatProgressNotifier.cancel(app, event.message)
            }
            // 主对话的 token 统计由 AgentRunner 自己落库，界面无需处理
            is AgentEvent.Usage -> Unit
            is AgentEvent.Finished -> {
                context.autoTitleGate?.let { gate ->
                    // 标题生成异步执行，不阻塞首轮回复；CAS + commit 的 WHERE 保证不覆盖用户手动改名。
                    postProcessor.generateSessionTitle(
                        sessionId = sessionId,
                        userText = typedText,
                        assistantMessageId = event.messageId,
                        settings = settings,
                        gate = gate
                    )
                }
                refreshMessageCount(sessionId)
                if (settings.autoMemory && (activePersona?.allowsAutoMemory() != false)) postProcessor.summarizeMemories(sessionId, settings, activePersona?.id)
                // M5′（1.21.22）：把「本轮用了多少条长期记忆」挂到这条回复上。
                // 只影响气泡 meta 行的显示，不参与检索/排序，也不落库。
                if (context.injectedCount > 0) {
                    _state.update { st ->
                        val merged = st.injectedMemoryCounts.toMutableMap()
                        merged[event.messageId] = context.injectedCount
                        while (merged.size > MAX_INJECTED_MEMORY_ENTRIES) {
                            merged.remove(merged.keys.first())
                        }
                        st.copy(injectedMemoryCounts = merged)
                    }
                }
            }
        }
    }

    /**
     * 一轮对话的收尾复位：释放占位与待确认、清本轮人设、复位 running 等界面状态，
     * 最后续发排队条目。
     *
     * 正常完成 / 报错 / 被取消三条路径都走这里（由 [runDispatch] 的 finally 调用）。
     *
     * [expectedJob] 非空时只在槽位仍归它所有时复位：看门狗/自愈可能已强行释放，
     * 甚至同会话新任务已经接管槽位，迟到的旧 finally 不能二次复位，否则会抹掉新任务。
     * [drain] 为 false 时跳过末尾的排队续发：自愈入口紧接着就要直接派发用户的新消息，
     * 不能让队列旧条目抢先占走槽位。
     */
    private fun releaseRunSlot(
        sessionId: Long,
        expectedJob: Job? = null,
        drain: Boolean = true
    ) {
        if (expectedJob != null) {
            // 槽位已不在了（被看门狗/自愈释放过）→ 已经复位过，直接返回
            if (!runs.isRunning(sessionId)) return
            val owner = runs.activeJob(sessionId)
            // 槽位已被同会话新任务接管 → 旧任务的收尾不能再动它
            if (owner != null && owner !== expectedJob) return
        }
        // 释放本会话的占位（别的会话的占位与 UI 状态一概不动）
        runs.release(sessionId)
        runs.clearPending(sessionId)?.respond?.invoke(ToolDecision.DENY)
        runPersonaIds.remove(sessionId)
        runWorkspaceNames.remove(sessionId)
        lastEventAtMs.remove(sessionId)
        // 本轮结束：草稿与缓冲一起清掉（同 Round 分支的理由），表项一并移除，
        // 免得长时间不用的会话在表里留下空 StringBuilder 与旧时间戳（取消收尾同样走这里）。
        streamController.clearSession(sessionId)
        updateFor(sessionId) {
            it.copy(
                running = false,
                lockedWorkspaceName = null,
                currentRound = 0,
                runningTool = null,
                // 成功/失败终态留在最后一条助手消息上，便于用户看完进度；
                // 中途取消或断流则清掉未完成状态，避免留下永久转圈。
                nativeToolProgress = it.nativeToolProgress?.takeIf { progress ->
                    progress.isFinished || progress.isFailed
                },
                pendingConfirmation = null,
                // 思考草稿随本轮结束作废：不清会串到下一次提问的开头
                thinkingDraft = "",
                // 思考状态位同样作废：本轮已结束，卡片不能停在「思考中…」
                thinkingStreaming = false,
                thinkingMs = null
            )
        }
        // 当前会话的 running 按占位重算（用户可能已经切到别的会话上看进度）
        syncRunning()
        // 报错路径登记过原因 → 「已中断」文案；正常完成 / 用户停止没登记 → 原「已结束」摘要。
        // 原因无论是否要撤通知都取走：多会话并行时本条先结束，留着会给下次误用。
        val failReason = failReasons.remove(sessionId)
        // O3（1.21.8）：正常完成 / 报错 / 被取消 三条路径都走这里，统一撤掉常驻通知。
        // 多会话并行时只有全部跑完才撤，否则会把别人的进度通知一起抹掉。
        if (runs.size == 0) {
            if (failReason == null) {
                ChatProgressNotifier.cancel(app)
            } else {
                ChatProgressNotifier.cancel(app, failReason)
            }
        }
        if (drain) {
            // 排队续发放在最后：正常完成/报错/被取消三条路径都会走到这里。
            // 先续本会话的条目，再兜一刀「并发满时被挡下的其它会话」；
            // 单条失败不会重复入队，故不会无限循环。
            if (!drainQueue(sessionId)) {
                drainAny()
            }
        }
    }

    /**
     * 僵死巡检：对每个仍在运行的会话，若距离最后一次 AgentEvent 已超过
     * [WATCHDOG_IDLE_TIMEOUT_MS]，强制取消并复位它的运行态。
     */
    private fun watchdogTick(
        nowMs: Long = monotonicNowMs(),
        prevTickAtMs: Long = 0L
    ) {
        val runningIds = runs.runningSessionIds()
        if (runningIds.isEmpty()) return
        if (shouldGrantFreezeGrace(prevTickAtMs, nowMs)) {
            AppLog.info(
                "chat",
                "看门狗：检测到巡检间隔异常拉长（${nowMs - prevTickAtMs}ms），判定为后台冻结恢复，为 ${runningIds.size} 个运行中会话刷新一次宽限心跳"
            )
            runningIds.forEach { sid -> lastEventAtMs[sid] = nowMs }
            return
        }
        val stale = runningIds.filter { sid ->
            // 等待用户确认工具调用期间不应计为网络僵死。
            if (runs.pendingFor(sid) != null) return@filter false
            val last = lastEventAtMs[sid]
            if (last == null) {
                // 正常 reserve 时就会写入；缺失按「刚活跃」兜底，避免误杀刚占位的会话
                lastEventAtMs[sid] = nowMs
                false
            } else {
                isStale(last, nowMs, WATCHDOG_IDLE_TIMEOUT_MS)
            }
        }
        stale.forEach { sid ->
            AppLog.info(
                "chat",
                "看门狗：会话 $sid 超过 ${WATCHDOG_IDLE_TIMEOUT_MS}ms 无事件，自动复位运行态"
            )
            // 先取消旧 job 再复用收尾复位（释放占位、清思考缓冲、复位 UI、syncRunning）。
            // drainQueue/drainAny 都是 viewModelScope.launch 起的异步续发，不会回到本函数；
            // 新任务 reserve 时会刷新 lastEventAtMs，且 stale 是快照，同一轮巡检不会重复命中。
            runs.cancel(sid)
            releaseRunSlot(sid)
        }
    }
}



/** 抽屉徽标全量重算时最多扫多少个会话（与 ChatRepository 的扫描上限保持一致）。 */
private const val BADGE_SCAN_LIMIT = 30

/** 全局搜索防抖窗口（UX Batch 1.4）：250ms 内不认为用户已停止输入。 */

/**
 * 「记忆 n」计数表的条目上限（1.21.22）：只保留最近这么多条助手消息的注入条数。
 * 超了丢最旧的——meta 行只是透明度信息，长会话里丢早期计数不影响任何功能。
 */
private const val MAX_INJECTED_MEMORY_ENTRIES = 200

