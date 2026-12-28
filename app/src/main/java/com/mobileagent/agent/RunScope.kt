package com.mobileagent.agent

import com.mobileagent.data.repo.MemoryRecallConfig
import com.mobileagent.data.workspace.Workspace
import com.mobileagent.data.workspace.WorkspaceProvider
import com.mobileagent.model.AppSettings
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.currentCoroutineContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * 「一次 run 的作用域」——替换原先挂在 `ServiceLocator` 上的三个进程级单槽
 * （`activeRunSessionId` / `activeRunSummaryUpToId` / `activeRunRegoalUsed`）。
 *
 * 为什么必须换：单槽的语义是「最近一次 run」，两个会话并行时后启动的会话会把前一个
 * 覆盖掉——工具 `task` / `recall_history` 于是读到别人的会话 id（跨会话翻找历史、
 * 把 A 的 regoal 限额算到 B 头上）。
 *
 * 作用域怎么传：不改进 [AgentTool.invoke] 的签名（40+ 工具），改用协程上下文
 * [RunScopeElement]，与既有的 [SubAgentOwner] 同一套机制，`async(Dispatchers.IO)`
 * 会自动继承。写入点只有 [ToolExecutionEngine.executeToolCalls] 一处。
 *
 * [regoalUsed] 放在这里而不是工具实例字段：TaskTool 是进程级单例，字段会跨 run 累积，
 * 第二次任务就永远改不了目标（1.21.40 P2-5 的原注释）。放在 scope 里自然做到「每 run 一次」。
 */
class RunScope(
    /** 本次 run 所属会话。 */
    val sessionId: Long,
    summaryUpToId: Long? = null,
    /**
     * 本次 run 的助手（persona）id；-1 / null 都表示「全局池」。
     *
     * 为什么放进作用域：工具原先实时读全局 `cachedSettings.activePersonaId`，
     * 用户中途切助手后，正在跑的任务会把记忆/定时任务写进新助手名下（切走即串人格）。
     * 放这里后，run 内一律以启动时快照为准；非 run 上下文（插件桥 / 单测直调）
     * 拿到 null，工具回退全局值，旧行为不变。
     */
    val personaId: Long? = null,
    /**
     * 本次 run 实际生效的设置（全局 + 会话覆盖 + persona 合并 + run 覆盖）。
     *
     * 这是 [AgentRunner.run] 的 settings 形参同一个对象，不是之后再读的全局快照：
     * 会话覆盖与助手默认值都已在里面算好，工具据此取模型名才与本轮请求一致。
     */
    settings: AppSettings? = null,
    /**
     * run 启动瞬间的**全局**设置快照：P2 图像/翻译/OCR/视频 的「供应商槽基准」从这里取，
     * 保证运行中从外部 UI 改全局设置不影响本轮已启动的 run；
     * 若本轮内由 `settings` 工具主动修改了配置，则经 [updateSettingsFromGlobal] 热同步。
     */
    globalSettingsAtStart: AppSettings? = null,
    /**
     * 本次 run 启动瞬间的记忆检索配置快照；null = 未提供（子代理或单测），取用时回退 fallback。
     *
     * 为什么也要进快照：TopK / 每类配额 / 字符预算 / 类别顺序 / 触发词原先由
     * [com.mobileagent.ServiceLocator] 与 ChatViewModel 在每轮运行时回读实时 prefs，
     * 用户跑到一半改「记忆条数」就会改掉正在跑的这轮的检索口径。放进作用域后，
     * 同一轮里所有召回（spawn_agent / run_team / 每轮重召回）用同一份配置。
     */
    val recallConfig: MemoryRecallConfig? = null,
    /** 结构化用户澄清回调（仅主会话注入；子代理 / 定时任务为 null）。 */
    val askUserHandler: (suspend (AskUserRequest) -> AskUserResponse)? = null,
    /** 本次 run 对应的真实用户输入正文（供 task(plan) 刷新陈旧目标使用）。 */
    val currentUserText: String? = null,
    /**
     * 本次 run 启动时冻结的工作区快照；null = 未提供（非 run 上下文/单测），取用时回退全局激活工作区。
     *
     * 为什么放进作用域：工具层原先每次调用实时读 `WorkspaceProvider.current()`，
     * 用户在任务执行期间到设置页切换/浏览其它工作区，正在跑的任务会立刻串到新工作区读写文件或跑 shell。
     */
    workspace: Workspace? = null
) {
    /** 本次 run 生效设置；仅当本轮内由 `settings` 工具主动改配置时才经 [updateSettingsFromGlobal] 热同步。 */
    @Volatile
    var settings: AppSettings? = settings
        private set

    /** 本次 run 的全局设置基准；同上，仅由本轮内 `settings` 工具写成功后热同步。 */
    @Volatile
    var globalSettingsAtStart: AppSettings? = globalSettingsAtStart
        private set

    /**
     * 本轮内 `settings` 工具改完持久化配置后热刷新当前 run 快照：
     * - 无条件更新 [globalSettingsAtStart] 与 `providerConfigs`（让视频/生图/翻译/OCR 工具立即可见新端点与新模型）；
     * - 对未做会话/助手覆盖的角色模型字段（videoModel / imageModel / translateModel / ocrModel）同步更新；
     * - 若当前会话锁定了独立的聊天供应商（如 WorkBuddy），严格保留聊天槽位不被覆盖。
     */
    @Synchronized
    fun updateSettingsFromGlobal(freshGlobal: AppSettings) {
        val prevGlobal = globalSettingsAtStart
        globalSettingsAtStart = freshGlobal
        val cur = settings ?: return
        val sameChatSlot = prevGlobal != null && cur.providerId == prevGlobal.providerId
        val updatedVideo = if (prevGlobal == null || cur.videoModel == prevGlobal.videoModel) freshGlobal.videoModel else cur.videoModel
        val updatedImage = if (prevGlobal == null || cur.imageModel == prevGlobal.imageModel) freshGlobal.imageModel else cur.imageModel
        val updatedTranslate = if (prevGlobal == null || cur.translateModel == prevGlobal.translateModel) freshGlobal.translateModel else cur.translateModel
        val updatedOcr = if (prevGlobal == null || cur.ocrModel == prevGlobal.ocrModel) freshGlobal.ocrModel else cur.ocrModel
        settings = if (sameChatSlot) {
            cur.copy(
                providerId = freshGlobal.providerId,
                apiKey = if (cur.apiKey == prevGlobal.apiKey) freshGlobal.apiKey else cur.apiKey,
                baseUrl = if (cur.baseUrl == prevGlobal.baseUrl) freshGlobal.baseUrl else cur.baseUrl,
                model = if (cur.model == prevGlobal.model) freshGlobal.model else cur.model,
                apiPath = if (cur.apiPath == prevGlobal.apiPath) freshGlobal.apiPath else cur.apiPath,
                extraHeaders = if (cur.extraHeaders == prevGlobal.extraHeaders) freshGlobal.extraHeaders else cur.extraHeaders,
                providerConfigs = freshGlobal.providerConfigs,
                videoModel = updatedVideo,
                imageModel = updatedImage,
                translateModel = updatedTranslate,
                ocrModel = updatedOcr
            )
        } else {
            cur.copy(
                providerConfigs = freshGlobal.providerConfigs,
                videoModel = updatedVideo,
                imageModel = updatedImage,
                translateModel = updatedTranslate,
                ocrModel = updatedOcr
            )
        }
    }

    /** 本次 run 绑定的工作区；仅当本轮内主动调用 `workspace(action=switch)` 时才经 [updateWorkspace] 更新。 */
    @Volatile
    var workspace: Workspace? = workspace
        private set

    fun updateWorkspace(next: Workspace) {
        workspace = next
    }

    /** 摘要水位：压缩把早期消息折叠到哪条为止。run 中途压缩成功会前移，工具据此优先返回更旧的原文。 */
    @Volatile
    var summaryUpToId: Long? = summaryUpToId
        private set

    fun updateSummary(upTo: Long?) {
        summaryUpToId = upTo
    }

    private val regoalUsed = AtomicBoolean(false)

    /**
     * 工具输出「连续落到最短提示」的计数（1.24.6）：从每轮新建的 ledger 提到 run 级。
     *
     * 原先计数挂在 [ToolOutputBudgetLedger] 上，而 ledger 每轮在 executeToolCalls 里新建
     * ⇒ 跨轮恒归零，一轮只调 1 个工具时永远攒不到熔断阈值（EXHAUSTION_BREAKER_THRESHOLD），
     * 模型于是跨轮不停换招重试、直到轮次上限。放在 run 作用域里才真的「跨轮累计」。
     */
    internal val toolOutputExhaustionCounter = java.util.concurrent.atomic.AtomicInteger(0)

    /** 本次 run 是否已用过 task(regoal)。 */
    val regoalUsedNow: Boolean get() = regoalUsed.get()

    /** run 开始时清零（限额的作用域是「一次运行」，不是进程）。 */
    fun resetRegoal() {
        regoalUsed.set(false)
    }

    fun markRegoalUsed() {
        regoalUsed.set(true)
    }
}

private val runScopeThreadLocal = ThreadLocal<RunScope?>()

/**
 * 把 [scope] 挂到协程上下文上；工具执行期间经 [currentRunScope] 读取。
 * 同时实现 [ThreadContextElement]，让同步桥（如 JS 插件宿主桥、同步导出回调）也能经
 * [currentRunScopeOnThread] 读到当前 run 绑定的工作区快照。
 */
class RunScopeElement(val scope: RunScope) :
    AbstractCoroutineContextElement(Key),
    ThreadContextElement<RunScope?> {
    companion object Key : CoroutineContext.Key<RunScopeElement>

    override fun updateThreadContext(context: CoroutineContext): RunScope? {
        val previous = runScopeThreadLocal.get()
        runScopeThreadLocal.set(scope)
        return previous
    }

    override fun restoreThreadContext(context: CoroutineContext, oldState: RunScope?) {
        if (oldState == null) {
            runScopeThreadLocal.remove()
        } else {
            runScopeThreadLocal.set(oldState)
        }
    }
}

/** 同步上下文读取当前线程绑定的 run 作用域；非工具执行期返回 null。 */
fun currentRunScopeOnThread(): RunScope? = runScopeThreadLocal.get()

/** 当前协程所在的 run 作用域；非工具执行期（如单测直跑）返回 null。 */
suspend fun currentRunScope(): RunScope? =
    currentCoroutineContext()[RunScopeElement]?.scope

/** 当前 run 的会话 id；无作用域返回 null（工具据此走「无上下文」分支，不猜会话）。 */
suspend fun currentRunSessionId(): Long? = currentRunScope()?.sessionId

/**
 * 当前 run 的助手 id；非 run 上下文返回 null（工具据此回退全局 activePersonaId）。
 *
 * 只在 run 内可信：run 期间用户切助手不会改这个值，正在跑的任务照旧写自己的助手。
 */
suspend fun currentRunPersonaId(): Long? = currentRunScope()?.personaId

/**
 * 工具层取助手 id 的统一口径：run 内用启动快照，非 run 上下文回退 [fallback]。
 *
 * 为什么做成顶层函数：memory 与 schedule 两处都要同一套判据（[fallback] 的 -1 ＝ 全局池
 * → null），分开写迟早漂移；抽出来后这条判据可以被单测直接覆盖。
 */
suspend fun currentRunPersonaIdOr(fallback: Long?): Long? =
    currentRunPersonaId() ?: fallback?.takeIf { it >= 0 }

/**
 * run 启动瞬间的全局设置快照；非 run 上下文（或 P1 阶段尚未填充）回退 [fallback]。
 *
 * 与 [RunScope.settings] 的区别：settings 是「本轮请求实际用的设置」（含会话覆盖），
 * 这里是「供应商槽位基准」，P2 的成对继承/覆盖规则靠它判定槽位归属。
 */
suspend fun currentRunGlobalSettings(fallback: AppSettings): AppSettings =
    currentRunScope()?.globalSettingsAtStart ?: fallback

/**
 * run 内「本轮生效设置」的统一口径：run 快照优先，非 run 上下文才求值 [fallback]。
 *
 * 为什么需要它：子代理派发（spawn_agent / run_team）与每轮记忆重召回都在 run 内部运行，
 * 若这些闭包回读 `settingsStore` 的实时全局，会话 A 跑到一半切到助手 B 之后，
 * A 后续的子代理/召回就会拿着 B 的模型与人格执行——人格隔离只在 RunScope 里成立。
 *
 * [fallback] 是挂起 lambda 而非值：只在「确实没有 run 作用域」时才去读库取助手，
 * 正常 run 路径零额外 IO。
 */
suspend fun currentRunSettingsOr(fallback: suspend () -> AppSettings): AppSettings =
    currentRunScope()?.settings ?: fallback()

/**
 * run 内「记忆检索配置」的统一口径：run 启动快照优先，非 run 上下文才求值 [fallback]。
 *
 * 为什么需要它：检索配置只影响「选哪几条记忆」，不涉人格与模型路由，但它同样是每轮都会读的
 * 实时全局值——跑到一半把 TopK 从 8 改成 2，同一轮的第 2 轮重召回就会换上另一套口径。
 * 放进作用域后一轮内口径恒定。
 *
 * [fallback] 是挂起 lambda 而非值：只在「确实没有 run 作用域」时（插件桥 / 单测 / 定时任务）
 * 才去读一次 prefs，正常 run 路径零额外 IO。
 */
suspend fun currentRunRecallConfigOr(fallback: suspend () -> MemoryRecallConfig): MemoryRecallConfig =
    currentRunScope()?.recallConfig ?: fallback()

/** 当前 run 启动时冻结的工作区快照；非 run 上下文返回 null。 */
suspend fun currentRunWorkspace(): Workspace? = currentRunScope()?.workspace

/** 工具层取工作区的统一口径：run 内用启动快照，非 run 上下文回退 [fallback]。 */
suspend fun currentRunWorkspaceOr(fallback: () -> Workspace): Workspace =
    currentRunWorkspace() ?: fallback()

/** 同步上下文取工作区的统一口径：当前线程绑定了 run 作用域时优先用其工作区快照，否则回退 [fallback]。 */
fun currentRunWorkspaceOnThreadOr(fallback: () -> Workspace): Workspace =
    currentRunScopeOnThread()?.workspace ?: fallback()

/** 挂起工具取工作区的便捷扩展：run 内优先用冻结快照，非 run 上下文回退全局 [WorkspaceProvider.current]。 */
suspend fun WorkspaceProvider.currentForRun(): Workspace =
    currentRunWorkspaceOr { current() }

/** 同步桥取工作区的便捷扩展：run 线程内优先用冻结快照，非 run 上下文回退全局 [WorkspaceProvider.current]。 */
fun WorkspaceProvider.currentForRunSync(): Workspace =
    currentRunWorkspaceOnThreadOr { current() }
