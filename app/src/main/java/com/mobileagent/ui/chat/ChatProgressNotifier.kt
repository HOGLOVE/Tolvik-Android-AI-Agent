package com.mobileagent.ui.chat

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.mobileagent.MainActivity
import com.mobileagent.R
import com.mobileagent.data.task.TaskStep
import com.mobileagent.notify.NotificationIdSpace

/**
 * 对话运行中的进度通知（1.23.80：卡片式，带停止入口与结束态）。
 *
 * 呈现三层降级，任何一层失败都不崩：
 *  1. 首选：`RemoteViews` 自定义卡片（折叠 + 展开）；
 *  2. 降级：卡片构造/布局解析异常 → 标准通知 + `BigTextStyle` + `addAction`；
 *  3. 兜底：标准通知也异常 → 只有标题/正文的最小通知。
 * 「停止」入口在三条路径上都存在（卡片内 ImageView / 降级后的 addAction），
 * 指向同一个 [ChatRunActionReceiver]。
 *
 * 范围说明：只负责通知表现，**不迁生命周期**。[com.mobileagent.data.repo.ChatRepository.run]
 * 仍是 Flow，在 `viewModelScope` 里 collect；进程被杀即断流，通知随之消失。
 * 要做到「退到后台继续跑」得把 run 迁到 Service 作用域再回灌事件流，那是 L 级，不在本版。
 */
object ChatProgressNotifier {

    const val CHANNEL_ID = "chat_run"

    /** 与定时任务通知的 id / tag / requestCode 一起定义在 [NotificationIdSpace]，两处 id 空间统一隔开。 */
    private const val NOTIFICATION_ID = NotificationIdSpace.CHAT_ID

    /** 工具名上限：卡片单行约 20~24 个字，超出会挤掉轮次行。 */
    private const val TOOL_NAME_MAX = 24

    /** 会话名上限，同理防挤占标题行。 */
    private const val SESSION_TITLE_MAX = 24

    /** 结束态正文里带错误摘要时的上限。 */
    private const val ERROR_SUMMARY_MAX = 60

    /**
     * 节流窗口（毫秒）。
     *
     * 300ms 的依据：通知栏刷新在视觉上就是一次重绘，短于这个间隔的连发用户分辨不出，
     * 却每次都要重建 RemoteViews + 走一遍跨进程投递；再放长又会让进度看起来一顿一顿。
     */
    private const val THROTTLE_INTERVAL_MS = 300L

    /**
     * 本次运行起点：只在「首轮或换会话」时记一次，避免每轮 notify 把计时器拨回 0。
     * 写入点全在 ViewModel 主线程，`@Volatile` 只是给读侧留个可见性保障。
     */
    @Volatile
    private var startedAt = 0L

    @Volatile
    private var startedSessionId: Long? = null

    /** 已到达的最大轮次，用于结束态摘要。 */
    @Volatile
    private var lastRound = 0

    /** 工具调用计数：同一个工具连续刷新（同轮多次 notify）只算一次。 */
    @Volatile
    private var toolCalls = 0

    @Volatile
    private var lastToolName: String? = null

    /**
     * 节流器。放对象级而不是 per-call：同一进程里的多次 show 是同一个通知 id，
     * 「上次放行了什么」只有全局一份才有意义。
     */
    private val throttle = ProgressThrottle(THROTTLE_INTERVAL_MS)

    /**
     * 待发请求：窗口内到达的「内容不同」调用互相覆盖，只留最新一次。
     *
     * 只读写主线程，故用普通字段；`@Volatile` 是为防万一被别的线程读到半成品引用。
     */
    @Volatile
    private var pendingShow: ShowRequest? = null

    /**
     * 主线程 Handler：通知投递本身在别处也是主线程调用的，这里保持一致，免得 RemoteViews 跨线程用。
     *
     * 必须是 lazy 而不是直接初始化：object 的类初始化发生在**所有**静态调用之前，
     * 而 `Looper.getMainLooper()` 在纯 JVM 单测里是抛异常的桩方法——直接写在字段上会连带
     * 让 `formatProgressBody` / `showKey` 这些纯函数一并不可用。实际用到它的一定是带 Context
     * 的 show/cancel/drop，那时候早已在 Android 运行时里。
     */
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    /** 延迟补发：不写成 lambda，是为了能整块 removeCallbacks（新调用覆盖旧待发 / 取消时撤销）。 */
    private val pendingPost = Runnable {
        val request = pendingShow ?: return@Runnable
        pendingShow = null
        // 重新走一遍 allow：等待期间若有新调用已放行，这里按更近的时间戳判定，不必重复发
        if (!throttle.allow(request.key, SystemClock.elapsedRealtime())) return@Runnable
        renderAndPost(request)
    }

    /**
     * 轮次文案的资源选择（纯函数，可单测）。
     *
     * - [RoundLabelKind.NONE]：轮次还没开始（round ≤ 0），不写轮次；
     * - [RoundLabelKind.UNBOUNDED]：设置里「轮次上限」为不限（`maxRounds ≤ 0`），只能给「第 n 轮」，
     *   不能带分母——否则就是老版本那句「第 1/0 轮」；
     * - [RoundLabelKind.BOUNDED]：有上限，可以给「第 n/m 轮」。
     *
     * 判据与 UI 侧 [RunBlocks.title] 的 `maxRounds > 0` 保持一致，两边不能各说各话。
     */
    internal enum class RoundLabelKind { NONE, UNBOUNDED, BOUNDED }

    internal fun roundLabelKind(round: Int, maxRounds: Int): RoundLabelKind = when {
        round <= 0 -> RoundLabelKind.NONE
        maxRounds > 0 -> RoundLabelKind.BOUNDED
        else -> RoundLabelKind.UNBOUNDED
    }

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.chat_run_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = context.getString(R.string.chat_run_channel_desc)
                // 运行中提示是状态而非事件：不响铃、不震动、不弹横幅
                setShowBadge(false)
            }
        )
    }

    /**
     * 运行中：更新（或首次弹出）进度通知。
     *
     * @param sessionTitle 会话名，卡片首行展示；为空则退回「对话正在运行」。
     * @param steps 任务步骤。非空时「第 x/y」与进度条分母都按步骤算——一次 plan 常有 8~15 步而轮次
     *   上限往往设成 20+，用轮次当分母会让进度条长期停在一小截，看起来像卡住了。为空时完整退回
     *   原来的轮次口径（含「不限轮」的 indeterminate）。
     * @param status 任务状态。只进节流 key，不进文案：状态从 RUNNING 转 FAILED 时用户该立刻看到
     *   一次刷新，不能因为「步骤序号没动」被当成无变化吞掉。
     */
    /**
     * 供 [ChatKeepAliveService] 启动时立即挂载 `startForeground` 的轻量兜底通知，
     * 复用同一个 [CHANNEL_ID] 与 [NOTIFICATION_ID]，随后由 [show] 原地刷新为进度卡片。
     */
    internal fun buildBootstrapNotification(context: Context): Notification {
        ensureChannel(context)
        val title = context.getString(R.string.chat_run_notif_no_title)
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_tolvik)
            .setContentTitle(title)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    fun show(
        context: Context,
        sessionId: Long,
        round: Int,
        maxRounds: Int,
        toolName: String?,
        sessionTitle: String? = null,
        steps: List<TaskStep> = emptyList(),
        status: String? = null
    ) {
        ChatKeepAliveService.renewWakeLock()
        if (!canNotify(context)) return

        // 状态先落地：这次即使被节流吞掉，轮次/工具计数也不该丢，下次真正发通知时要读最新值
        rememberStart(sessionId)
        if (round > 0) lastRound = round
        countToolCall(toolName)

        val request = ShowRequest(
            context = context.applicationContext ?: context,
            sessionId = sessionId,
            round = round,
            maxRounds = maxRounds,
            toolName = toolName,
            sessionTitle = sessionTitle,
            steps = steps,
            key = showKey(round, steps, status, toolName)
        )

        // 与上次放行完全相同：连待发一起清掉，别让延迟回调把一条等价通知补发出来
        if (throttle.lastAllowedKey == request.key) {
            cancelPending()
            return
        }

        val now = SystemClock.elapsedRealtime()
        if (!throttle.allow(request.key, now)) {
            // 变了但离上次放行太近：记下最新参数，等窗口结束再发（新调用整体覆盖旧待发）
            pendingShow = request
            mainHandler.removeCallbacks(pendingPost)
            mainHandler.postDelayed(pendingPost, pendingDelay(now))
            return
        }

        cancelPending()
        renderAndPost(request)
    }

    /**
     * 真正渲染并投递。抽出来是为了让节流的延迟回调复用同一套渲染，不必复制一份。
     *
     * 入参是 [ShowRequest] 而非散参数：补发时一次拿到「最新一次调用」的完整快照，
     * 不会出现分子来自新调用、会话名却还留在旧调用的混搭。
     */
    private fun renderAndPost(request: ShowRequest) {
        val context = request.context
        ensureChannel(context)

        val kind = roundLabelKind(request.round, request.maxRounds)
        val steps = request.steps
        val roundLabel = when {
            steps.isNotEmpty() -> context.getString(
                R.string.taskprogress_title,
                TaskProgress.currentOrdinal(steps),
                steps.size
            )
            kind == RoundLabelKind.NONE -> ""
            kind == RoundLabelKind.UNBOUNDED ->
                context.getString(R.string.chat_run_notif_round_open, request.round)
            else -> context.getString(R.string.chat_run_notif_round, request.round, request.maxRounds)
        }

        // 分母口径：步骤优先；没有步骤时完全退回原来的轮次口径（含 indeterminate）
        val progress = when {
            steps.isNotEmpty() -> ProgressSpec(
                steps.size,
                TaskProgress.currentOrdinal(steps).coerceIn(0, steps.size)
            )
            kind == RoundLabelKind.BOUNDED ->
                ProgressSpec(request.maxRounds, request.round.coerceIn(0, request.maxRounds))
            else -> ProgressSpec(0, 0, indeterminate = true)
        }

        val title = trimToWidth(request.sessionTitle, SESSION_TITLE_MAX)
            ?: context.getString(R.string.chat_run_notif_no_title)
        val body = formatProgressBody(roundLabel, request.toolName)
        val meta = context.getString(
            R.string.chat_run_notif_meta,
            context.getString(R.string.chat_run_notif_elapsed, formatElapsed(elapsedMillis())),
            toolCalls
        )
        val stopIntent = stopPendingIntent(context, request.sessionId)

        val notification = runCatching {
            buildCardNotification(
                context, request.sessionId, title, roundLabel, body, meta, progress, stopIntent
            )
        }.recoverCatching {
            buildStandardNotification(context, request.sessionId, title, body, meta, progress, stopIntent)
        }.getOrElse {
            buildMinimalNotification(context, request.sessionId, title, body, stopIntent)
        }

        post(context, notification)
    }

    /**
     * 节流 key：内容等价即同一 key。
     *
     * 步骤 key 以数字开头（`2/3|running`），轮次 key 以 `round:` 开头，两者永远不会撞；
     * 这样「步骤忽然清空退回轮次」不会被误判成「没变化」而漏掉一次刷新。
     */
    internal fun showKey(round: Int, steps: List<TaskStep>, status: String?, toolName: String? = null): String {
        val tool = toolName?.trim().orEmpty()
        val toolSuffix = if (tool.isEmpty()) "" else "|$tool"
        return if (steps.isEmpty()) {
            "round:$round|${status.orEmpty()}$toolSuffix"
        } else {
            "${TaskProgress.currentOrdinal(steps)}/${steps.size}|${status.orEmpty()}$toolSuffix"
        }
    }

    /** 距节流窗口结束还剩多久（≥0，主线程排队导致过期时按 0 处理）。 */
    private fun pendingDelay(now: Long): Long =
        (throttle.lastAllowedAt + THROTTLE_INTERVAL_MS - now).coerceAtLeast(0L)

    /** 撤掉待发回调：取消/丢弃之后再补发一条「运行中」，会盖掉刚发的结束摘要。 */
    private fun cancelPending() {
        pendingShow = null
        mainHandler.removeCallbacks(pendingPost)
    }

    /**
     * 运行结束（完成 / 出错 / 用户停止）：把常驻卡片换成一条非常驻的结束摘要。
     *
     * 三条结束路径都只调用 [cancel]，这里靠内部状态区分「真的是运行结束」还是「没在跑时被顺手调用」：
     * 只有记过起点且报道过轮次，才补发摘要；否则单纯撤销通知。
     * 结束摘要可以划掉（`setAutoCancel`），并回到产生它的会话。
     *
     * @param reason 失败原因：非 null 且非空白时用「已中断」专用文案（标题 + 原因摘要），
     * 为 null 时保持原来的「已结束」摘要，行为一字不变。原因会去空白并截断到
     * [ERROR_SUMMARY_MAX]（与本文件其他截断口径一致，超长补省略号）。
     * @param steps 结束时的步骤表。非空才画进度条：完成时 [TaskProgress.currentOrdinal] 已等于
     * 总数（打满），失败/中断停在断点步，用户一眼看出「断在哪一步」。为空时摘要与本改动前一致，
     * 老调用点（不带 steps）不受任何影响。
     */
    fun cancel(context: Context, reason: String? = null, steps: List<TaskStep> = emptyList()) {
        // 运行结束：先停前台保活服务并摘掉停止回调，再发结束摘要通知，
        // 避免异步 STOP_FOREGROUND_REMOVE 误删刚发出的结束摘要。
        ChatKeepAliveService.stop(context)
        RunBridge.unregister()
        // 待发的「运行中」必须先撤，否则 300ms 后补发一条常驻通知，盖掉下面这条结束摘要
        cancelPending()
        val start = startedAt
        val rounds = lastRound
        val sessionId = startedSessionId
        reset()

        if (start == 0L || rounds <= 0 || sessionId == null) {
            removeNotification(context)
            return
        }
        if (!canNotify(context)) return

        val elapsed = formatElapsed(System.currentTimeMillis() - start)
        // 失败态摘要：纯空白等同「没给原因」，仍走正常结束文案
        val failure = trimToWidth(reason, ERROR_SUMMARY_MAX)
        val title = context.getString(
            if (failure == null) R.string.chat_run_notif_end_title else R.string.chat_run_notif_fail_title
        )
        val body = if (failure == null) {
            context.getString(R.string.chat_run_notif_end_body, rounds, elapsed)
        } else {
            context.getString(R.string.chat_run_notif_fail_body, rounds, elapsed, failure)
        }
        val notification = runCatching {
            standardBuilder(context, sessionId).apply {
                setOngoing(false)
                setAutoCancel(true)
                setContentTitle(title)
                setContentText(body)
                setStyle(NotificationCompat.BigTextStyle().bigText(body))
                if (steps.isNotEmpty()) {
                    setProgress(steps.size, TaskProgress.currentOrdinal(steps).coerceIn(0, steps.size), false)
                }
            }.build()
        }.getOrNull()

        if (notification != null) post(context, notification) else removeNotification(context)
    }

    /** 立即撤销通知并清空运行状态（切换会话等「不产生结束摘要」的场景用）。 */
    fun drop(context: Context) {
        ChatKeepAliveService.stop(context)
        cancelPending()
        reset()
        removeNotification(context)
    }

    // ---------------------------------------------------------------- 三层降级

    /** 第一层：卡片。`RemoteViews` 构造/布局解析异常会抛出，由 [show] 的 recoverCatching 接住。 */
    private fun buildCardNotification(
        context: Context,
        sessionId: Long,
        title: String,
        roundLabel: String,
        body: String,
        meta: String,
        progress: ProgressSpec,
        stopIntent: PendingIntent
    ): Notification {
        val fold = RemoteViews(context.packageName, R.layout.notification_chat_progress)
        val big = RemoteViews(context.packageName, R.layout.notification_chat_progress_big)
        val accent = ContextCompat.getColor(context, R.color.notif_accent)

        listOf(fold, big).forEach { card ->
            card.setTextViewText(R.id.nc_title, title)
            card.setTextViewText(R.id.nc_round, roundLabel.ifEmpty { context.getString(R.string.chat_run_notif_no_title) })
            // 工具名：没有就整行隐藏，不留空行占位
            val tool = trimToWidth(body.removePrefix(roundLabel).trim().removePrefix("·").trim(), TOOL_NAME_MAX)
            if (tool.isNullOrEmpty()) {
                card.setViewVisibility(R.id.nc_tool, View.GONE)
            } else {
                card.setViewVisibility(R.id.nc_tool, View.VISIBLE)
                card.setTextViewText(R.id.nc_tool, tool)
            }
            card.setTextViewText(R.id.nc_meta, meta)
            card.setOnClickPendingIntent(R.id.nc_stop, stopIntent)
            card.setContentDescription(R.id.nc_stop, context.getString(R.string.chat_run_notif_stop))
            card.setInt(R.id.nc_stop, "setColorFilter", accent)
            // 需求：有分母画实进度（步骤优先），无分母走 indeterminate；高度已在布局里压到 3dp
            card.setViewVisibility(R.id.nc_progress, View.VISIBLE)
            card.setProgressBar(R.id.nc_progress, progress.max, progress.current, progress.indeterminate)
        }

        return standardBuilder(context, sessionId).apply {
            setContentTitle(title)
            setContentText(body)
            setCustomContentView(fold)
            setCustomBigContentView(big)
            // 卡片模式下系统不再解析 Style，但保留 bigText 给无障碍朗读兜底
            setStyle(NotificationCompat.BigTextStyle().bigText("$body\n$meta"))
        }.build()
    }

    /** 第二层：标准通知 + 大文本 + `addAction`。 */
    private fun buildStandardNotification(
        context: Context,
        sessionId: Long,
        title: String,
        body: String,
        meta: String,
        progress: ProgressSpec,
        stopIntent: PendingIntent
    ): Notification {
        val builder = standardBuilder(context, sessionId).apply {
            setContentTitle(title)
            setContentText(body)
            setStyle(NotificationCompat.BigTextStyle().bigText("$body\n$meta"))
            addAction(0, context.getString(R.string.chat_run_notif_stop), stopIntent)
        }
        if (!progress.indeterminate) {
            builder.setProgress(progress.max, progress.current, false)
        }
        return builder.build()
    }

    /** 第三层：最小通知。只保证「能看能点能停」。 */
    private fun buildMinimalNotification(
        context: Context,
        sessionId: Long,
        title: String,
        body: String,
        stopIntent: PendingIntent
    ): Notification = runCatching {
        standardBuilder(context, sessionId).apply {
            setContentTitle(title)
            setContentText(body)
            addAction(0, context.getString(R.string.chat_run_notif_stop), stopIntent)
        }.build()
    }.getOrElse {
        NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_tolvik)
            .setContentTitle(title)
            .setContentIntent(openChatIntent(context, sessionId))
            .build()
    }

    /** 三层共用的基础 builder：常驻、静默、计时器、点击跳会话、品牌小图标。 */
    private fun standardBuilder(context: Context, sessionId: Long): NotificationCompat.Builder =
        NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_tolvik)
            .setContentIntent(openChatIntent(context, sessionId))
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setShowWhen(true)
            // 已运行多久：系统自绘的计时器，跨轮不归零、不占卡片行
            .setUsesChronometer(true)
            .setWhen(startedAt.takeIf { it != 0L } ?: System.currentTimeMillis())

    private fun post(context: Context, notification: Notification) {
        runCatching {
            NotificationManagerCompat.from(context)
                .notify(NotificationIdSpace.CHAT_TAG, NOTIFICATION_ID, notification)
        }
    }

    private fun removeNotification(context: Context) {
        runCatching { NotificationManagerCompat.from(context).cancel(NotificationIdSpace.CHAT_TAG, NOTIFICATION_ID) }
    }

    // ---------------------------------------------------------------- 状态与纯函数

    /** 同一会话复用起点，换会话才重置——不复用的话计时器每轮归零。 */
    private fun rememberStart(sessionId: Long) {
        if (startedAt != 0L && startedSessionId == sessionId) return
        startedAt = System.currentTimeMillis()
        startedSessionId = sessionId
        lastRound = 0
        toolCalls = 0
        lastToolName = null
    }

    /** 工具调用计数：工具名变化才算新的一次，避免同一工具的多轮刷新重复计数。 */
    private fun countToolCall(toolName: String?) {
        val name = toolName?.trim().orEmpty()
        if (name.isEmpty()) return
        if (name == lastToolName) return
        lastToolName = name
        toolCalls += 1
    }

    private fun reset() {
        // 待发回调必须先撤：留着它 300ms 后会对着已经清空的状态补发一条常驻通知
        cancelPending()
        throttle.reset()
        startedAt = 0L
        startedSessionId = null
        lastRound = 0
        toolCalls = 0
        lastToolName = null
    }

    private fun elapsedMillis(): Long =
        startedAt.takeIf { it != 0L }?.let { System.currentTimeMillis() - it } ?: 0L

    /** `1:23` / `1:02:03`（纯函数，可单测）。 */
    internal fun formatElapsed(millis: Long): String {
        val totalSeconds = (millis.coerceAtLeast(0L)) / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            String.format(java.util.Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(java.util.Locale.ROOT, "%d:%02d", minutes, seconds)
        }
    }

    /** 点通知回到产生它的那个会话。 */
    private fun openChatIntent(context: Context, sessionId: Long): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            action = MainActivity.ACTION_OPEN_SESSION
            putExtra(MainActivity.EXTRA_SESSION_ID, sessionId)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context,
            NotificationIdSpace.CHAT_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    /** 「停止」按钮的广播 PendingIntent；requestCode 与点击跳转错开，避免互相顶掉。 */
    private fun stopPendingIntent(context: Context, sessionId: Long): PendingIntent {
        val intent = Intent(context, ChatRunActionReceiver::class.java).apply {
            action = ChatRunActionReceiver.ACTION_STOP_RUN
            putExtra(ChatRunActionReceiver.EXTRA_SESSION_ID, sessionId)
        }
        return PendingIntent.getBroadcast(
            context,
            NotificationIdSpace.CHAT_REQUEST_CODE + 1,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun canNotify(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    /**
     * 通知正文拼装（纯函数，可单测）：有工具在跑时形如「第 2/8 轮 · read_file」，没有则只有轮次。
     * 两段都可能为空，此时只留非空那段，不留悬空的「 · 」。
     */
    internal fun formatProgressBody(roundLabel: String, toolName: String?): String {
        val label = trimToWidth(roundLabel, Int.MAX_VALUE).orEmpty()
        val shown = trimToWidth(toolName, TOOL_NAME_MAX).orEmpty()
        return when {
            label.isEmpty() -> shown
            shown.isEmpty() -> label
            else -> "$label · $shown"
        }
    }

    /** 去空白 + 超长截断加省略号；空串/纯空白返回 null，便于 `?:` 省略整段。 */
    private fun trimToWidth(text: String?, max: Int): String? {
        val trimmed = text?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return if (trimmed.length > max) trimmed.take(max) + "…" else trimmed
    }

    // ---------------------------------------------------------------- 节流（纯逻辑，可单测）

    /**
     * 最小间隔节流：同 key 连发直接吞掉，不同 key 也要等够 [minIntervalMs]。
     *
     * 为什么不是「简单限频」：进度通知的内容只由 key 决定，key 没变时重发是一条像素级
     * 相同的通知——纯浪费；key 变了却仍要等窗口，是因为调用方可能在几十毫秒内连推多步
     * （plan 批量回写），中间态用户来不及看，只发最后一帧就够。
     *
     * 时间由调用方传入（`SystemClock.elapsedRealtime()`），本类不读时钟，才能纯 JVM 单测。
     */
    internal class ProgressThrottle(private val minIntervalMs: Long = 300L) {

        /** 上次放行的 key；null 表示还没放过。 */
        var lastAllowedKey: String? = null
            private set

        /** 上次放行的时间戳（与调用方同一个时钟）。 */
        var lastAllowedAt: Long = 0L
            private set

        /**
         * @return true 表示这次该发；false 表示应跳过（同 key）或需延后（窗口未满）。
         * 被拒绝时**不**更新 last：否则连发的中间态会把窗口一直往后推，最后一条反而更晚才出。
         */
        fun allow(key: String, now: Long): Boolean {
            if (key == lastAllowedKey) return false
            if (lastAllowedKey != null && now - lastAllowedAt < minIntervalMs) return false
            lastAllowedKey = key
            lastAllowedAt = now
            return true
        }

        fun reset() {
            lastAllowedKey = null
            lastAllowedAt = 0L
        }
    }

    /** 一次 show 的完整参数快照：延迟补发时整份替换，避免新旧调用字段混搭。 */
    private data class ShowRequest(
        val context: Context,
        val sessionId: Long,
        val round: Int,
        val maxRounds: Int,
        val toolName: String?,
        val sessionTitle: String?,
        val steps: List<TaskStep>,
        val key: String
    )

    /** 进度条三要素：分母、分子、是否 indeterminate。三层渲染共用，免得各算一遍算出不同口径。 */
    private data class ProgressSpec(val max: Int, val current: Int, val indeterminate: Boolean = false)
}