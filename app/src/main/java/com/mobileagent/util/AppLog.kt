package com.mobileagent.util

import android.content.Context
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 轻量错误日志：按「级别 / 模块 / 日期」分文件、封顶裁剪、统一脱敏。
 * 供「设置 → 关于 → 错误日志」逐条查看，方便出问题时定位。
 *
 * 目录布局（详见 [LogPaths]）：`logs/<error|warn|info|trace>/<module>-<yyyy-MM-dd>.log`。
 * 旧版单文件 `logs/app.log` 在 [init] 时迁到 `error/system-legacy-<today>.log`，不丢历史。
 *
 * 写盘策略（性能修复，保持不变）：调用线程一律不碰磁盘。
 * - [info] / [error] / [trace]：入队即返回，由单线程按 FIFO 顺序落盘；
 * - [errorBlocking]：崩溃现场专用，同步直写（仅 UncaughtExceptionHandler 使用）；
 * - [read] / [entries] / [clear] / [deleteEntry]：先排空队列，语义与改造前一致
 *   （读到的一定是最新内容）。
 *
 * 单线程 FIFO 取代原来的「多线程争用一把锁」：既保证写入顺序，
 * 也保证同一时刻只有一个写者，调用线程不必等锁。
 *
 * 为什么 error 也不再等待落盘：调用点大量位于主线程（viewModelScope /
 * AgentRunner 的 Flow 收集 / WebView 回调），断网重试时单条消息最多连打 4 条 error。
 * 只要在主线程等 IO，无论超时设 1s 还是 100ms 都是阻塞；唯一真正「等不起」的
 * 只有崩溃处理器，由 [errorBlocking] 单独兜住。
 */
object AppLog {

    /** 读取/清空/删除等待写队列排空的上限：磁盘异常时也不能把查看日志的界面拖死。 */
    private const val FLUSH_TIMEOUT_MS = 1000L

    /**
     * gzip 归档开关：默认关（见 docs/design/ERROR-LOG-SPLIT.md §4.5）。
     *
     * 为 true 时 [prune] 在清理前先把超过 [LogPaths.ARCHIVE_AFTER_HOURS] 小时的 `.log`
     * 压成 `.log.gz`；读侧按后缀自动解压，`.gz` 文件不支持单条删除（返回 false）。
     */
    @Volatile
    var gzipArchiveEnabled: Boolean = false

    private val lock = Any()
    private var root: File? = null

    private const val MAX_QUEUED_LOGS = 2048

    /** 普通日志追加任务标记：队列满时仅淘汰最旧的普通追加任务，绝不丢弃 flush/clear/deleteEntry/prune 控制任务。 */
    private class LogAppendTask(private val block: () -> Unit) : Runnable {
        override fun run() = block()
    }

    private val writer = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(MAX_QUEUED_LOGS),
        { runnable -> Thread(runnable, "applog-writer").apply { isDaemon = true } }
    ) { rejected, executor ->
        if (executor.isShutdown) return@ThreadPoolExecutor
        val q = executor.queue
        if (rejected is LogAppendTask) {
            synchronized(q) {
                val evicted = q.firstOrNull { it is LogAppendTask }
                if (evicted != null && q.remove(evicted)) {
                    q.offer(rejected)
                }
            }
        } else {
            val enqueued = synchronized(q) {
                val evicted = q.firstOrNull { it is LogAppendTask }
                evicted != null && q.remove(evicted) && q.offer(rejected)
            }
            if (enqueued) return@ThreadPoolExecutor
            // 极端情况下队列全被控制任务占满：在调用线程兜底执行，避免 latch 永久阻塞或 clear 静默丢失。
            rejected.run()
        }
    }

    fun init(context: Context) {
        synchronized(lock) {
            if (root != null) return
            root = runCatching {
                val dir = File(context.filesDir, LogPaths.LOGS_SUBDIR).apply { mkdirs() }
                // 旧版单文件 app.log → error/system-legacy-<today>.log；迁移失败不影响新写入
                runCatching { LogPaths.migrateLegacy(dir, LocalDate.now()) }
                dir
            }.getOrNull()
        }
    }

    /** 单测入口：直接注入日志根目录，不经过 Context（不改变线上调用点）。 */
    internal fun setRootForTest(dir: File) {
        synchronized(lock) { root = dir.apply { mkdirs() } }
    }

    fun error(tag: String, message: String, throwable: Throwable? = null) {
        // 堆栈字符串化原本在调用线程做，一并挪进写线程（长堆栈也要几百微秒）
        enqueue(LogLevel.ERROR, tag) {
            if (throwable == null) message else message + "\n" + throwable.stackTraceToString()
        }
    }

    /** 告警：插件降级/退避等「已自愈但需留痕」的事件，独立目录、保留期介于 ERROR 与 INFO 之间。 */
    fun warn(tag: String, message: String) = enqueue(LogLevel.WARN, tag) { message }

    fun info(tag: String, message: String) = enqueue(LogLevel.INFO, tag) { message }

    /** 请求快照走独立级别（`trace/`，保留 1 天），不挤占错误日志的窗口。 */
    fun trace(tag: String, message: String) = enqueue(LogLevel.TRACE, tag) { message }

    /**
     * 崩溃现场专用：同步直写，不经写队列。
     *
     * 只给 [com.mobileagent.MobileAgentApp] 的 UncaughtExceptionHandler 调用——
     * 进程随即终止，异步入队必然丢失最后一条现场。普通业务错误一律用 [error]。
     *
     * 崩溃时不做 [trimToCapFile]：进程马上就没了，多一次整段读写只是平白拖长卡死时间；
     * 超出的部分由下次启动后的第一条日志负责裁剪。
     */
    fun errorBlocking(tag: String, message: String, throwable: Throwable? = null) {
        val dir = root ?: return
        runCatching {
            val detail =
                if (throwable == null) message else message + "\n" + throwable.stackTraceToString()
            val line = "${timestamp()} [${LogLevel.ERROR.name}] $tag: ${redact(detail)}\n"
            val target = LogPaths.file(dir, LogLevel.ERROR, LogModule.of(tag), LocalDate.now())
            synchronized(lock) { target.appendText(line) }
        }
    }

    /**
     * 读取「今天的 ERROR + WARN + INFO」尾部（最多 [maxBytes] 字符，按行截断）。
     *
     * 顶栏「复制全部 / 分享全部」仍用整份文本；先排空队列，避免读到落后于内存的旧内容。
     */
    fun read(maxBytes: Int = LogPaths.KEEP_FILE_BYTES): String {
        flush()
        val dir = root ?: return ""
        return runCatching {
            synchronized(lock) {
                val today = LocalDate.now().toString()
                val metas = (LogPaths.files(dir, LogLevel.ERROR) + LogPaths.files(dir, LogLevel.WARN) +
                    LogPaths.files(dir, LogLevel.INFO))
                    .filter { it.date == today }
                    .sortedWith(compareBy<LogFileMeta> { it.level.ordinal }.thenBy { it.file.name })
                val text = readTailFromMetas(metas, maxBytes)
                tailFromLineBoundary(text, maxBytes)
            }
        }.getOrDefault("")
    }

    /** 总清空：删掉 error/、info/、trace/ 下全部日志文件（含迁移来的 legacy 文件）。 */
    fun clear() {
        runCatching {
            // 清空也走写线程：与在途写入保持先后顺序，不会被随后一条日志写回来
            writer.execute {
                synchronized(lock) {
                    val dir = root ?: return@synchronized
                    LogLevel.entries.forEach { level ->
                        File(dir, level.dir).listFiles()?.forEach { runCatching { it.delete() } }
                    }
                    File(dir, LogPaths.LEGACY_FILE).let { if (it.isFile) it.delete() }
                }
            }
            flush()
        }
    }

    /**
     * 解析日志为逐条卡片用的条目（新 → 旧）。
     *
     * @param limit 最多返回多少条（默认 300）
     * @param level null = ERROR + WARN + INFO 合并按时间倒序（**不含 trace**，请求快照噪声音量太大）；
     *              指定级别则只读该级别目录。
     */
    fun entries(limit: Int = 300, level: LogLevel? = null): List<LogEntry> {
        flush()
        val dir = root ?: return emptyList()
        return runCatching {
            synchronized(lock) {
                val levels = if (level == null) listOf(LogLevel.ERROR, LogLevel.WARN, LogLevel.INFO) else listOf(level)
                levels.flatMap { lv -> parseLevelLocked(dir, lv) }
                    .sortedWith(
                        compareByDescending<LogEntry> { it.date }
                            .thenByDescending { it.time }
                            .thenByDescending { it.file.name }
                            .thenByDescending { it.start }
                    )
                    .take(limit)
            }
        }.getOrDefault(emptyList())
    }

    /**
     * 全量读取日志：按级别/日期筛选，含历史日期与 .gz 归档解压。
     * 供 read_app_log 工具调用——read()/entries() 都读不到全部内容（只读今天、不含 trace、有上限）。
     *
     * @param level  null = 全部三级（ERROR+INFO+TRACE）；指定级别只读该级
     * @param date   形如 yyyy-MM-dd；null = 全部日期
     * @param limitChars 返回字符上限，防撑爆模型上下文；从尾部按行截断
     */
    fun dump(level: LogLevel?, date: String?, limitChars: Int): String {
        flush()
        val dir = root ?: return ""
        return runCatching {
            synchronized(lock) {
                val levels = level?.let { listOf(it) } ?: LogLevel.entries.toList()
                val metas = levels
                    .flatMap { lv -> LogPaths.files(dir, lv) }
                    .filter { date == null || it.date == date }
                    .sortedWith(compareBy<LogFileMeta> { it.date }.thenBy { it.file.name })
                val text = readTailFromMetas(metas, limitChars)
                tailFromLineBoundary(text, limitChars)
            }
        }.getOrDefault("")
    }

    private fun readTailFromMetas(metas: List<LogFileMeta>, limitChars: Int): String {
        if (metas.isEmpty() || limitChars <= 0) return ""
        val targetBudget = (limitChars.toLong() + 1024L).coerceAtMost(MAX_LOG_READ_BYTES.toLong()).toInt()
        val chunks = ArrayDeque<String>()
        var collected = 0
        for (i in metas.lastIndex downTo 0) {
            val chunk = runCatching { readLogBytes(metas[i].file).decodeToString() }.getOrNull().orEmpty()
            if (chunk.isEmpty()) continue
            chunks.addFirst(chunk)
            collected += chunk.length
            if (collected >= targetBudget) break
        }
        return buildString(collected) {
            chunks.forEach { append(it) }
        }
    }

    private fun parseLevelLocked(dir: File, level: LogLevel): List<LogEntry> =
        LogPaths.files(dir, level).flatMap { meta ->
            val bytes = runCatching { readLogBytes(meta.file) }.getOrNull() ?: return@flatMap emptyList()
            LogParser.parse(bytes, meta.file, meta.module.dir, meta.date)
        }

    /**
     * 删除单条日志：校验指纹后按字节区间重写文件（临时文件 + rename，避免写坏）。
     *
     * 与 append 同走 `applog-writer` 单线程队列 → 天然串行，无需额外锁；
     * 期间若发生过裁剪/替换导致指纹对不上，返回 false（宁可失败也不删错）。
     */
    fun deleteEntry(entry: LogEntry): Boolean {
        flush()
        val done = CountDownLatch(1)
        var ok = false
        runCatching {
            writer.execute {
                try {
                    synchronized(lock) { ok = deleteEntryLocked(entry) }
                } finally {
                    done.countDown()
                }
            }
            done.await(FLUSH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }
        return ok
    }

    private fun deleteEntryLocked(entry: LogEntry): Boolean {
        val target = entry.file
        if (!target.isFile) return false
        // gzip 归档是只读冷数据：单条删除不支持（重写整块压缩流得不偿失），直接失败
        if (target.name.endsWith(".gz")) return false
        if (target.length() > MAX_LOG_DELETE_BYTES) return false
        val bytes = runCatching { target.readBytes() }.getOrNull() ?: return false
        if (entry.start < 0 || entry.end > bytes.size || entry.start >= entry.end) return false
        // 区间末尾必须是换行或 EOF，避免删出半行
        if (entry.end < bytes.size && bytes[entry.end.toInt() - 1] != '\n'.code.toByte()) return false
        if (!LogParser.matchesEntryAt(bytes, entry)) return false
        val out = LogParser.removeRange(bytes, entry.start, entry.end)
        return runCatching {
            val tmp = File(target.parentFile, target.name + ".tmp")
            tmp.writeBytes(out)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            true
        }.getOrDefault(false)
    }

    /** 清理过期与超预算文件（启动维护调用；失败静默，绝不影响业务）。 */
    fun prune() {
        val dir = root ?: return
        runCatching {
            writer.execute {
                runCatching {
                    synchronized(lock) {
                        // 先归档旧文件再清理：压缩后体积更小，预算判断按压缩后的实际占用算
                        LogPaths.gzipOldFiles(dir, enabled = gzipArchiveEnabled)
                        LogPaths.prune(dir, LocalDate.now())
                    }
                }
            }
            flush()
        }
    }

    /** 等待已入队的任务全部执行完；超时即放弃等待（不抛异常）。 */
    private fun flush() {
        val latch = CountDownLatch(1)
        runCatching {
            writer.execute { latch.countDown() }
            latch.await(FLUSH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }
    }

    /**
     * 入队一条日志，立即返回。
     *
     * [body] 在写线程上求值，因此时间戳、脱敏正则、堆栈字符串化都不占调用线程。
     * 队列满/写盘失败都不向调用方抛异常——日志是排障辅助，不能反过来影响业务。
     */
    private fun enqueue(level: LogLevel, tag: String, body: () -> String) {
        if (root == null) return
        runCatching {
            writer.execute(LogAppendTask {
                val dir = root ?: return@LogAppendTask
                runCatching {
                    val today = LocalDate.now()
                    val line = "${timestamp()} [${level.name}] $tag: ${redact(body())}\n"
                    val target = LogPaths.file(dir, level, LogModule.of(tag), today)
                    synchronized(lock) {
                        target.appendText(line)
                        trimToCapFile(target)
                    }
                }
            })
        }
    }

    private val TIMESTAMP_FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss", Locale.US)

    private fun timestamp(): String = LocalDateTime.now().format(TIMESTAMP_FMT)
}

// 正则预编译：原实现每次 redact 都重新构造 7 个 Regex，而 redact 位于写日志热路径上。
private const val MAX_LOG_DELETE_BYTES = 16L * 1024L * 1024L

private val RE_BEARER = Regex("(?i)bearer\\s+[A-Za-z0-9._\\-+/=]+")
private val RE_BASIC = Regex("(?i)basic\\s+[A-Za-z0-9+/=._\\-]{4,}")
private val RE_SK = Regex("(?:sk-|gsk_|xai-|hf_|AIza)[A-Za-z0-9_\\-]{6,}")
private val RE_GH = Regex("(?:gh[pousr]_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,})")
private val RE_COOKIE = Regex("(?i)((?:set-)?cookie['\"]?\\s*[:=]\\s*['\"]?)[^\\r\\n'\"]+")
private val RE_API_KEY = Regex("(?i)((?:api[_-]?key|password|client[_-]?secret|private[_-]?key)['\"]?\\s*[:=]\\s*['\"]?)[^'\"\\s,}&#]+")
private val RE_TOKEN = Regex("(?i)((?:access|refresh|id|auth|session|csrf|bearer|api)?[_-]?token['\"]?\\s*[:=]\\s*['\"]?)[^'\"\\s,}&#]+")
private val RE_CLIENT_SECRET = Regex("(?i)([?&](?:key|token|code|state)=)[^\\s&#]+")

/**
 * 脱敏：绝不把密钥写进日志。
 *
 * 覆盖计划书 WP-1.4 点名的四类：Bearer 头、`sk-` 前缀 Key、`api_key`/`api-key` 键值、
 * Basic 头，外加 GitHub / Cookie / 常见 `*_token` / `*_secret` / `private_key` 键值。
 * 宁可多掩几个字，也不让一次崩溃把凭据摊在 `/sdcard/Download`。
 */
internal fun redact(text: String): String = text
    .replace(RE_BEARER, "Bearer ***")
    .replace(RE_BASIC, "Basic ***")
    .replace(RE_SK, "sk-***")
    .replace(RE_GH, "gh***")
    .replace(RE_COOKIE, "$1***")
    .replace(RE_API_KEY, "$1***")
    .replace(RE_TOKEN, "$1***")
    .replace(RE_CLIENT_SECRET, "$1***")
