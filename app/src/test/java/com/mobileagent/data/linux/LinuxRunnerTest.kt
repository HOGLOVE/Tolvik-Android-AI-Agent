package com.mobileagent.data.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LinuxRunnerTest {

    @Test
    fun buildsProotArgsWithLoaderAndWorkspace() {
        val args = LinuxRunner.buildArgs(
            loader = "/app/rootfs/lib/ld-musl-aarch64.so.1",
            libDir = "/app/host",
            proot = "/app/host/proot",
            rootfs = "/app/rootfs",
            workspace = File("/app/workspace"),
            storageRoot = null,
            cwd = "/workspace",
            command = "apk add python3"
        )

        assertEquals("/app/rootfs/lib/ld-musl-aarch64.so.1", args[0])
        assertTrue(args.contains("--library-path"))
        assertTrue(args.contains("/app/host"))
        assertTrue(args.contains("/app/host/proot"))
        assertTrue(args.contains("-r"))
        assertTrue(args.contains("/app/rootfs"))
        assertTrue(args.contains("-0"))
        assertTrue(args.contains("/app/workspace:/workspace"))
        assertEquals("apk add python3", args.last())
        assertEquals("/bin/sh", args[args.size - 3])
        assertEquals("-c", args[args.size - 2])
    }

    @Test
    fun omitsWorkspaceBindWhenNull() {
        val args = LinuxRunner.buildArgs(
            loader = "l",
            libDir = "d",
            proot = "p",
            rootfs = "r",
            workspace = null,
            storageRoot = null,
            cwd = "/root",
            command = "ls"
        )
        assertTrue(args.none { it.contains(":/workspace") })
        assertTrue(args.none { it.contains(":/sdcard") })
    }

    @Test
    fun bindsSharedStorageAsSdCard() {
        val args = LinuxRunner.buildArgs(
            loader = "l",
            libDir = "d",
            proot = "p",
            rootfs = "r",
            workspace = null,
            storageRoot = "/storage/emulated/0",
            cwd = "/root",
            command = "ls /sdcard"
        )
        assertTrue(args.contains("/storage/emulated/0:/sdcard"))
    }

    @Test
    fun injectsLdPreloadIntoContainerEnvironment() {
        val env = LinuxRunner.containerEnv(ldPreload = LinuxShim.CONTAINER_PATH)
        assertEquals(LinuxShim.CONTAINER_PATH, env["LD_PRELOAD"])
        // 容器基础变量一个不能少（原先靠 env -i 后的 argv 赋值，现在改走 envp）
        assertEquals("/root", env["HOME"])
        assertEquals("/usr/sbin:/usr/bin:/sbin:/bin", env["PATH"])
        assertEquals("xterm", env["TERM"])
    }

    @Test
    fun omitsLdPreloadByDefault() {
        val env = LinuxRunner.containerEnv()
        assertTrue(env.none { it.key == "LD_PRELOAD" })
    }

    @Test
    fun envAssignmentsNeverReachArgv() {
        // 凭据与容器变量都经 ProcessBuilder.environment() 传，argv 里不得出现 `KEY=value`：
        // 一旦进了 argv，宿主机上 `ps` 就能读到明文 token
        val args = LinuxRunner.buildArgs(
            loader = "l",
            libDir = "d",
            proot = "p",
            rootfs = "r",
            workspace = null,
            storageRoot = null,
            cwd = "/root",
            command = "git push"
        )
        assertTrue("argv 里不得出现变量赋值：$args", args.none { it.contains('=') })
        assertTrue(args.none { it == "/usr/bin/env" })
    }

    @Test
    fun shellArgsCarryNoEnvAssignmentsEither() {
        val args = LinuxRunner.buildShellArgs(
            loader = "l",
            libDir = "d",
            proot = "p",
            rootfs = "r",
            workspace = null,
            storageRoot = null,
            cwd = "/root"
        )
        assertTrue("argv 里不得出现变量赋值：$args", args.none { it.contains('=') })
        assertEquals("/bin/sh", args.last())
    }

    @Test
    fun containerEnvCarriesCredentials() {
        val env = LinuxRunner.containerEnv(
            credentials = listOf(
                ContainerCredential(LinuxCredentialHelper.TOKEN_ENV, "tok_abc"),
                ContainerCredential("GIT_ASKPASS", LinuxCredentialHelper.CONTAINER_PATH)
            )
        )
        assertEquals("tok_abc", env[LinuxCredentialHelper.TOKEN_ENV])
        assertEquals(LinuxCredentialHelper.CONTAINER_PATH, env["GIT_ASKPASS"])
    }

    @Test
    fun omitsCredentialsByDefault() {
        // 不传 credentials 时行为与加这个能力之前完全一致
        val env = LinuxRunner.containerEnv()
        assertTrue(env.none { it.key == "GIT_ASKPASS" })
        assertTrue(env.none { it.key == LinuxCredentialHelper.TOKEN_ENV })
    }

    @Test
    fun dropsInvalidCredentialsInsteadOfInjectingThem() {
        // 非法变量名不得进入容器环境（否则容器内 sh 会把它当成命令或拼坏键值对）
        val env = LinuxRunner.containerEnv(
            credentials = listOf(
                ContainerCredential("BAD NAME", "v"),
                ContainerCredential("EMPTY", ""),
                ContainerCredential("GOOD", "ok")
            )
        )
        assertEquals("ok", env["GOOD"])
        assertTrue(env.none { it.key == "BAD NAME" })
        assertTrue(env.none { it.key == "EMPTY" })
    }

    @Test
    fun applyEnvironmentClearsInheritedHostEnvironment() {
        // 等价于 env -i：宿主（Android zygote）的变量不得漏进容器
        val pb = ProcessBuilder("/bin/sh", "-c", "true")
        pb.environment()["TOLVIK_LEAK_PROBE"] = "host"
        LinuxRunner.applyEnvironment(
            builder = pb,
            ldPreload = null,
            credentials = listOf(ContainerCredential(LinuxCredentialHelper.TOKEN_ENV, "tok")),
            prootTmpDir = "/tmp/proot"
        )
        val env = pb.environment()
        assertTrue("宿主环境未被清空", env.none { it.key == "TOLVIK_LEAK_PROBE" })
        assertEquals("/root", env["HOME"])
        assertEquals("tok", env[LinuxCredentialHelper.TOKEN_ENV])
        assertEquals("/tmp/proot", env["PROOT_TMP_DIR"])
    }

    /**
     * reader 线程边写、主线程边读（超时路径就是这么用的）。
     * 修复前用裸 StringBuilder：并发 append/toString 会读到撕裂内容或抛
     * StringIndexOutOfBoundsException。这里并发猛写 + 猛读，内容必须完整有序。
     */
    @Test
    fun outputSinkIsSafeUnderConcurrentAppendAndSnapshot() {
        val sink = OutputSink()
        val writers = 8
        val perWriter = 500
        val block = 64

        val threads = (0 until writers).map { w ->
            Thread {
                repeat(perWriter) { i ->
                    // 每块带自己的序号，读回来按序号校验顺序与完整性
                    val tag = "w$w-i$i;"
                    val buf = (tag + "x".repeat(block - tag.length)).toCharArray()
                    sink.append(buf, buf.size)
                }
            }.apply { start() }
        }
        // 写的同时在另一个线程反复快照：并发读不能崩，也不能读到半块
        val readFailures = java.util.concurrent.atomic.AtomicInteger(0)
        val reader = Thread {
            repeat(300) {
                val snap = sink.snapshot(1_000_000)
                if (snap.length % block != 0) readFailures.incrementAndGet()
            }
        }.apply { start() }

        threads.forEach { it.join() }
        reader.join()

        assertEquals("并发快照读到了不完整的块", 0, readFailures.get())

        val full = sink.snapshot(1_000_000)
        (0 until writers).forEach { w ->
            val indices = full.split("w$w-i").drop(1).map { it.substringBefore(';').toInt() }
            assertEquals("writer $w 丢了块", perWriter, indices.size)
            // 单次 append 是原子的，所以每个 writer 的序号必须严格递增
            assertEquals((0 until perWriter).toList(), indices)
        }
    }

    @Test
    fun outputSinkTruncatesToMaxChars() {
        val sink = OutputSink()
        sink.append("abcdefghij".toCharArray(), 10)

        assertEquals("abcdefghij", sink.snapshot(1_000_000))
        assertEquals("abcd", sink.snapshot(4))
        assertEquals("", sink.snapshot(0))
    }

    /**
     * 封顶排水（1.20.0）：yes 这类失控命令 120s 能吐 GB 级文本，无上限累积直接 OOM。
     * cap 之后 append 必须停止累积；snapshot 行为不变。
     */
    @Test
    fun outputSinkStopsAccumulatingAtCap() {
        val sink = OutputSink(cap = 100)
        sink.append(CharArray(250) { 'x' }, 250)
        assertEquals(100, sink.snapshot(1_000_000).length)

        // 之后继续 append 不再增长（排水线程持续读但不存）
        sink.append(CharArray(50) { 'y' }, 50)
        assertEquals(100, sink.snapshot(1_000_000).length)

        // 边界：未达 cap 时部分保留（len 推过 cap 只留到 cap 为止）
        val partial = OutputSink(cap = 10)
        partial.append("abcdef".toCharArray(), 6)
        partial.append("ghijklmnopqrst".toCharArray(), 14)
        assertEquals("abcdefghij", partial.snapshot(1_000_000))

        // 无 cap 默认不限（兼容旧调用方）
        val uncapped = OutputSink()
        uncapped.append(CharArray(500) { 'z' }, 500)
        assertEquals(500, uncapped.snapshot(1_000_000).length)
    }
}
