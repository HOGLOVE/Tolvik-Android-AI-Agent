package com.mobileagent.util

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.time.LocalDate
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * 日志级别：对应日志目录的第一层。
 *
 * [ERROR] / [WARN] / [INFO] 沿用现有 [AppLog] 门面；[TRACE] 只给 [com.mobileagent.net.RequestTrace]
 * 的请求快照用——量大、保留期最短，单独目录避免挤掉错误现场。
 * [WARN] 承接插件降级/退避等「已自愈但需留痕」的事件，保留期介于 ERROR 与 INFO 之间。
 */
enum class LogLevel(val dir: String) {
    ERROR("error"),
    WARN("warn"),
    INFO("info"),
    TRACE("trace")
}

/**
 * 日志模块：对应文件名前缀，由 `tag` 推导，调用点无需感知。
 *
 * 映射表见 docs/design/ERROR-LOG-SPLIT.md §4.2；未列出的 tag 落 [SYSTEM]（不丢日志）。
 */
enum class LogModule(val dir: String) {
    AGENT("agent"),
    CHAT("chat"),
    NET("net"),
    PLUGIN("plugin"),
    MEMORY("memory"),
    DATA("data"),
    UI("ui"),
    SYSTEM("system"),

    /** 只用于 [LogLevel.TRACE]：`logs/trace/trace-<date>.log`。 */
    TRACE("trace");

    companion object {
        fun of(tag: String): LogModule = when (tag.lowercase()) {
            "trace" -> TRACE
            "agent", "tools", "tool", "tool-output", "budget", "compress", "context", "planner",
            "request", "team-budget", "cache", "persona", "web", "image", "translate", "ocr" -> AGENT
            "chat", "chat-title", "chatviewmodel" -> CHAT
            "http", "model-capabilities", "api-key-pool", "key_pool" -> NET
            "plugin", "pluginprovider", "pluginauth", "jsplugin", "js",
            "extensionrepository", "browserengine", "browserproxy" -> PLUGIN
            "memory", "memory-embed" -> MEMORY
            "data", "stats", "backup", "task" -> DATA
            "settingsviewmodel" -> UI
            else -> SYSTEM
        }
    }
}

/** 单个日志文件的元信息（从文件名解析而来，纯数据）。 */
data class LogFileMeta(
    val level: LogLevel,
    val module: LogModule,
    val date: String,
    val file: File,
    val sizeBytes: Long = 0L,
    /** 旧版 `app.log` 迁移产物：`error/<module>-legacy-<date>.log`。 */
    val legacy: Boolean = false,
    /** gzip 归档产物：`<module>-<date>.log.gz`（读时需解压）。 */
    val gz: Boolean = false
)

/**
 * 日志目录布局与清理策略（只吃 [File]/[LocalDate]，可 JVM 单测直接验证）：
 *
 * ```
 * filesDir/logs/
 * ├── error/<module>-<yyyy-MM-dd>.log
 * ├── info/<module>-<yyyy-MM-dd>.log
 * └── trace/trace-<yyyy-MM-dd>.log
 * ```
 *
 * 旧版单文件 `logs/app.log` 在首次 [migrateLegacy] 时挪进 `error/`，不删不改内容。
 */
object LogPaths {

    /** 日志根目录名（`filesDir/logs`）。 */
    const val LOGS_SUBDIR: String = "logs"

    /** 旧版单文件日志（只用于迁移）。 */
    const val LEGACY_FILE: String = "app.log"

    const val MAX_FILE_BYTES: Int = 256 * 1024
    const val KEEP_FILE_BYTES: Int = 128 * 1024

    /** `logs/` 整个目录的硬上限：超了从最旧文件删起。 */
    const val TOTAL_BUDGET_BYTES: Long = 4L * 1024 * 1024

    /** `<module>[-legacy]-<yyyy-MM-dd>.log[.gz]`，module 限定小写字母（与 [LogModule.dir] 一致）。 */
    private val FILE_NAME = Regex("""^([a-z]+)(-legacy)?-(\d{4}-\d{2}-\d{2})\.log(\.gz)?$""")

    /** 归档阈值：超过这个小时数的 `.log` 在启动维护时压缩为 `.log.gz`。 */
    const val ARCHIVE_AFTER_HOURS: Long = 24L

    /** 各等级的保留天数：错误现场要能回看几天，warn 比 info 多留一天，trace 只保当天。 */
    fun retentionDays(level: LogLevel): Long = when (level) {
        LogLevel.ERROR -> 7
        LogLevel.WARN -> 3
        LogLevel.INFO -> 2
        LogLevel.TRACE -> 1
    }

    fun fileName(module: LogModule, date: LocalDate, legacy: Boolean = false): String =
        if (legacy) "${module.dir}-legacy-$date.log" else "${module.dir}-$date.log"

    /** 拼出（并确保目录存在的）日志文件路径。 */
    fun file(
        root: File,
        level: LogLevel,
        module: LogModule,
        date: LocalDate,
        legacy: Boolean = false
    ): File {
        val dir = File(root, level.dir).apply { mkdirs() }
        return File(dir, fileName(module, date, legacy))
    }

    /** 解析单个文件；文件名不合法（非日志或未知模块）返回 null。 */
    fun parseFile(file: File, level: LogLevel): LogFileMeta? {
        val m = FILE_NAME.matchEntire(file.name) ?: return null
        val module = LogModule.entries.firstOrNull { it.dir == m.groupValues[1] } ?: return null
        return LogFileMeta(
            level = level,
            module = module,
            date = m.groupValues[3],
            file = file,
            sizeBytes = runCatching { file.length() }.getOrDefault(0L),
            legacy = m.groupValues[2].isNotEmpty(),
            gz = m.groupValues[4].isNotEmpty()
        )
    }

    /** 扫描某一级目录下全部合法日志文件。 */
    fun files(root: File, level: LogLevel): List<LogFileMeta> {
        val dir = File(root, level.dir)
        val children = runCatching { dir.listFiles() }.getOrNull() ?: return emptyList()
        return children.mapNotNull { parseFile(it, level) }
    }

    fun allFiles(root: File): List<LogFileMeta> = LogLevel.entries.flatMap { files(root, it) }

    /**
     * 把超过 [ARCHIVE_AFTER_HOURS] 小时的 `.log` 压缩为 `.log.gz`（写完再删原文件）。
     *
     * - [enabled] 为 false 时直接返回 0（开关）；
     * - 已带 `.gz` 的、未到时限的、0 字节的文件都跳过；
     * - 同目录已有同名 `.log.gz` 时跳过该 `.log`（不覆盖已有归档）；
     * - 任何单个文件失败都静默跳过，不影响其它文件。
     *
     * @return 实际压缩的文件数（单测可直接断言）。
     */
    fun gzipOldFiles(
        root: File,
        nowMillis: Long = System.currentTimeMillis(),
        enabled: Boolean = true
    ): Int {
        if (!enabled) return 0
        var count = 0
        for (meta in allFiles(root)) {
            if (meta.gz) continue
            val src = meta.file
            val lastModified = runCatching { src.lastModified() }.getOrDefault(0L)
            if (lastModified <= 0L) continue
            if (nowMillis - lastModified < ARCHIVE_AFTER_HOURS * 3600_000L) continue
            if (runCatching { src.length() }.getOrDefault(0L) == 0L) continue
            val gz = File(src.parentFile, src.name + ".gz")
            if (runCatching { gz.exists() }.getOrDefault(true)) continue

            val tmp = File(src.parentFile, gz.name + ".tmp")
            val ok = try {
                runCatching {
                    src.inputStream().use { input ->
                        GZIPOutputStream(FileOutputStream(tmp)).use { out -> input.copyTo(out) }
                    }
                    if (!tmp.renameTo(gz)) {
                        tmp.copyTo(gz, overwrite = true)
                        tmp.delete()
                    }
                    src.delete()
                    true
                }.getOrDefault(false)
            } finally {
                if (tmp.exists()) runCatching { tmp.delete() }
            }
            if (ok) count++
        }
        return count
    }

    /**
     * 旧版 `app.log` 迁移：挪到 `error/system-legacy-<today>.log`。
     *
     * - 不删除、不改内容（重名时追加到既有 legacy 文件尾再删旧文件）；
     * - 空文件直接删掉，不留下 0 字节的 legacy 文件；
     * - 返回迁移后的目标文件，无事发生返回 null。
     */
    fun migrateLegacy(root: File, today: LocalDate): File? {
        val legacy = File(root, LEGACY_FILE)
        if (!legacy.isFile) return null
        if (legacy.length() == 0L) {
            runCatching { legacy.delete() }
            return null
        }
        return runCatching {
            val target = file(root, LogLevel.ERROR, LogModule.SYSTEM, today, legacy = true)
            if (target.isFile && target.length() > 0) {
                legacy.inputStream().use { input ->
                    FileOutputStream(target, true).use { out -> input.copyTo(out) }
                }
                legacy.delete()
            } else {
                if (!legacy.renameTo(target)) {
                    legacy.copyTo(target, overwrite = true)
                    legacy.delete()
                }
            }
            target
        }.getOrNull()
    }

    /**
     * 清理：先按保留期删过期文件，再按总量预算从最旧删起。
     *
     * @return 实际删掉的文件数（单测可直接断言）。
     */
    fun prune(
        root: File,
        today: LocalDate = LocalDate.now(),
        budgetBytes: Long = TOTAL_BUDGET_BYTES
    ): Int {
        var deleted = 0
        val metas = allFiles(root)
        val kept = ArrayList<LogFileMeta>(metas.size)

        for (meta in metas) {
            val date = runCatching { LocalDate.parse(meta.date) }.getOrNull()
            val expired = date != null && date.isBefore(today.minusDays(retentionDays(meta.level)))
            if (expired && runCatching { meta.file.delete() }.getOrDefault(false)) {
                deleted++
            } else if (!expired) {
                kept += meta
            }
        }

        var total = kept.sumOf { runCatching { it.file.length() }.getOrDefault(0L) }
        if (total > budgetBytes) {
            // 最旧优先：先比日期，同日优先淘汰低级别日志（TRACE → INFO → WARN → ERROR），保留 ERROR
            val ordered = kept.sortedWith(
                compareBy<LogFileMeta>(
                    { it.date },
                    {
                        when (it.level) {
                            LogLevel.TRACE -> 0
                            LogLevel.INFO -> 1
                            LogLevel.WARN -> 2
                            LogLevel.ERROR -> 3
                        }
                    },
                    { it.file.name }
                )
            )
            for (meta in ordered) {
                if (total <= budgetBytes) break
                val len = runCatching { meta.file.length() }.getOrDefault(0L)
                if (runCatching { meta.file.delete() }.getOrDefault(false)) {
                    total -= len
                    deleted++
                }
            }
        }
        return deleted
    }
}

/** 单次读取/解压日志文件的字节上限（8 MB），防止损坏或异常压缩日志触发 OOM。 */
internal const val MAX_LOG_READ_BYTES = 8 * 1024 * 1024

/** 按后缀分流读取日志文件字节：`.gz` 用 GZIPInputStream 解压，均按 [maxBytes] 有界读取。 */
internal fun readLogBytes(file: File, maxBytes: Int = MAX_LOG_READ_BYTES): ByteArray {
    return file.inputStream().use { raw ->
        val input: java.io.InputStream = if (file.name.endsWith(".gz")) GZIPInputStream(raw) else raw
        input.use { stream ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (total < maxBytes) {
                val toRead = minOf(buf.size, maxBytes - total)
                val n = stream.read(buf, 0, toRead)
                if (n <= 0) break
                out.write(buf, 0, n)
                total += n
            }
            out.toByteArray()
        }
    }
}

/**
 * 单文件封顶裁剪：超过 [maxBytes] 时只保留尾部 [keepBytes]，且从完整行开始。
 *
 * 从文件尾读需要保留的一段，写回量同样只是一段（旧实现是全量 readText + writeText）。
 */
internal fun trimToCapFile(
    target: File,
    maxBytes: Int = LogPaths.MAX_FILE_BYTES,
    keepBytes: Int = LogPaths.KEEP_FILE_BYTES
) {
    val length = target.length()
    if (length <= maxBytes) return
    runCatching {
        val keep = minOf(keepBytes.toLong(), length).toInt()
        val buffer = ByteArray(keep)
        RandomAccessFile(target, "r").use { raf ->
            raf.seek(length - keep)
            raf.readFully(buffer)
        }
        // 截断点可能落在多字节字符中间：跳到第一个换行之后，保证从完整行开始
        var start = 0
        for (i in buffer.indices) {
            if (buffer[i] == '\n'.code.toByte()) {
                start = i + 1
                break
            }
        }
        if (start >= buffer.size) start = 0
        val tmp = File(target.parentFile, target.name + ".trim.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(buffer, start, buffer.size - start)
                out.fd.sync()
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }
}

/** 从尾部按行截断（不截半行/半个代理对）：[text] 超过 [maxChars] 时从第一个换行后开始。 */
internal fun tailFromLineBoundary(text: String, maxChars: Int): String {
    if (maxChars <= 0) return ""
    if (text.length <= maxChars) return text
    val cut = text.length - maxChars
    val nl = text.indexOf('\n', cut)
    return if (nl < 0) text.takeLast(maxChars) else text.substring(nl + 1)
}
