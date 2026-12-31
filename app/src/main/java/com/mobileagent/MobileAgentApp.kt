package com.mobileagent

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import android.app.Application
import android.content.Context
import android.os.Environment
import com.mobileagent.data.prefs.LanguageStore
import com.mobileagent.data.schedule.TaskNotifier
import com.mobileagent.data.stats.TokenStatsRetention
import com.mobileagent.util.AppLog
import com.mobileagent.util.redact
import com.mobileagent.util.runCatchingCancellable
import com.mobileagent.net.ModelCapabilitiesCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MobileAgentApp : Application() {

    /** 启动期后台维护：不阻塞主线程，也不与用户操作竞争。 */
    private val maintenance = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 应用已选语言：让 Application/Activity/Worker/通知里的 getString 都按语言解析。 */
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(LanguageStore.wrap(base))
    }

    override fun onCreate() {
        super.onCreate()
        AppLog.init(this)
        ModelCapabilitiesCache.attach(this)
        installCrashLogger()
        TaskNotifier.ensureChannel(this)
        // 统计明细保留策略（1.23.42）：180 天前的行归档后删除，汇总不丢。
        // 失败只在日志里留痕，绝不影响启动。
        maintenance.launch {
            val locator = ServiceLocator.from(this@MobileAgentApp)
            runCatchingCancellable { TokenStatsRetention.prune(locator.tokenStatDao, locator.tokenStatArchiveDao, transactionRunner = locator.transactionRunner) }
            // 日志保留：按级别保留期 + 总预算清理；崩溃历史每个目录只留最近 CRASH_HISTORY_KEEP 份
            AppLog.prune()
            val crashDirs = listOfNotNull(File(filesDir, "workspace"), getExternalFilesDir(null), publicDownloadsDir())
            crashDirs.forEach { runCatching { pruneCrashHistory(it) } }
        }
    }

    /** 把未捕获异常的堆栈写到多个可获取位置，便于排查：
     *  1) 应用工作区 files/workspace/crash.txt（应用内可见）
     *  2) 应用外部目录 Android/data/<pkg>/files/crash.txt
     *  3) /sdcard/Download/crash-mobileagent.txt（已授存储权限时）
     *
     *  写盘前统一过 [crashReportText] 的脱敏：异常 message 常带请求 URL、鉴权头片段或
     *  用户输入，三处目标任意一处留明文都等于把凭据摊在共享存储里（WP-1.4）。 */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            // 崩溃现场必须同步落盘：进程随即终止，走异步队列会丢掉最后一条记录。
            AppLog.errorBlocking("crash", "未捕获异常于线程 ${thread.name}", error)
            val text = crashReportText(thread.name, error)
            val targets = listOfNotNull(
                File(filesDir, "workspace").apply { mkdirs() },
                getExternalFilesDir(null)
            )
            val stamp = crashHistoryStamp()
            targets.forEach { dir ->
                runCatching {
                    if (dir.exists() && dir.canWrite()) {
                        File(dir, crashLogFileName(dir.absolutePath)).writeText(text)
                        // 另存一份带时间戳的历史（每目录留最近 CRASH_HISTORY_KEEP 份），
                        // 老版本只覆盖写 crash.txt，多次崩溃只剩最后一次
                        File(dir, crashHistoryName(stamp)).writeText(text)
                    }
                }
            }
            previous?.uncaughtException(thread, error)
        }
    }
}

/**
 * 崩溃报告正文：时间、线程名与堆栈，**整体过脱敏**后才允许落盘。
 *
 * 抽成顶层函数是为了让「三处目标写的是同一份已脱敏文本」可被 JVM 单测直接断言，
 * 不必启动 Application。脱敏规则集中在 [redact]，这里不重复实现。
 */
internal fun crashReportText(threadName: String, error: Throwable): String = redact(
    buildString {
        append("time=").append(Date()).append('\n')
        append("thread=").append(threadName).append("\n\n")
        append(error.stackTraceToString())
    }
)

/**
 * 崩溃日志文件名。
 * 共享存储（/sdcard）可能与其它应用/其它安装包同目录，`crash.txt` 太通用容易串台或被覆盖；
 * 内部目录只有本应用可见，沿用旧名以保证已有排查习惯与文档里的路径仍然对得上。
 */
@Suppress("DEPRECATION")
private fun publicDownloadsDir(): File? =
    runCatching { Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS) }.getOrNull()

internal fun crashLogFileName(dirPath: String): String {
    val normalized = dirPath.trimEnd('/')
    return if (normalized == "/sdcard/Download" || normalized.endsWith("/Download")) {
        "crash-mobileagent.txt"
    } else {
        "crash.txt"
    }
}

/** 每个目录保留的崩溃历史份数（`crash-<时间戳>.txt`）。 */
internal const val CRASH_HISTORY_KEEP = 5

/** 崩溃历史文件名：`crash-<yyyy-MM-dd-HH-mm-ss>.txt`（与 `crash.txt` 并列，互不覆盖）。 */
internal fun crashHistoryName(stamp: String): String = "crash-$stamp.txt"

private val CRASH_STAMP_FMT: java.time.format.DateTimeFormatter =
    java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd-HH-mm-ss", Locale.US)

private val CRASH_HISTORY_PATTERN = Regex("""^crash-\d{4}-\d{2}-\d{2}-\d{2}-\d{2}-\d{2}\.txt$""")

internal fun crashHistoryStamp(now: Date = Date()): String =
    now.toInstant().atZone(java.time.ZoneId.systemDefault()).format(CRASH_STAMP_FMT)

/**
 * 清理 [dir] 下多余的崩溃历史，只留最近 [keep] 份（文件名即时间，倒序）。
 * 只认 `crash-<yyyy-MM-dd-HH-mm-ss>.txt` 形态，不碰 `crash.txt` / `crash-mobileagent.txt`。
 */
internal fun pruneCrashHistory(dir: File, keep: Int = CRASH_HISTORY_KEEP): Int {
    if (!dir.isDirectory) return 0
    val pattern = CRASH_HISTORY_PATTERN
    val history = dir.listFiles()
        ?.filter { pattern.matches(it.name) }
        ?.sortedByDescending { it.name }
        ?: return 0
    var deleted = 0
    history.drop(keep).forEach { if (runCatching { it.delete() }.getOrDefault(false)) deleted++ }
    return deleted
}
