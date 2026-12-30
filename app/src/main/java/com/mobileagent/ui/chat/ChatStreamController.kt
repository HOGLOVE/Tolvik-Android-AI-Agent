package com.mobileagent.ui.chat

import com.mobileagent.net.NativeToolProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * 流式事件收集、思考草稿节流与取消收尾（第 4 阶段从 [ChatViewModel] 抽出的 ChatStreamController）。
 *
 * 职责边界：按 sessionId 隔离的思考草稿缓冲、推送节流、轮次/工具切换时的思考段收束，
 * 以及本轮结束（正常/失败/取消）时的缓冲清理。不改任何业务落库，也不发请求。
 *
 * 为什么按会话隔离：流式事件是「一个事件一次调用」，局部缓冲活不过单个事件，
 * 只能用常驻表；而多会话并发跑时共用一个 StringBuilder 会把两个会话的思考串在一起。
 */
internal class ChatStreamController(
    private val scope: CoroutineScope,
    /** 只在该会话仍是当前会话时改 UI 状态（由 ViewModel 提供，语义与抽取前一致）。 */
    private val updateFor: (Long, (ChatUiState) -> ChatUiState) -> Unit,
    private val currentState: () -> ChatUiState,
    /** 通知栏进度刷新（轮次/工具名变化）。 */
    private val onProgress: (Long, Int, Int, String?) -> Unit,
    /** 时间源：单测可注入；生产用系统墙钟。 */
    private val wallClock: () -> Long = System::currentTimeMillis
) {
    /**
     * 思考草稿的按会话累积缓冲（节流用）。
     *
     * 为什么要节流：reasoning 是逐 token 到达的，每个 token 都拼一次 String 再整份 copy
     * [ChatUiState]，会让整组气泡每秒重组数十次；对照 [SubAgentRun.TEXT_EMIT_INTERVAL_MS]
     * 的正文节流，思考草稿同理，攒够间隔再整体推送。
     *
     * 为什么按 sessionId 隔离：[onReasoningDelta] 是「一个事件一次调用」，局部缓冲活不过单个事件，
     * 只能用常驻表；而多会话并发跑时共用一个 StringBuilder 会把两个会话的思考串在一起。
     */
    private val thinkingBufs = ConcurrentHashMap<Long, StringBuilder>()

    /** 各会话上次把思考草稿推给 UI 的时刻（毫秒时间戳）；与 [thinkingBufs] 同生命周期。 */
    private val thinkingEmitAtMs = ConcurrentHashMap<Long, Long>()

    /**
     * 各会话当前思考段的起始时刻（毫秒时间戳）；与 [thinkingBufs] 同生命周期。
     *
     * 首颗 reasoning token 到达时写入，思考段结束时取走并算耗时。与隔壁两张表一样按会话隔离：
     * 并发会话共用一个时间戳会把两段思考的耗时算成一段。
     */
    private val thinkingStartedAtMs = ConcurrentHashMap<Long, Long>()

    /**
     * 各会话挂起的「末段补推」任务（trailing edge 节流）。
     *
     * 节流只在【有新 token 进来】时判定：最后一个 token 若恰好落在窗口内，就再没有下一次
     * 判定机会，草稿会停在倒数第二个窗口的位置。这里在窗口到点时单独补推一次，把末段字符
     * 补上屏。轮次切换与本轮收尾会把任务取消，避免已清空的草稿被补推「复活」。
     */
    private val thinkingFlushJobs = ConcurrentHashMap<Long, Job>()
    private val sessionRounds = ConcurrentHashMap<Long, Pair<Int, Int>>()
    private val sessionRunningTools = ConcurrentHashMap<Long, String>()

    /** 立刻推一次该会话缓冲里尚未上屏的思考残余（不动缓冲，清空仍归 Round / 收尾负责）。 */
    private fun snapshotThinkingBuf(sessionId: Long): String? {
        val buf = thinkingBufs[sessionId] ?: return null
        return synchronized(buf) { if (buf.isEmpty()) null else buf.toString() }
    }

    private fun flushThinkingTail(sessionId: Long) {
        val pending = snapshotThinkingBuf(sessionId) ?: return
        thinkingEmitAtMs[sessionId] = wallClock()
        updateFor(sessionId) {
            val next = it.copy(thinkingDraft = pending)
            // 起点还在＝这一段还没收束：补推的草稿要按「还在想」显示。
            // 起点已被 ToolStart / 正文首 token 取走时不能翻回流式，否则收起的卡片会被补推重新展开。
            if (thinkingStartedAtMs.containsKey(sessionId)) next.startThinkingSegment() else next
        }
    }

    /**
     * 首个正文 Delta 到来＝思考段结束：算出耗时并把卡片收成一行「思考了 X 秒」。
     * 这个分支每个 token 都会走，所以只在真的还有思考段在流（起点还在）时才 copy 一次 state，
     * 否则整组气泡会被逐 token 重组。
     */
    fun onDelta(sessionId: Long) {
        val started = thinkingStartedAtMs[sessionId]
        // 只看本会话的思考段起点：_state 是当前前台会话的状态，用作判断会在
        // 「后台会话收 Delta、前台会话在流式」时误判，白跑一次空收束。
        if (started != null) {
            thinkingFlushJobs.remove(sessionId)?.cancel()
            // 取走起点（同一会话只会收束一次，后续 token 不再进这个分支）
            thinkingStartedAtMs.remove(sessionId)
            val elapsed = (wallClock() - started).coerceAtLeast(0L)
            val tail = snapshotThinkingBuf(sessionId)
            if (tail != null) thinkingEmitAtMs[sessionId] = wallClock()
            updateFor(sessionId) { state ->
                val base = if (tail != null) state.copy(thinkingDraft = tail) else state
                base.finishThinkingSegment(elapsed)
            }
        }
    }

    /** 逐 token 累积到该会话的缓冲，按间隔整体推送：每 token 都整份 copy 会触发整组气泡重组。 */
    private val sessionEpochs = java.util.concurrent.ConcurrentHashMap<Long, Long>()

    private fun currentEpoch(sessionId: Long): Long = sessionEpochs[sessionId] ?: 0L

    fun onReasoningDelta(sessionId: Long, text: String) {
        val epoch = currentEpoch(sessionId)
        val buf = thinkingBufs.getOrPut(sessionId) { StringBuilder() }
        synchronized(buf) {
            if (currentEpoch(sessionId) != epoch) return
            // 缓冲从空开始追加＝这一段的第一颗 token，记下起点用于算这一段想多久
            if (buf.isEmpty()) thinkingStartedAtMs[sessionId] = wallClock()
            buf.append(text)
        }
        val elapsed = wallClock() - (thinkingEmitAtMs[sessionId] ?: 0L)
        if (elapsed >= THINKING_EMIT_INTERVAL_MS) {
            if (currentEpoch(sessionId) != epoch) return
            // 到点了再物化整段字符串，避免窗口内每颗 token 都做 O(N) 拷贝。
            val snapshot = synchronized(buf) { buf.toString() }
            thinkingFlushJobs.remove(sessionId)?.cancel()
            thinkingEmitAtMs[sessionId] = wallClock()
            if (currentEpoch(sessionId) != epoch) return
            updateFor(sessionId) {
                it.copy(thinkingDraft = snapshot).startThinkingSegment()
            }
        } else if (!thinkingFlushJobs.containsKey(sessionId)) {
            if (currentEpoch(sessionId) != epoch) return
            // 窗口内先不发，挂一个到点的补推：用 LAZY + putIfAbsent 保证原子注册，避免竞态遗留孤儿协程。
            val wait = THINKING_EMIT_INTERVAL_MS - elapsed
            val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                delay(wait)
                val self = coroutineContext[Job]
                if (self != null) thinkingFlushJobs.remove(sessionId, self) else thinkingFlushJobs.remove(sessionId)
                if (currentEpoch(sessionId) == epoch) flushThinkingTail(sessionId)
            }
            if (currentEpoch(sessionId) == epoch && thinkingFlushJobs.putIfAbsent(sessionId, job) == null) {
                job.start()
            } else {
                job.cancel()
            }
        }
    }

    /** 进入新一轮：复位思考缓冲与 UI 轮次条，并刷新通知栏。 */
    fun onRound(sessionId: Long, index: Int, max: Int) {
        // 只写当前会话的 UI：后台会话跑到第几轮不能改前台的轮次条
        // 轮次一变＝上一轮的思考草稿作废，清空避免跨轮拼接
        // 缓冲与计时必须一起复位：只清 state 的话，下一轮草稿会接在上一轮的尾巴上
        thinkingFlushJobs.remove(sessionId)?.cancel()
        thinkingBufs[sessionId]?.let { buf -> synchronized(buf) { buf.setLength(0) } }
        thinkingEmitAtMs[sessionId] = 0L
        thinkingStartedAtMs.remove(sessionId)
        updateFor(sessionId) {
            it.copy(
                currentRound = index,
                maxRounds = max,
                thinkingDraft = "",
                // 轮次切换＝上一段的思考状态位一并作废，别把旧耗时挂到新一轮的卡片上
                thinkingStreaming = false,
                thinkingMs = null
            )
        }
        sessionRounds[sessionId] = index to max
        // 新轮次开始时清掉上一轮残留的工具名，避免异常跳过 onToolEnd 时把旧工具名带进新轮次通知与快照。
        sessionRunningTools.remove(sessionId)
        // O3（1.21.8）：轮次一变就刷新通知栏，退到后台也能看到跑到第几轮（按 sessionId 隔离，不读前台会话状态）
        onProgress(sessionId, index, max, null)
    }

    /** 工具开始：思考结束 → 立刻把思考卡片收成一行，并更新运行工具与通知栏。 */
    fun onToolStart(sessionId: Long, name: String, argsJson: String = "") {
        val displayTool = formatToolAction(name, argsJson)
        // 思考结束 → 发起工具：立刻取消挂起的补推并把思考卡片收成一行。
        thinkingFlushJobs.remove(sessionId)?.cancel()
        val started = thinkingStartedAtMs.remove(sessionId)
        val elapsed = if (started != null) {
            (wallClock() - started).coerceAtLeast(0L)
        } else {
            null
        }
        val tail = if (started != null) snapshotThinkingBuf(sessionId) else null
        if (tail != null) thinkingEmitAtMs[sessionId] = wallClock()
        updateFor(sessionId) {
            val next = it.copy(runningTool = displayTool, nativeToolProgress = null)
            // 没有可收束的思考段（本节没想过）就别动状态位，免得把已算好的耗时抹回 null
            if (it.thinkingStreaming || started != null) {
                val withTail = if (tail != null) next.copy(thinkingDraft = tail) else next
                withTail.finishThinkingSegment(elapsed)
            } else {
                next
            }
        }
        sessionRunningTools[sessionId] = displayTool
        val (round, max) = sessionRounds[sessionId] ?: (0 to 0)
        onProgress(sessionId, round, max, displayTool)
    }

    fun onToolEnd(sessionId: Long) {
        sessionRunningTools.remove(sessionId)
        updateFor(sessionId) { it.copy(runningTool = null) }
    }

    fun onProviderToolProgress(sessionId: Long, progress: NativeToolProgress?) {
        updateFor(sessionId) { it.copy(nativeToolProgress = progress) }
    }

    /**
     * 本轮收尾（正常完成 / 报错 / 取消）：草稿与缓冲一起清掉（同 Round 的理由），
     * 表项一并移除，免得长时间不用的会话在表里留下空 StringBuilder 与旧时间戳。
     */
    /** 读取指定会话当前的流式运行快照，供切回后台运行中会话时恢复实时轮次、工具与思考态。 */
    fun snapshotFor(sessionId: Long): SessionStreamSnapshot {
        val (round, max) = sessionRounds[sessionId] ?: (0 to 0)
        return SessionStreamSnapshot(
            currentRound = round,
            maxRounds = max,
            runningTool = sessionRunningTools[sessionId],
            thinkingDraft = snapshotThinkingBuf(sessionId).orEmpty(),
            thinkingStreaming = thinkingStartedAtMs.containsKey(sessionId)
        )
    }

    fun clearSession(sessionId: Long) {
        sessionEpochs.compute(sessionId) { _, prev -> (prev ?: 0L) + 1L }
        thinkingFlushJobs.remove(sessionId)?.cancel()
        thinkingBufs.remove(sessionId)
        thinkingEmitAtMs.remove(sessionId)
        thinkingStartedAtMs.remove(sessionId)
        sessionRounds.remove(sessionId)
        sessionRunningTools.remove(sessionId)
    }
}

internal data class SessionStreamSnapshot(
    val currentRound: Int = 0,
    val maxRounds: Int = 0,
    val runningTool: String? = null,
    val thinkingDraft: String = "",
    val thinkingStreaming: Boolean = false
)

/**
 * 思考草稿推给 UI 的最小间隔。
 *
 * 对照 [SubAgentRun.TEXT_EMIT_INTERVAL_MS] 的正文节流：思考草稿同样是逐 token 到达，
 * 每 token 都写一次 state 会让整组气泡每秒重组数十次，攒到间隔再整体推送即可。
 */
private const val THINKING_EMIT_INTERVAL_MS = 100L


private const val FORMAT_TOOL_ACTION_MAX_ARGS_CHARS = 8_192

/** 从工具调用 argsJson 提取单行短预览，供折叠态实时标题与前台通知展示。 */
internal fun formatToolAction(name: String, argsJson: String): String {
    if (argsJson.isBlank() || argsJson.length > FORMAT_TOOL_ACTION_MAX_ARGS_CHARS) return name
    val obj = runCatching {
        kotlinx.serialization.json.Json.parseToJsonElement(argsJson) as? kotlinx.serialization.json.JsonObject
    }.getOrNull() ?: return name
    val preview = listOf("command", "cmd", "path", "file_path", "query", "url", "pattern")
        .firstNotNullOfOrNull { key ->
            (obj[key] as? kotlinx.serialization.json.JsonPrimitive)
                ?.takeIf { it.isString }
                ?.content
                ?.replace('\n', ' ')
                ?.replace('\r', ' ')
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        } ?: return name
    val clipped = if (preview.length > 36) preview.take(35) + "…" else preview
    return "$name: $clipped"
}
