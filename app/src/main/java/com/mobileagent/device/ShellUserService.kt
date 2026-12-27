package com.mobileagent.device

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import java.util.concurrent.atomic.AtomicReference

/**
 * 由 Shizuku 在 shell/root 进程里启动的用户服务：在此执行命令即等于拿到 ADB 级权限。
 * 返回值首行为 `exit=<code>`，其后是合并的 stdout/stderr。
 */
class ShellUserService : Service() {

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != ShellProtocol.TRANSACTION_EXEC) {
                return super.onTransact(code, data, reply, flags)
            }
            data.enforceInterface(ShellProtocol.DESCRIPTOR)
            val callingUid = Binder.getCallingUid()
            val selfUid = android.os.Process.myUid()
            val appUid = runCatching { applicationInfo?.uid }.getOrNull()
            if (callingUid != 0 && callingUid != 2000 && callingUid != selfUid && callingUid != appUid) {
                throw SecurityException("Unauthorized ShellUserService caller uid=$callingUid")
            }
            val result = runShell(data.readString().orEmpty())
            reply?.writeNoException()
            reply?.writeString(result)
            return true
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    private fun runShell(command: String): String = runCatching {
        val process = ProcessBuilder("sh", "-c", command)
            .redirectErrorStream(true)
            .start()
        process.outputStream.close()
        val output = AtomicReference("")
        val reader = Thread({
            output.set(
                runCatching { readStreamBounded(process.inputStream, MAX_SHELL_OUTPUT_CHARS) }
                    .getOrDefault("")
            )
        }, "shizuku-shell-read").apply {
            isDaemon = true
            start()
        }
        val finished = try {
            process.waitFor(COMMAND_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            process.destroyForcibly()
            runCatching { process.inputStream.close() }
            runCatching { reader.join(500) }
            Thread.currentThread().interrupt()
            return@runCatching "exit=-1\n命令已取消"
        }
        if (!finished) {
            process.destroyForcibly()
            runCatching { process.inputStream.close() }
            reader.join(1_000)
            return@runCatching "exit=-1\n命令超时（>${COMMAND_TIMEOUT_SECONDS}s）\n${output.get()}"
        }
        try {
            reader.join(2_000)
        } catch (e: InterruptedException) {
            runCatching { process.inputStream.close() }
            Thread.currentThread().interrupt()
            return@runCatching "exit=-1\n命令已取消"
        }
        "exit=${process.exitValue()}\n${output.get()}"
    }.getOrElse { "exit=-1\n${it.message ?: "执行失败"}" }

    private companion object {
        const val COMMAND_TIMEOUT_SECONDS = 30L
        /** Binder 事务缓冲区进程共享 1 MB 上限：64K 字符（约 128 KB UTF-16）避免 TransactionTooLargeException。 */
        const val MAX_SHELL_OUTPUT_CHARS = 64 * 1024
    }
}
