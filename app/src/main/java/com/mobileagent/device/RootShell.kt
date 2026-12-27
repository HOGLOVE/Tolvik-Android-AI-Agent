package com.mobileagent.device

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

/** 以 root 身份执行命令（`su -c`），需要设备已 root 且授权。 */
class RootShell : ShellExecutor {

    override fun isReady(): Boolean = RootChannel.suLikelyAvailable()

    override suspend fun exec(command: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        try {
            val process = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            process.outputStream.close()

            // 边读边等且有界：命令输出超过管道缓冲时先 waitFor 会死锁，同时防止失控输出 OOM。
            val output = async(Dispatchers.IO) {
                readStreamBounded(process.inputStream, MAX_OUTPUT_CHARS)
            }
            val finished = try {
                // 不能用 runCatching/普通 waitFor：前者吞取消，后者阻塞不响应取消
                runInterruptible(Dispatchers.IO) { process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
            } catch (e: CancellationException) {
                runCatching { process.destroyForcibly() }
                runCatching { process.inputStream.close() }
                output.cancel()
                throw e
            }
            if (!finished) {
                runCatching { process.destroyForcibly() }
                runCatching { process.inputStream.close() }
                output.cancel()
                return@withContext -1 to "等待 root 授权超时（请确认授权弹窗已允许）"
            }
            val text = withTimeoutOrNull(OUTPUT_JOIN_MS) { output.await() } ?: run {
                runCatching { process.inputStream.close() }
                output.cancel()
                ""
            }
            process.exitValue() to text
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            -1 to (e.message ?: "Root 执行失败")
        }
    }

    private companion object {
        const val TIMEOUT_SECONDS = 30L
        const val MAX_OUTPUT_CHARS = 1024 * 1024
        const val OUTPUT_JOIN_MS = 2_000L
    }
}

internal fun readStreamBounded(input: java.io.InputStream, maxChars: Int): String {
    val sb = StringBuilder()
    var truncated = false
    input.bufferedReader().use { reader ->
        val buf = CharArray(8 * 1024)
        while (true) {
            val n = reader.read(buf)
            if (n < 0) break
            val room = maxChars - sb.length
            if (room > 0) {
                sb.append(buf, 0, minOf(n, room))
                if (n > room) truncated = true
            } else {
                truncated = true
            }
        }
    }
    return if (truncated) sb.append("\n...(输出已截断)").toString() else sb.toString()
}
