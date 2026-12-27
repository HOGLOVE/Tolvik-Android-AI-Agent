package com.mobileagent.data.linux

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import kotlin.coroutines.coroutineContext

/**
 * 一个常驻 shell 会话：进程活着的期间，`cd` / `export` 等状态都保留。
 *
 * 没有 PTY，所以协议是自画的（见 [TerminalMarkers]）：命令执行完由 shell 回显两条标记行，
 * 我们据此判断「跑完了没 / 退出码 / 当前目录」。中断只能杀掉整个会话再重启（记录在 [interrupt]）。
 */
class TerminalSession internal constructor(
    val id: Long,
    /** 用于界面显示「终端 N」的序号。 */
    val index: Int,
    private val notices: TerminalNotices,
    private val scope: CoroutineScope,
    private val shellFactory: (cwd: String) -> Process?
) {

    data class Ui(
        val id: Long,
        val index: Int,
        val lines: List<String> = emptyList(),
        val cwd: String = "",
        val running: Boolean = false,
        val alive: Boolean = true,
        val lineBaseId: Long = 0L,
        val totalAppended: Long = 0L
    )

    private val _state = MutableStateFlow(Ui(id = id, index = index))
    val state: StateFlow<Ui> = _state.asStateFlow()

    @Volatile private var process: Process? = null
    @Volatile private var writer: BufferedWriter? = null
    @Volatile private var reader: Job? = null

    /** 行缓冲与 charTotal 必须一起原子更新：用户发命令与输出到达是两条线程。 */
    private val bufferLock = Any()
    private val lineBuffer = ArrayDeque<String>()

    /** 进程启停互斥；命令管道写入使用独立 writeLock，避免 stdin 管道写满阻塞 interrupt/close。 */
    private val lifecycleLock = Any()
    private val writeLock = Any()

    /** 缓冲区累计字符数与行序号（随 append/裁剪在 bufferLock 内维护）。 */
    private var charTotal = 0
    private var lineBaseId = 0L
    private var totalAppended = 0L
    private var lastEmitAtMs = 0L
    private var pendingFlush: Job? = null

    /** 输入历史（供上下键翻）。 */
    var history: List<String> = emptyList()
        private set

    val alive: Boolean get() = _state.value.alive

    fun start(cwd: String): Unit = synchronized(lifecycleLock) {
        if (process != null || reader != null) killProcess()
        val started = shellFactory(cwd) ?: run {
            // 起不来时必须标记 dead，否则 UI 会一直显示“活着”、interrupt() 也会做无效重启
            _state.update { it.copy(alive = false, running = false) }
            append(noteDead())
            return
        }
        process = started
        writer = BufferedWriter(OutputStreamWriter(started.outputStream))
        _state.update { it.copy(cwd = cwd, alive = true) }

        reader = scope.launch(Dispatchers.IO) {
            val mine = coroutineContext[Job]
            // 进程被关闭/杀死时 readLine 会抛异常（如 InterruptedIOException），属正常终止路径；
            // 用 use 确保关闭流，并用单行上限防止无换行输出导致 OOM。
            runCatching {
                started.inputStream.bufferedReader().use { source ->
                    while (isActive) {
                        val line = readTerminalLineBounded(source, MAX_LINE_CHARS) ?: break
                        onLine(line)
                    }
                }
            }
            // 必须确认自己还是当前 reader：interrupt() 会 cancel 旧 reader 后立刻 start() 新会话，
            // 旧协程从阻塞的 readLine 返回后若无条件回写，会把新会话的 alive=true 冲成 false
            val isCurrentReader = synchronized(lifecycleLock) {
                if (reader === mine) {
                    flushBufferLocked()
                    true
                } else {
                    false
                }
            }
            if (isCurrentReader) {
                _state.update { it.copy(alive = false, running = false) }
            }
        }
    }

    fun send(command: String) {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) return
        val out = synchronized(lifecycleLock) {
            val w = writer ?: run {
                append(noteDead())
                return
            }
            history = TerminalHistory.record(history, trimmed)
            append("${notices.prompt} $trimmed")
            w
        }
        synchronized(writeLock) {
            val stillCurrent = synchronized(lifecycleLock) { writer === out }
            if (!stillCurrent) return
            _state.update { it.copy(running = true) }
            runCatching {
                out.write(trimmed)
                out.newLine()
                TerminalMarkers.trailer().forEach { out.write(it); out.newLine() }
                out.flush()
            }.onFailure { err ->
                val isCurrentWriter = synchronized(lifecycleLock) { writer === out }
                if (isCurrentWriter) {
                    append(err.message ?: notices.writeFailed, immediate = true)
                    _state.update { it.copy(alive = false, running = false) }
                }
            }
        }
    }

    /**
     * 中断当前命令：没有 PTY、拿不到前台进程号，所以只能结束会话进程，
     * 再在同一个目录里重启一个会话（此前 export 的环境变量会丢失）。
     */
    fun interrupt(): Unit = synchronized(lifecycleLock) {
        if (!_state.value.alive) return
        val cwd = _state.value.cwd
        append(notices.interruptMark)
        killProcess()
        append(notices.restarted)
        start(cwd)
    }

    fun clear() {
        synchronized(bufferLock) {
            pendingFlush?.cancel()
            pendingFlush = null
            lineBuffer.clear()
            charTotal = 0
            lineBaseId = totalAppended
            lastEmitAtMs = System.currentTimeMillis()
            _state.update { it.copy(lines = emptyList(), lineBaseId = lineBaseId) }
        }
    }

    /** 追加一行宿主侧说明（不是 shell 输出），供 [TerminalSessions] 在重建会话等场景告知用户。 */
    internal fun appendNotice(text: String) = append(text, immediate = true)

    fun close(): Unit = synchronized(lifecycleLock) {
        killProcess()
        flushBufferLocked()
        _state.update { it.copy(alive = false, running = false) }
    }

    fun fullText(): String = _state.value.lines.joinToString("\n")

    private fun killProcess() {
        reader?.cancel()
        reader = null
        // 先销毁子进程并关闭输入/错误流，再关闭 writer：若子进程停止读 stdin 导致 send() 阻塞在
        // OutputStreamWriter 锁内，先关 writer 会触发死锁，永远走不到 destroyForcibly()。
        val proc = process
        process = null
        val outWriter = writer
        writer = null
        runCatching { proc?.destroy() }
        runCatching { proc?.destroyForcibly() }
        runCatching { proc?.inputStream?.close() }
        runCatching { proc?.errorStream?.close() }
        runCatching { proc?.outputStream?.close() }
        runCatching { outWriter?.close() }
    }

    private fun onLine(line: String) {
        when (val parsed = TerminalMarkers.parse(line)) {
            is TerminalMarkers.Line.Output -> append(line)
            is TerminalMarkers.Line.Cwd -> {
                flushBufferLocked()
                _state.update { it.copy(cwd = parsed.path) }
            }
            is TerminalMarkers.Line.Exit -> {
                flushBufferLocked()
                _state.update { it.copy(running = false) }
                if (parsed.code != 0) append(notices.exitCode.format(parsed.code), immediate = true)
            }
        }
    }

    private fun append(line: String, immediate: Boolean = false) {
        synchronized(bufferLock) {
            lineBuffer.addLast(line)
            totalAppended++
            charTotal += line.length + 1
            while (lineBuffer.size > MAX_LINES || (lineBuffer.isNotEmpty() && charTotal > MAX_CHARS)) {
                val removed = lineBuffer.removeFirst()
                lineBaseId++
                charTotal = (charTotal - (removed.length + 1)).coerceAtLeast(0)
            }
            val now = System.currentTimeMillis()
            if (immediate || now - lastEmitAtMs >= FLUSH_INTERVAL_MS) {
                emitBufferSnapshotLocked(now)
            } else if (pendingFlush == null) {
                pendingFlush = scope.launch(Dispatchers.Default) {
                    delay(FLUSH_INTERVAL_MS)
                    flushBufferLocked()
                }
            }
        }
    }

    private fun flushBufferLocked() {
        synchronized(bufferLock) {
            emitBufferSnapshotLocked(System.currentTimeMillis())
        }
    }

    private fun emitBufferSnapshotLocked(nowMs: Long) {
        pendingFlush?.cancel()
        pendingFlush = null
        lastEmitAtMs = nowMs
        val snapshot = lineBuffer.toList()
        val base = lineBaseId
        val total = totalAppended
        // 用 update 回写：不能整对象覆盖，否则会丢掉并发写入的 running/cwd/alive
        _state.update { it.copy(lines = snapshot, lineBaseId = base, totalAppended = total) }
    }

    private fun noteDead(): String = notices.dead

    private companion object {
        const val MAX_LINES = 2000
        const val MAX_CHARS = 200_000
        const val FLUSH_INTERVAL_MS = 32L
    }
}

private const val MAX_LINE_CHARS = 200_000

internal fun readTerminalLineBounded(reader: java.io.BufferedReader, maxChars: Int): String? {
    val sb = StringBuilder()
    var truncated = false
    while (true) {
        val ch = reader.read()
        if (ch < 0) {
            if (sb.isEmpty() && !truncated) return null
            break
        }
        if (ch == '\n'.code) break
        if (ch == '\r'.code) continue
        if (sb.length < maxChars) {
            sb.append(ch.toChar())
        } else {
            truncated = true
        }
    }
    if (truncated) {
        if (sb.isNotEmpty() && Character.isHighSurrogate(sb[sb.length - 1])) {
            sb.deleteCharAt(sb.length - 1)
        }
        sb.append("…(行过长已截断)")
    }
    return sb.toString()
}
