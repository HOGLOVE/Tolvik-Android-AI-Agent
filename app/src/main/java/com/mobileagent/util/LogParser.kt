package com.mobileagent.util

import java.io.File

/**
 * 一条日志（首行 + 后续堆栈续行）。
 *
 * [start] / [end] 是原文件里的字节区间 `[start, end)`（含行尾换行），
 * 单条删除按这个区间重写文件；[id] = `文件名#起始字节`，可直接作为列表 key。
 */
data class LogEntry(
    val id: String,
    val level: String,
    val module: String,
    val date: String,
    val time: String,
    val tag: String,
    val message: String,
    val file: File,
    val start: Long,
    val end: Long
) {
    /** 复制/分享到剪贴板的文本：与原日志行一致，堆栈续行按换行保留。 */
    fun plainText(): String =
        if (level == LEVEL_UNKNOWN) message else "$time [$level] $tag: $message"

    companion object {
        /** 文件开头没有时间戳的孤立续行（例如裁剪/迁移截断了首行）归为这一类。 */
        const val LEVEL_UNKNOWN = "UNKNOWN"
    }
}

/**
 * 日志解析与按区间删除（纯函数，只吃字节数组，JVM 单测无需 Android）。
 *
 * 行格式沿用现有写入格式：`MM-dd HH:mm:ss [LEVEL] tag: message`。
 * 以时间戳开头的行开新条目；其余行归为该条目的续行（堆栈等）；文件头部的孤立续行
 * 单独成一条 `UNKNOWN`。
 */
object LogParser {

    private val HEADER =
        Regex("""^(\d{2}-\d{2} \d{2}:\d{2}:\d{2}) \[(ERROR|WARN|INFO|TRACE)\] (\S+): ?(.*)$""")

    /**
     * 解析 [bytes]（来自 [file]）为条目列表（保持文件内顺序）。
     *
     * @param module 模块名（来自文件名，写入 [LogEntry.module]）
     * @param date   `yyyy-MM-dd`（来自文件名；行首时间戳只有月日时分秒）
     */
    fun parse(bytes: ByteArray, file: File, module: String, date: String): List<LogEntry> {
        if (bytes.isEmpty()) return emptyList()
        val out = ArrayList<LogEntry>()
        val buf = StringBuilder()

        var curStart = -1L
        var curEnd = -1L
        var curLevel = ""
        var curTag = ""
        var curTime = ""

        fun closeEntry() {
            if (curStart < 0) return
            out += LogEntry(
                id = "${file.name}#$curStart",
                level = curLevel,
                module = module,
                date = date,
                time = curTime,
                tag = curTag,
                message = buf.toString(),
                file = file,
                start = curStart,
                end = curEnd
            )
            curStart = -1L
            curEnd = -1L
            buf.setLength(0)
        }

        var pos = 0
        while (pos < bytes.size) {
            // 找行尾 \n：一趟扫描，pos 始终前移
            var nl = pos
            while (nl < bytes.size && bytes[nl] != '\n'.code.toByte()) nl++
            val hasNl = nl < bytes.size
            var contentEnd = nl
            if (contentEnd > pos && bytes[contentEnd - 1] == '\r'.code.toByte()) contentEnd--
            val line = String(bytes, pos, contentEnd - pos, Charsets.UTF_8)
            val lineStart = pos.toLong()
            val lineEnd = (if (hasNl) nl + 1 else nl).toLong()

            if (line.isEmpty() && curStart < 0) {
                // 空文件或前导空行：不产生空条目
                pos = if (hasNl) nl + 1 else nl
                continue
            }

            val m = HEADER.matchEntire(line)
            if (m != null) {
                closeEntry()
                curStart = lineStart
                curTime = m.groupValues[1]
                curLevel = m.groupValues[2]
                curTag = m.groupValues[3]
                buf.append(m.groupValues[4])
            } else if (curStart < 0) {
                curStart = lineStart
                curLevel = LogEntry.LEVEL_UNKNOWN
                curTag = "?"
                curTime = ""
                buf.append(line)
            } else {
                buf.append('\n').append(line)
            }
            curEnd = lineEnd
            pos = if (hasNl) nl + 1 else nl
        }
        closeEntry()
        return out
    }

    /** 去掉 `[start, end)` 区间，返回新字节数组（越界或区间为空时原样返回）。 */
    fun removeRange(bytes: ByteArray, start: Long, end: Long): ByteArray {
        if (start < 0 || end > bytes.size || start >= end) return bytes
        val s = start.toInt()
        val e = end.toInt()
        val out = ByteArray(bytes.size - (e - s))
        System.arraycopy(bytes, 0, out, 0, s)
        System.arraycopy(bytes, e, out, s, bytes.size - e)
        return out
    }

    /**
     * 指纹校验：`[entry.start]` 处那行是否仍是同一条日志。
     *
     * 删除前必查：期间若发生过裁剪/轮转，同一偏移可能已换了内容——宁可删失败，
     * 也不能删错别人的日志。
     */
    fun matchesEntryAt(bytes: ByteArray, entry: LogEntry): Boolean {
        if (entry.start < 0 || entry.start >= bytes.size) return false
        val s = entry.start.toInt()
        var nl = s
        while (nl < bytes.size && bytes[nl] != '\n'.code.toByte()) nl++
        var contentEnd = nl
        if (contentEnd > s && bytes[contentEnd - 1] == '\r'.code.toByte()) contentEnd--
        val line = String(bytes, s, contentEnd - s, Charsets.UTF_8)
        if (entry.level == LogEntry.LEVEL_UNKNOWN) {
            return line == entry.message.lineSequence().first()
        }
        val m = HEADER.matchEntire(line) ?: return false
        return m.groupValues[1] == entry.time &&
            m.groupValues[2] == entry.level &&
            m.groupValues[3] == entry.tag &&
            m.groupValues[4] == entry.message.lineSequence().first()
    }
}
