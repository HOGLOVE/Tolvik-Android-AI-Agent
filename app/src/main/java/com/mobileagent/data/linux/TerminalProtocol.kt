package com.mobileagent.data.linux

/**
 * 常驻 shell 的行协议（纯逻辑，可 JVM 单测）。
 *
 * 没有 PTY，所以提示符与回显都由我们自己画：写入命令后追加两条标记回显，
 * 从输出里把退出码与当前目录解析出来，用于更新会话状态。
 */
object TerminalMarkers {

    const val EXIT = "__EXIT__"
    const val CWD = "__CWD__"

    sealed interface Line {
        data class Output(val text: String) : Line
        data class Exit(val code: Int) : Line
        data class Cwd(val path: String) : Line
    }

    fun parse(line: String): Line = when {
        line.startsWith(EXIT) -> Line.Exit(line.removePrefix(EXIT).trim().toIntOrNull() ?: -1)
        line.startsWith(CWD) -> Line.Cwd(line.removePrefix(CWD).trim())
        else -> Line.Output(line)
    }

    /** 写完命令后追加的标记行（`$?` / `$PWD` 由 shell 展开；`${'$'}` 是 Kotlin 里写字面 `$` 的写法）。 */
    fun trailer(): List<String> = listOf(
        "echo ${EXIT}${'$'}?",
        "echo ${CWD}${'$'}PWD"
    )
}

/** 会话输出里由我们自绘的提示文案（中英由资源提供，数据层不硬编码）。 */
data class TerminalNotices(
    val prompt: String = "$",
    val dead: String = "[会话已结束]",
    val interruptMark: String = "^C",
    val restarted: String = "已中断，会话已在该目录重启",
    /** 形如「退出码 %d」 */
    val exitCode: String = "退出码 %d",
    val writeFailed: String = "写入失败",
    /** 切换工作区后常驻 shell 会被重建（proot 的绑定只在启动时生效），此处给用户一行说明。 */
    val workspaceSwitched: String = "工作区已切换，会话已重建"
)

/** shell 输入历史导航（纯逻辑，可单测）。 */
object TerminalHistory {

    /** [index] 为 -1 表示正在编辑新命令；向上（up=true）取更旧的，向下取更新的。 */
    fun move(history: List<String>, index: Int, up: Boolean, current: String): Pair<Int, String> {
        if (history.isEmpty()) return -1 to current
        val next = if (up) index + 1 else index - 1
        if (next < 0) return -1 to ""
        if (next >= history.size) return index.coerceAtMost(history.size - 1) to current
        return next to history[history.size - 1 - next]
    }

    fun record(history: List<String>, command: String, max: Int = 100): List<String> {
        if (command.isBlank()) return history
        if (history.lastOrNull() == command) return history
        return (history + command).takeLast(max)
    }
}

/**
 * PTY 包装参数（纯逻辑，可单测）。
 *
 * [hasScript] 为真时返回 `script -qc sh` 形式的容器内命令片段，让常驻会话挂在真 PTY 上；
 * 为假时返回 null，调用方维持裸 `/bin/sh` 的旧行为。
 */
fun ptyArgs(hasScript: Boolean): List<String>? =
    if (hasScript) listOf("/usr/bin/script", "-q", "-c", "/bin/sh", "/dev/null") else null
