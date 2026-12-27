package com.mobileagent.device

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicLong

/** 通过 Shizuku 绑定 [ShellUserService]，以 shell/root 身份执行命令。 */
class ShizukuShell(private val context: Context) : ShellExecutor {

    override fun isReady(): Boolean = ShizukuSupport.granted()

    @Volatile
    private var remote: IBinder? = null

    @Volatile
    private var bound = false

    private val lock = Object()
    private val bindGeneration = AtomicLong(0L)
    @Volatile
    private var activeBindGeneration = 0L

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            synchronized(lock) {
                // 仅接受与当前绑定代次匹配且存活的 binder，并挂载死亡监听及时清理陈旧句柄
                if (bound && activeBindGeneration == bindGeneration.get() && binder != null && binder.pingBinder()) {
                    remote = binder
                    runCatching {
                        binder.linkToDeath(
                            IBinder.DeathRecipient {
                                synchronized(lock) {
                                    if (remote === binder) {
                                        remote = null
                                        bound = false
                                        lock.notifyAll()
                                    }
                                }
                            },
                            0
                        )
                    }
                }
                lock.notifyAll()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            synchronized(lock) {
                remote = null
                // 服务已断：允许下次调用重新绑定，否则本实例会永久停留在“断开且不再重连”的状态
                bound = false
                lock.notifyAll()
            }
        }

        override fun onBindingDied(name: ComponentName?) {
            synchronized(lock) {
                // binder 死亡（Shizuku 进程被杀）同样要走“重新绑定”路径，
                // 否则之后每次调用都只会白等超时，只能杀进程恢复
                remote = null
                bound = false
                lock.notifyAll()
            }
        }
    }

    override suspend fun exec(command: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        runCatching {
            if (!ensureBound()) return@runCatching -1 to "Shizuku 用户服务未连接（请确认已授权）"
            val raw = transact(command)
            val code = raw.lineSequence().firstOrNull()
                ?.removePrefix("exit=")?.trim()?.toIntOrNull() ?: -1
            code to raw.substringAfter('\n', "")
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
        }.getOrElse { -1 to (it.message ?: "Shizuku 执行失败") }
    }

    private fun transact(command: String): String {
        val binder = remote ?: throw IllegalStateException("Shizuku 用户服务已断开")
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(ShellProtocol.DESCRIPTOR)
            data.writeString(command)
            binder.transact(ShellProtocol.TRANSACTION_EXEC, data, reply, 0)
            reply.readException()
            reply.readString().orEmpty()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    /**
     * 确保已绑定并连上。判定 + 绑定 + 等待整段在锁内完成：
     * 拆开的话两个协程会同时看到 bound=false，各自发起一次 bindUserService（重复绑定）。
     * 等待用 while 循环：wait() 可能被虚假唤醒，单次 wait 会提前返回“未连接”。
     */
    private fun ensureBound(): Boolean = synchronized(lock) {
        if (remote != null) return true
        if (!bound) {
            val gen = bindGeneration.incrementAndGet()
            activeBindGeneration = gen
            bound = runCatching {
                val args = Shizuku.UserServiceArgs(
                    ComponentName(context.packageName, ShellUserService::class.java.name)
                ).daemon(false).processNameSuffix("shell").debuggable(false).version(1)
                Shizuku.bindUserService(args, connection)
                true
            }.getOrDefault(false)
            if (!bound) return false
        }
        val myGen = activeBindGeneration
        val deadline = System.currentTimeMillis() + BIND_TIMEOUT_MS
        while (remote == null && bindGeneration.get() == myGen) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0L) break
            try {
                lock.wait(remaining)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        val connected = remote != null && bindGeneration.get() == myGen
        // 本轮没连上（用户拒绝 / Shizuku 重启 / 服务崩了）：仅当仍属本代次时复位 bound，
        // 避免覆盖并发新绑定的 bound=true 状态。
        if (!connected && activeBindGeneration == myGen && bindGeneration.get() == myGen) {
            bound = false
        }
        connected
    }

    /** 主动解绑：退出或切换通道时调用，避免绑定泄漏；避免在主线程被 ensureBound() 的 5s 锁等待阻塞。 */
    fun release() {
        val releaseGen = bindGeneration.incrementAndGet()
        bound = false
        remote = null
        val doUnbind = {
            synchronized(lock) {
                if (bindGeneration.get() != releaseGen) return@synchronized
                bound = false
                remote = null
                lock.notifyAll()
                runCatching {
                    Shizuku.unbindUserService(
                        Shizuku.UserServiceArgs(
                            ComponentName(context.packageName, ShellUserService::class.java.name)
                        ).daemon(false).processNameSuffix("shell").debuggable(false).version(1),
                        connection,
                        true
                    )
                }
            }
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            Thread { doUnbind() }.apply {
                isDaemon = true
                name = "shizuku-unbind"
                start()
            }
        } else {
            doUnbind()
        }
    }

    private companion object {
        const val BIND_TIMEOUT_MS = 5_000L
    }
}
