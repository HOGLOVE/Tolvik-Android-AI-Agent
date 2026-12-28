package com.mobileagent.data.linux

import java.io.File
import java.util.concurrent.TimeUnit

/** 在 Linux 环境里执行命令（proot + rootfs）。 */
object LinuxRunner {

    data class Result(val output: String, val exitCode: Int)

    /**
     * 用 rootfs 里的 musl loader 启动 proot（proot 是 musl 动态链接的，
     * Android 上没有 musl，故用 rootfs 自带的 loader 执行）。
     */
    fun buildArgs(
        loader: String,
        libDir: String,
        proot: String,
        rootfs: String,
        workspace: File?,
        storageRoot: String?,
        cwd: String,
        command: String?,
        /** 仅 command == null（常驻会话）时有意义：用 `script -qc sh` 包一层拿真 PTY。 */
        hasScript: Boolean = false
    ): List<String> = buildList {
        add(loader)
        add("--library-path"); add(libDir)
        add(proot)
        add("-r"); add(rootfs)
        add("-0")
        add("-w"); add(cwd)
        add("-b"); add("/dev")
        add("-b"); add("/proc")
        add("-b"); add("/sys")
        if (workspace != null) {
            require(!workspace.absolutePath.contains(':')) { "工作区路径不能包含冒号：${workspace.absolutePath}" }
            add("-b")
            add("${workspace.absolutePath}:/workspace")
        }
        if (!storageRoot.isNullOrBlank()) {
            require(!storageRoot.contains(':')) { "存储根路径不能包含冒号：$storageRoot" }
            add("-b")
            add("$storageRoot:/sdcard")
        }
        // 容器环境变量（HOME / PATH / TERM / LD_PRELOAD / 凭据）不在这里拼 argv：
        // 它们由 [containerEnv] 经 ProcessBuilder.environment() 注入，值不会出现在
        // 命令行参数里，`ps` 也就读不到凭据。详见 [containerEnv]。
        if (command != null) {
            add("/bin/sh")
            add("-c")
            add(command)
        } else if (hasScript) {
            // util-linux 的 script -q：静默模式，-c 指定要跑的命令。
            // 包一层后整个会话落在真 PTY 上，isatty() 为真。
            addAll(ptyArgs(hasScript = true) ?: listOf("/bin/sh"))
        } else {
            add("/bin/sh")
        }
    }

    /**
     * 常驻 shell 的参数：与 [buildArgs] 相同，只是结尾不接 `-c 命令`，
     * 而是直接起一个 `/bin/sh` 常驻会话（命令从 stdin 逐行写入）。
     *
     * [hasScript]：rootfs 里有 `script`（util-linux）时包一层 `script -qc sh`，
     * 让会话挂在真 PTY 上，`vim` / `top` / 进度条这类依赖 isatty 的程序才能正常工作。
     * 没有 [hasScript] 时维持现状（裸 `/bin/sh`，标记协议照旧）。
     */
    fun buildShellArgs(
        loader: String,
        libDir: String,
        proot: String,
        rootfs: String,
        workspace: File?,
        storageRoot: String?,
        cwd: String,
        hasScript: Boolean = false
    ): List<String> = buildArgs(
        loader = loader,
        libDir = libDir,
        proot = proot,
        rootfs = rootfs,
        workspace = workspace,
        storageRoot = storageRoot,
        cwd = cwd,
        command = null,
        hasScript = hasScript
    )

    /**
     * 容器内进程的环境变量表（纯函数，可单测）。
     *
     * 为什么走 ProcessBuilder.environment() 而不是 `env -i VAR=value`：
     * `env -i` 的赋值都是 argv 的一部分，宿主机上 `ps` 一读就是明文（凭据泄漏面）。
     * ProcessBuilder.environment() 经 execve 的 envp 传给子进程，不进命令行参数，
     * `ps` 只看得到命令看不到值。宿主侧先 clear() 再 putAll()，效果等同于 `env -i`：
     * Android zygote 的 ANDROID_* / BOOTCLASSPATH 等不会漏进容器。
     *
     * [ldPreload] 只在容器内路径存在（proot 重写后），宿主上的 proot 进程加载它会
     * 因文件不存在被 musl loader 忽略，不影响宿主进程。
     */
    fun containerEnv(
        ldPreload: String? = null,
        credentials: List<ContainerCredential> = emptyList()
    ): Map<String, String> = buildMap {
        put("HOME", "/root")
        if (ldPreload != null) put("LD_PRELOAD", ldPreload)
        put("PATH", "/usr/sbin:/usr/bin:/sbin:/bin")
        put("TERM", "xterm")
        // sanitize 在数据类里做，这里只负责搬运
        ContainerCredential.sanitize(credentials).forEach { put(it.envVar, it.value) }
    }

    /**
     * 把 [containerEnv] 装进 [ProcessBuilder]：先清空宿主环境（等价于 `env -i`），
     * 再写入容器变量，最后补 proot 自己需要的 PROOT_TMP_DIR。
     */
    internal fun applyEnvironment(
        builder: ProcessBuilder,
        ldPreload: String?,
        credentials: List<ContainerCredential>,
        prootTmpDir: String
    ) {
        val e = builder.environment()
        e.clear()
        e.putAll(containerEnv(ldPreload, credentials))
        e["PROOT_TMP_DIR"] = prootTmpDir
    }

    /**
     * rootfs 里是否有 `script`（util-linux 的 PTY 包装器）。
     * 只做一次文件存在判断：比跑一次 `command -v`（要起整个 proot 进程）便宜得多，
     * 而不缓存是为了让「重建 rootfs 时装上了 script」能立即生效。
     */
    internal fun hasScript(env: LinuxEnvironment): Boolean =
        File(env.rootfsDir, "usr/bin/script").isFile

    /** 启动一个常驻 shell；失败返回 null。 */
    fun startShell(
        env: LinuxEnvironment,
        workspace: File?,
        cwd: String,
        storageRoot: String? = null,
        credentials: List<ContainerCredential> = emptyList()
    ): Process? = runCatching {
        env.tmpDir.mkdirs()
        val builder = ProcessBuilder(
            buildShellArgs(
                loader = env.loaderFile.absolutePath,
                libDir = env.libDir.absolutePath,
                proot = env.prootFile.absolutePath,
                rootfs = env.rootfsDir.absolutePath,
                workspace = workspace,
                storageRoot = storageRoot,
                cwd = cwd,
                hasScript = hasScript(env)
            )
        ).redirectErrorStream(true)
        applyEnvironment(builder, env.compatPreloadValue(), credentials, env.tmpDir.absolutePath)
        builder.start()
    }.getOrNull()

    fun run(
        env: LinuxEnvironment,
        workspace: File?,
        cwd: String,
        command: String,
        timeoutSeconds: Long = 120,
        storageRoot: String? = null,
        credentials: List<ContainerCredential> = emptyList()
    ): Result {
        val args = buildArgs(
            loader = env.loaderFile.absolutePath,
            libDir = env.libDir.absolutePath,
            proot = env.prootFile.absolutePath,
            rootfs = env.rootfsDir.absolutePath,
            workspace = workspace,
            storageRoot = storageRoot,
            cwd = cwd,
            command = command
        )
        return try {
            env.tmpDir.mkdirs()
            val builder = ProcessBuilder(args).redirectErrorStream(true)
            // proot 需要可写的临时目录（默认 /tmp 在 Android 上不可写）
            applyEnvironment(builder, env.compatPreloadValue(), credentials, env.tmpDir.absolutePath)
            val process = builder.start()
            try {
                runCatching { process.outputStream.close() }
                // 封顶 = 结果上限 + 余量（超时前缀等），排水线程超过后只读不存，防 OOM
                val sink = OutputSink(cap = MAX_CHARS + 4_096)
                val reader = Thread {
                    // 进程被 destroyForcibly()/关闭时会抛 InterruptedIOException（"read interrupted by close()"），
                    // 这是正常终止路径，必须吞掉，否则后台线程未捕获异常会导致 App 闪退
                    runCatching {
                        process.inputStream.bufferedReader().use { stream ->
                            val buf = CharArray(8 * 1024)
                            while (true) {
                                val n = stream.read(buf)
                                if (n < 0) break
                                sink.append(buf, n)
                            }
                        }
                    }
                }.apply {
                    isDaemon = true
                    name = "linux-runner-reader"
                    start()
                }

                val finished = try {
                    process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
                } catch (e: InterruptedException) {
                    process.destroyForcibly()
                    runCatching { process.inputStream.close() }
                    runCatching { reader.join(500) }
                    Thread.currentThread().interrupt()
                    return Result("[已取消]", -1)
                }
                if (!finished) {
                    process.destroyForcibly()
                    // 关掉输出流让阻塞中的 read() 立刻返回，reader 线程才能真正退出
                    runCatching { process.inputStream.close() }
                    reader.join(1000)
                    return Result("[超时 ${timeoutSeconds}s，已终止]\n" + sink.snapshot(MAX_CHARS), -1)
                }
                // 进程已退出时管道通常立刻 EOF；但子进程把 fd 交给后台孙进程时会一直阻塞，
                // 无参 join() 能让整次工具调用永久挂住，所以统一给上限，超时就按已收到的内容返回。
                try {
                    reader.join(READER_JOIN_MS)
                } catch (e: InterruptedException) {
                    runCatching { process.inputStream.close() }
                    Thread.currentThread().interrupt()
                    return Result("[已取消]", -1)
                }
                if (reader.isAlive) {
                    runCatching { process.inputStream.close() }
                    reader.join(500)
                }
                Result(sink.snapshot(MAX_CHARS), process.exitValue())
            } finally {
                if (process.isAlive) {
                    runCatching { process.destroyForcibly() }
                    runCatching { process.inputStream.close() }
                }
            }
        } catch (e: Exception) {
            Result("执行失败: ${e.message ?: e::class.simpleName}", -1)
        }
    }

    private const val MAX_CHARS = 200_000

    /**
     * 收尾等 reader 线程的上限。
     *
     * 进程退出后管道通常立刻 EOF；但命令若把 fd 交给了后台孙进程（`... &`），
     * `read()` 会一直等到那个孙进程关掉 fd，无参 `join()` 会让整个调用永久挂住。
     * 超时后按已收到的内容返回，比挂死可接受。
     */
    private const val READER_JOIN_MS = 2_000L
}

/**
 * 跨线程收集进程输出：reader 线程 [append]、主线程 [snapshot]。
 * StringBuilder 并发读写会得到撕裂内容甚至抛 StringIndexOutOfBoundsException，
 * 所以两边都过同一把锁；拆出来是为了能单测（真实进程在单测里起不来）。
 */
internal class OutputSink(
    /** 累积上限：超过后继续读但不继续存（排水不阻塞进程，内存不爆）。默认不限（老测试/小流量场景）。 */
    private val cap: Int = Int.MAX_VALUE
) {
    private val buffer = StringBuilder()
    private val lock = Any()

    /** [len] 为本次实际读到的字符数。 */
    fun append(chars: CharArray, len: Int) {
        if (len <= 0) return
        synchronized(lock) {
            if (buffer.length >= cap) return
            buffer.append(chars, 0, minOf(len, cap - buffer.length))
        }
    }

    /** 取当前快照并截到 [maxChars]：不能反向依赖 buffer 的长度做越界访问。 */
    fun snapshot(maxChars: Int): String = synchronized(lock) {
        if (buffer.length <= maxChars) buffer.toString() else buffer.substring(0, maxChars)
    }
}
