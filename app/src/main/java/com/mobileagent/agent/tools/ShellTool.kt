package com.mobileagent.agent.tools

import com.mobileagent.agent.currentForRun

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.ToolTrust
import com.mobileagent.agent.stringArg
import com.mobileagent.data.linux.ExecBackend
import com.mobileagent.data.workspace.InternalWorkspace
import com.mobileagent.data.workspace.WorkspaceProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.util.concurrent.TimeUnit
import com.mobileagent.data.linux.OutputSink
import com.mobileagent.model.ToolResult

/** 白名单生效时禁止的 shell 元字符：可借此在放行命令后拼接任意命令（如 `ls; rm -rf x`）。 */
private val SHELL_META = Regex("[;|&`<>\\n\\r\\u0000]|\\$\\(|\\$\\{")

/** 正则元字符：白名单项含其中任意一个就视为「用户显式正则」，按原样编译。 */
private val REGEX_META = Regex("[\\\\.*+?()\\[\\]{}^$|]")

/** 白名单正则的 LRU 编译缓存上限。 */
private const val REGEX_CACHE_CAPACITY = 128

/**
 * 容量 [REGEX_CACHE_CAPACITY] 的同步 LRU：accessOrder=true，命中即移到队尾，满时淘汰最久未用。
 * 工具可能在不同协程/线程执行，必须同步；value 允许 null（缓存「非法正则」的结果，
 * 避免每次调用都重编译同样写错的模式）。
 */
private val allowlistRegexCache = object : LinkedHashMap<String, Regex?>(REGEX_CACHE_CAPACITY, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Regex?>?): Boolean =
        size > REGEX_CACHE_CAPACITY
}

/**
 * 编译一条白名单正则（带 LRU 缓存，供 [isCommandAllowed] 与单测复用）。
 *
 * 字面量项加固（防前缀误放行）：不含正则元字符的条目（如 `ls`、`git status`）补全词边界
 * `(?:\s|$)`，这样 `ls` 只匹配 `ls` 或 `ls -l`，不再误放行 `lsfoo`；含元字符的条目
 * （如用户显式写的 `^ls\b`、`git .*`）按原样编译，保留既有正则语义。
 *
 * 非法正则不崩：runCatching 兜底返回 null（等价于「此项不匹配」），不会让一条写错的
 * 白名单把整个 shell 工具打挂。
 */
internal fun compileAllowlistRegex(pattern: String): Regex? = synchronized(allowlistRegexCache) {
    if (pattern in allowlistRegexCache) {
        allowlistRegexCache[pattern]
    } else {
        val compiled = runCatching {
            if (REGEX_META.containsMatchIn(pattern)) {
                Regex(pattern)
            } else {
                // 纯字面量：转义后补词边界，避免 ls 放行 lsfoo
                Regex(Regex.escape(pattern) + "(?:\\s|$)")
            }
        }.getOrNull()
        allowlistRegexCache[pattern] = compiled
        compiled
    }
}

/** 仅供测试：清空正则缓存以隔离用例。 */
internal fun clearAllowlistRegexCache() = synchronized(allowlistRegexCache) { allowlistRegexCache.clear() }

/**
 * 白名单为空 = 不限制；否则命令需匹配其中任一行的正则，**且匹配须从命令开头起算**。
 * 用「起始位置必须是 0」而非 `matches()` 整串匹配：既堵住 `sudo ls` 这类前缀绕过
 * （`ls` 在位置 5，不放行），又保留用户已写好的 `^ls\b` 前缀式白名单语义。
 * 白名单非空时，命令含 shell 元字符（`; | & `` ` `` $( > <` 换行）一律拒绝。
 */
internal fun isCommandAllowed(command: String, allowlist: String): Boolean {
    val patterns = allowlist.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    if (patterns.isEmpty()) return true
    if (SHELL_META.containsMatchIn(command)) return false
    val cmd = command.trim()
    if (cmd.isEmpty()) return false
    return patterns.any { pattern ->
        val regex = compileAllowlistRegex(pattern) ?: return@any false
        regex.find(cmd)?.range?.first == 0
    }
}

/**
 * 执行 shell 命令。高危工具：AI 可借此运行任意命令，默认不在启用列表内，
 * 需用户在设置页显式打开。可在设置页配置命令白名单进一步收紧。
 */
class ShellTool(
    private val provider: WorkspaceProvider,
    private val backendProvider: () -> ExecBackend? = { null },
    private val allowlistProvider: () -> String = { "" }
) : AgentTool {

    override val name = "run_shell"
    override val description =
        "执行 shell 命令并返回输出。返回里的 exit=N 表示命令已结束，直接据此推进任务；" +
            "输出中出现的 91s/102s 等耗时数字属于已完成的计时结果，不代表仍在运行，不要为此反复轮询同一状态。" +
            "若已启用 Linux 环境则在该环境内执行（工作区挂载为 /workspace）；否则仅内置目录可用（默认关闭，需手动启用）。" +
            "若设置里配了命令白名单，只有匹配的命令会被执行。"

    /**
     * 命令输出按不可信处理（1.23.44）：这是围栏最后一块拼图。
     * `cat` 一个刚下载的文件、`curl` 一个网页、`grep` 一段日志，输出与 read_url 完全同源，
     * 只是绕了一层 shell；不围栏的话，前面 15 个工具标 UNTRUSTED 等于白标。
     * 代价是每条命令多两行标记，相对前面被绕过的风险可以忽略。
     */
    override val trust: ToolTrust = ToolTrust.UNTRUSTED

    override val requiredArgs = listOf("command")

    // 自行管理时限：内层已按 timeout_seconds 强制终止（上限 120s），
    // 再套一层同长度的外层刀只会让外层先到点，内层的 exit= 与输出被白白丢掉。
    override val timeoutMs: Long? get() = null

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("command") {
            put("type", "string")
            put("description", "要执行的完整 shell 命令")
        }
        putJsonObject("timeout_seconds") {
            put("type", "integer")
            put("description", "超时秒数，默认 30，最大 120")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val command = args.stringArg("command")
        if (command.isBlank()) return@withContext ToolResult.error("command 不能为空")

        if (!isCommandAllowed(command, allowlistProvider())) {
            return@withContext ToolResult.error("命令不在白名单内，已拒绝执行：$command")
        }

        // 白名单过了之后才做 BusyBox 兼容改写：改写产物含 `|`，
        // 先改写会被白名单的元字符规则（见 isCommandAllowed）拦下。
        val compat = ShellCompat.normalize(command)
        val effectiveCommand = compat.command
        val compatNote = when {
            compat.applied -> "note=已按 BusyBox 兼容改写：$effectiveCommand\n"
            compat.warning != null -> "note=${compat.warning}\n"
            else -> ""
        }
        if (!compat.applied && compat.warning == null && effectiveCommand != command) {
            return@withContext ToolResult.error("命令改写异常，已拒绝执行")
        }
        val timeout = shellTimeoutSeconds(
            (args["timeout_seconds"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull,
            DEFAULT_TIMEOUT,
            MAX_TIMEOUT
        )

        // 需要真实路径才能挂进容器：内置与本地工作区总有；SAF 外部目录只有内置外部存储
        // provider 的目录能反解（见 SafRealPath），云盘 / 第三方选择器反解不出，退回拒绝。
        // 拒绝时带上具体原因：反解失败有六种可能，只说「不支持」在真机上无法定位。
        val localRoot = when (val workspace = provider.currentForRun()) {
            is InternalWorkspace -> workspace.rootPath()
            else -> workspace.realPath()
                ?: return@withContext ToolResult.error(
                    buildString {
                        append("当前工作区是外部目录（SAF），无法映射到本机路径，")
                        append("run_shell 仅支持应用内的本地工作区与共享存储上的目录")
                        workspace.realPathDiagnostic()?.let { append("。原因：").append(it) }
                    }
                )
        }

        // 有 Linux 环境时优先在其中执行
        val backend = backendProvider()
        if (backend?.isReady() == true) {
            val workspace = File(localRoot)
            val result = backend.run(
                command = effectiveCommand,
                workspace = workspace,
                cwd = "/workspace",
                timeoutSec = timeout.toLong(),
                storageRoot = backend.storageRoot()
            )
            val body = result.output.trimEnd().take(MAX_OUTPUT).ifBlank { "(无输出)" }
            return@withContext if (result.exitCode == 0) {
                ToolResult.ok("${compatNote}exit=0\n$body")
            } else {
                ToolResult.ok("${compatNote}exit=${result.exitCode}\n$body")
            }
        }
        val workingDir = File(localRoot)
        if (!workingDir.exists()) workingDir.mkdirs()

        val process = try {
            ProcessBuilder("/system/bin/sh", "-c", effectiveCommand)
                .directory(workingDir)
                .redirectErrorStream(false)
                .start()
        } catch (e: Exception) {
            return@withContext ToolResult.error("无法启动进程: ${e.message}")
        }

        // 排水必须封顶：yes 这类失控命令 120s 能吐 GB 级文本，无上限累积直接 OOM
        // （take(MAX_OUTPUT) 是事后截断，救不了内存）。封顶后仍继续读不存，
        // 进程写得完能正常退出，不把超时当成唯一刹车。
        val stdoutSink = OutputSink(cap = MAX_OUTPUT)
        val stderrSink = OutputSink(cap = MAX_OUTPUT)
        val outThread = Thread {
            runCatching {
                process.inputStream.bufferedReader().use { r ->
                    val buf = CharArray(8 * 1024)
                    while (true) {
                        val n = r.read(buf)
                        if (n < 0) break
                        stdoutSink.append(buf, n)
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        val errThread = Thread {
            runCatching {
                process.errorStream.bufferedReader().use { r ->
                    val buf = CharArray(8 * 1024)
                    while (true) {
                        val n = r.read(buf)
                        if (n < 0) break
                        stderrSink.append(buf, n)
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val finished = try {
            // waitFor 是阻塞调用，本身不响应协程取消：用 runInterruptible 包住，
            // 协程被取消时线程中断并抛 CancellationException，销毁进程并关闭流/收敛读取线程。
            runInterruptible(Dispatchers.IO) { process.waitFor(timeout.toLong(), TimeUnit.SECONDS) }
        } catch (e: CancellationException) {
            cleanupTerminatedProcess(process, outThread, errThread)
            throw e
        }
        if (!finished) {
            cleanupTerminatedProcess(process, outThread, errThread)
            return@withContext ToolResult.error("命令超时（${timeout}s）已被终止")
        }
        outThread.join(READER_JOIN_MS)
        errThread.join(READER_JOIN_MS)
        // 若后台孙进程仍持有管道导致读线程超期未退，主动关流并短等收敛，避免 FD 与线程泄漏。
        runCatching { process.outputStream.close() }
        if (outThread.isAlive) {
            runCatching { process.inputStream.close() }
            outThread.join(300)
        }
        if (errThread.isAlive) {
            runCatching { process.errorStream.close() }
            errThread.join(300)
        }

        val code = process.exitValue()
        val body = shellOutputBody(stdoutSink.snapshot(MAX_OUTPUT), stderrSink.snapshot(MAX_OUTPUT), MAX_OUTPUT)

        if (code == 0) {
            ToolResult.ok("${compatNote}exit=0\n$body")
        } else {
            ToolResult.ok("${compatNote}exit=$code\n$body")
        }
    }

    private fun cleanupTerminatedProcess(process: Process, outThread: Thread, errThread: Thread) {
        runCatching { process.destroyForcibly() }
        runCatching { process.outputStream.close() }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        runCatching { outThread.join(500) }
        runCatching { errThread.join(500) }
        if (outThread.isAlive) outThread.interrupt()
        if (errThread.isAlive) errThread.interrupt()
    }

    private companion object {
        const val DEFAULT_TIMEOUT = 30
        const val MAX_TIMEOUT = 120
        const val MAX_OUTPUT = 8000

        /**
         * 收尾等 drain 线程的上限。
         *
         * 进程已退出时管道通常立刻 EOF，但子进程若把 fd 交给了后台孙进程
         * （`nohup ... &`），`readText()` 会一直等到那个孙进程关掉 fd——无参
         * `join()` 会让工具调用永久挂住。超时后按已收到的内容返回。
         */
        const val READER_JOIN_MS = 2_000L
    }
}

/**
 * 报给模型的超时上限（纯函数，便于单测）：参数缺省/非数字/超界时收敛到 [default]/[max]。
 * 之前直接在 invoke 里做多层判断，越界值会原样下发成「命令超时（9999s）」这类误导文案。
 */
internal fun shellTimeoutSeconds(requested: String?, default: Int = 30, max: Int = 120): Int {
    val parsed = requested?.trim()?.toIntOrNull() ?: return default
    return parsed.coerceIn(1, max)
}

/**
 * shell 输出拼装（纯函数，便于单测）：stdout/stderr 合并、截断、补 [max] 提示。
 * 空输出给「(无输出)」——模型看到空字符串会以为工具坏了。
 */
internal fun shellOutputBody(stdout: String, stderr: String, max: Int = 8000): String {
    val merged = buildString {
        if (stdout.isNotBlank()) append(stdout.trim())
        if (stderr.isNotBlank()) {
            if (isNotEmpty()) append("\n")
            append("[stderr] ").append(stderr.trim())
        }
    }.take(max)
    val truncated = merged.length >= max
    return merged.ifBlank { "(无输出)" } + if (truncated) "\n...(输出已截断)" else ""
}

