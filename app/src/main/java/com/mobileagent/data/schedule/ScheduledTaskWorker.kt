package com.mobileagent.data.schedule

import com.mobileagent.data.prefs.*
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.mobileagent.ServiceLocator
import com.mobileagent.R
import com.mobileagent.model.DEFAULT_PERSONA_ID
import com.mobileagent.model.STATUS_ERROR
import com.mobileagent.model.ScheduledTaskEntity
import com.mobileagent.model.TASK_TYPE_SHELL
import com.mobileagent.model.effectiveSettings
import com.mobileagent.util.AppLog
import com.mobileagent.util.TaskSkillPrompt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** 执行一条定时任务：shell 命令或 AI 提示词，并回写结果、发通知。 */
class ScheduledTaskWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val id = inputData.getLong(TaskScheduler.KEY_TASK_ID, -1L)
        if (id <= 0) return Result.failure()
        val taskMutex = acquireMutex(id)
        return try {
            taskMutex.withLock { doWorkLocked(id) }
        } finally {
            releaseMutex(id)
        }
    }

    private suspend fun doWorkLocked(id: Long): Result {
        val locator = ServiceLocator.from(applicationContext)
        val task = locator.scheduledTaskRepository.get(id) ?: return Result.success()
        if (!task.enabled) return Result.success()

        // AI 任务：升级为前台服务，绕开 WorkManager 普通 Worker 约 10 分钟的执行上限（1.23.42）。
        // shell 任务本身有 120s 超时，不需要前台服务，也就不会多出一条常驻通知。
        if (task.type != TASK_TYPE_SHELL) {
            runCatching {
                val notifId = FOREGROUND_NOTIFICATION_BASE + (task.id % 10_000).toInt()
                val notif = TaskNotifier.foregroundNotification(applicationContext, task)
                val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ForegroundInfo(notifId, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                } else {
                    ForegroundInfo(notifId, notif)
                }
                setForeground(info)
            }.onFailure {
                if (it is CancellationException) throw it
                // 前台服务被系统拒绝（配额/权限）时不能把任务一起拖死：退化为普通 Worker 继续跑。
                AppLog.error("task", "前台服务启动失败，退化为后台执行：${it.message ?: it::class.simpleName}")
            }
        }

        val outcome = runCatching { execute(locator, task) }
            .onFailure { if (it is CancellationException) throw it }
            .getOrElse {
                ExecutionOutcome(
                    false,
                    applicationContext.getString(
                        R.string.task_result_failed,
                        it.message ?: it::class.simpleName.orEmpty()
                    )
                )
            }

        locator.scheduledTaskRepository.markRun(
            id, System.currentTimeMillis(), outcome.text,
            ok = outcome.ok, attempt = runAttemptCount
        )

        // 失败自动重试（最多 2 次，退避由 WorkManager 控制）
        if (!outcome.ok && runAttemptCount < MAX_RETRIES) {
            AppLog.error(
                "task",
                applicationContext.getString(
                    R.string.task_retry_log,
                    task.title,
                    runAttemptCount + 1,
                    outcome.text
                )
            )
            return Result.retry()
        }

        TaskNotifier.notify(applicationContext, task, outcome.text)
        return Result.success()
    }

    private data class ExecutionOutcome(val ok: Boolean, val text: String)
    private suspend fun execute(locator: ServiceLocator, task: ScheduledTaskEntity): ExecutionOutcome =
        if (task.type == TASK_TYPE_SHELL) runShell(locator, task.payload) else runAi(locator, task)

    private suspend fun runShell(locator: ServiceLocator, command: String): ExecutionOutcome =
        withContext(Dispatchers.IO) {
            val dir = File(locator.workspaceProvider.internalWorkspace.rootPath()).apply { mkdirs() }
            val process = try {
                ProcessBuilder("/system/bin/sh", "-c", command)
                    .directory(dir)
                    .redirectErrorStream(true)
                    .start()
            } catch (e: Exception) {
                return@withContext ExecutionOutcome(
                    false,
                    applicationContext.getString(R.string.task_cmd_launch_failed, e.message.orEmpty())
                )
            }
            runCatching { process.outputStream.close() }

            val output = StringBuilder()
            val outputLock = Any()
            val reader = Thread {
                // 有界读取并持续排空 stdout/stderr，防止超大输出 OOM 或子进程写满管道阻塞。
                runCatching {
                    process.inputStream.bufferedReader().use { br ->
                        val buf = CharArray(2048)
                        var captured = 0
                        while (true) {
                            val n = br.read(buf)
                            if (n <= 0) break
                            val remaining = MAX_SHELL_CAPTURE_CHARS - captured
                            if (remaining > 0) {
                                val take = minOf(n, remaining)
                                synchronized(outputLock) { output.append(buf, 0, take) }
                                captured += take
                            }
                        }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }

            val finished = try {
                // waitFor 阻塞且不响应协程取消；Worker 被 cancel 时若不中断，
                // 命令会在后台跑满 120s 才结束
                runInterruptible(Dispatchers.IO) { process.waitFor(120, TimeUnit.SECONDS) }
            } catch (e: CancellationException) {
                runCatching { process.inputStream.close() }
                process.destroyForcibly()
                reader.interrupt()
                runCatching { reader.join(500) }
                throw e
            }
            if (!finished) {
                process.destroyForcibly()
            }
            runCatching { process.inputStream.close() }
            reader.join(1000)
            if (reader.isAlive) reader.interrupt()

            val rawOutput = synchronized(outputLock) { output.toString() }
            val text = taskOutputText(
                raw = if (finished) rawOutput else applicationContext.getString(R.string.task_timeout),
                empty = applicationContext.getString(R.string.task_no_output)
            )
            val exit = if (finished) runCatching { process.exitValue() }.getOrDefault(-1) else -1
            ExecutionOutcome(ok = finished && exit == 0, text = text)
        }

    private suspend fun runAi(locator: ServiceLocator, task: ScheduledTaskEntity): ExecutionOutcome {
        val base = locator.settingsStore.settings.first()
        if (!base.isConfigured) {
            return ExecutionOutcome(false, applicationContext.getString(R.string.task_not_configured))
        }

        val persona = task.personaId?.let { locator.personaRepository.get(it) }
        val settings = effectiveSettings(base, persona)
        val personaPrompt = persona?.systemPrompt?.takeIf { it.isNotBlank() } ?: settings.systemPrompt
        // 与主对话同一条检索路径：定时任务的提示词就是本轮查询，避免全量注入把无关记忆带上
        val memories = locator.memoryRepository.select(
            locator.memoryRepository.enabledFor(persona),
            task.payload,
            locator.settingsStore.memoryRecallConfig()
        ).map { it.content }

        // 引用 Skill 时把它的正文作为提示词前缀（找不到/已禁用则原样下发）
        val prompt = TaskSkillPrompt.build(
            payload = task.payload,
            skillId = task.skillId,
            skills = locator.extensionRepository.enabledSkills()
        )

        // 会话落在任务归属助手的桶里：任务用该助手的提示词跑，历史会话却不进它的抽屉，
        // 用户切到那个助手就看不到这次执行记录。未绑定助手（personaId=null）落默认桶。
        val sessionId = locator.chatRepository.createSession(
            applicationContext.getString(R.string.task_session_title, task.title),
            task.personaId ?: DEFAULT_PERSONA_ID
        )
        // 冻结定时任务运行期工作区：助手绑定了专属工作区时优先解析该工作区，否则捕获当前工作区快照，
        // 避免任务后台执行期间用户在前台切换工作区导致串目录。
        val taskWorkspace = persona?.workspaceUri?.let { binding ->
            withContext(Dispatchers.IO) { locator.workspaceProvider.workspaceForBinding(binding) }
        } ?: locator.workspaceProvider.current()
        locator.runAgent(
            sessionId, prompt, settings, personaPrompt, emptyList(), memories,
            // 后台没有人能点确认：需要确认的调用直接拒绝，否则 decision.await() 会一直挂起
            autoDenyConfirmation = true,
            personaId = task.personaId,
            workspace = taskWorkspace
        ).collect { }

        val content = locator.chatRepository.lastAssistantContent(sessionId)
        // 按结构化状态判断成败：之前用小写文案前缀「请求失败」，切到英文后失败会被当成成功
        val failed = !isTaskResultOk(locator.chatRepository.lastAssistantStatus(sessionId))
        return ExecutionOutcome(
            ok = !failed,
            text = content?.take(400) ?: applicationContext.getString(R.string.task_done)
        )
    }

    internal class RefCountedMutex(val mutex: Mutex = Mutex(), var refs: Int = 0)

    internal companion object {
        val taskMutexes = ConcurrentHashMap<Long, RefCountedMutex>()

        fun acquireMutex(id: Long): Mutex =
            taskMutexes.compute(id) { _, existing ->
                (existing ?: RefCountedMutex()).also { it.refs++ }
            }!!.mutex

        fun releaseMutex(id: Long) {
            taskMutexes.computeIfPresent(id) { _, entry ->
                entry.refs--
                if (entry.refs <= 0) null else entry
            }
        }

        fun removeMutex(id: Long) {
            taskMutexes.computeIfPresent(id) { _, entry ->
                if (entry.refs <= 0 && !entry.mutex.isLocked) null else entry
            }
        }
        const val MAX_RETRIES = 2

        /** 前台服务通知 id 的偏移：与结果通知（task.id）分开，避免同一 id 互相顶掉。 */
        const val FOREGROUND_NOTIFICATION_BASE = 0x5F000
        private const val MAX_SHELL_CAPTURE_CHARS = 8_192
    }
}

/**
 * 定时任务结果成败判定（纯函数，便于单测）。
 *
 * 历史坑：这里原本靠 `text.lowercase().startsWith("请求失败")` 判断，切到英文界面后
 * 失败文案变成 "Request failed…"，前缀对不上，失败就被记成成功、也不再自动重试。
 * 所以只认结构化状态 [STATUS_ERROR]。
 */
internal fun isTaskResultOk(status: String?): Boolean = status != STATUS_ERROR

/**
 * 命令输出的收敛规则（纯函数，便于单测）：去首尾空白 → 空则用 [empty] → 截断到 400 字。
 * 超时/启动失败时由调用方传入对应文案，走同一条收敛路径。
 */
internal fun taskOutputText(raw: String, empty: String, limit: Int = 400): String =
    raw.trim().ifBlank { empty }.take(limit)

