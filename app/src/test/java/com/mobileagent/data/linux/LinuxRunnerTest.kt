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
        val args = LinuxRunner.buildArgs(
            loader = "l",
            libDir = "d",
            proot = "p",
            rootfs = "r",
            workspace = null,
            storageRoot = null,
            cwd = "/root",
            command = "nc -l -p 12345",
            ldPreload = LinuxShim.CONTAINER_PATH
        )
        val envIdx = args.indexOf("/usr/bin/env")
        val shIdx = args.indexOf("/bin/sh")
        val ldIdx = args.indexOf("LD_PRELOAD=${LinuxShim.CONTAINER_PATH}")
        assertTrue("LD_PRELOAD 没被注入", ldIdx > envIdx)
        // 必须落在 env -i 之后、/bin/sh 之前：放宿主环境里会被 env -i 清掉
        assertTrue("LD_PRELOAD 位置不对：$ldIdx vs /bin/sh $shIdx", ldIdx < shIdx)
        assertEquals("-c", args[args.size - 2])
        assertEquals("nc -l -p 12345", args.last())
    }

    @Test
    fun omitsLdPreloadByDefault() {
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
        assertTrue(args.none { it.startsWith("LD_PRELOAD=") })
    }

    @Test
    fun shellArgsCarryLdPreloadToo() {
        val args = LinuxRunner.buildShellArgs(
            loader = "l",
            libDir = "d",
            proot = "p",
            rootfs = "r",
            workspace = null,
            storageRoot = null,
            cwd = "/root",
            ldPreload = LinuxShim.CONTAINER_PATH
        )
        assertTrue(args.contains("LD_PRELOAD=${LinuxShim.CONTAINER_PATH}"))
        assertEquals("/bin/sh", args.last())
    }

    @Test
    fun injectsCredentialsAfterEnvCleared() {
        val args = LinuxRunner.buildArgs(
            loader = "l",
            libDir = "d",
            proot = "p",
            rootfs = "r",
            workspace = null,
            storageRoot = null,
            cwd = "/root",
            command = "git push",
            credentials = listOf(
                ContainerCredential(LinuxCredentialHelper.TOKEN_ENV, "tok_abc"),
                ContainerCredential("GIT_ASKPASS", LinuxCredentialHelper.CONTAINER_PATH)
            )
        )
        val envIdx = args.indexOf("/usr/bin/env")
        val tokenIdx = args.indexOf("${LinuxCredentialHelper.TOKEN_ENV}=tok_abc")
        val askpassIdx = args.indexOf("GIT_ASKPASS=${LinuxCredentialHelper.CONTAINER_PATH}")
        val shIdx = args.indexOf("/bin/sh")
        assertTrue("token 没被注入", tokenIdx > envIdx)
        assertTrue("askpass 没被注入", askpassIdx > envIdx)
        // 必须都在 env -i 之后、命令之前，否则会被清掉或漏传
        assertTrue("token 位置不对：$tokenIdx vs /bin/sh $shIdx", tokenIdx < shIdx)
        assertTrue("askpass 位置不对：$askpassIdx vs /bin/sh $shIdx", askpassIdx < shIdx)
        assertEquals("git push", args.last())
    }

    @Test
    fun omitsCredentialsByDefault() {
        // 不传 credentials 时行为与加这个能力之前完全一致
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
        assertTrue(args.none { it.startsWith("GIT_ASKPASS=") })
        assertTrue(args.none { it.contains("TOLVIK_GIT_TOKEN") })
    }

    @Test
    fun dropsInvalidCredentialsInsteadOfInjectingThem() {
        // 非法变量名会让 env -i 把它当成要执行的命令，必须在拼参数前就被滤掉
        val args = LinuxRunner.buildArgs(
            loader = "l",
            libDir = "d",
            proot = "p",
            rootfs = "r",
            workspace = null,
            storageRoot = null,
            cwd = "/root",
            command = "ls",
            credentials = listOf(
                ContainerCredential("BAD NAME", "v"),
                ContainerCredential("EMPTY", ""),
                ContainerCredential("GOOD", "ok")
            )
        )
        assertTrue(args.contains("GOOD=ok"))
        assertTrue(args.none { it.startsWith("BAD NAME=") })
        assertTrue(args.none { it.startsWith("EMPTY=") })
    }

    @Test
    fun shellArgsCarryCredentialsToo() {
        // 终端页起的常驻会话同样要能免输，不能只在 run() 路径注入
        val args = LinuxRunner.buildShellArgs(
            loader = "l",
            libDir = "d",
            proot = "p",
            rootfs = "r",
            workspace = null,
            storageRoot = null,
            cwd = "/root",
            credentials = listOf(ContainerCredential(LinuxCredentialHelper.TOKEN_ENV, "tok"))
        )
        assertTrue(args.contains("${LinuxCredentialHelper.TOKEN_ENV}=tok"))
        assertEquals("/bin/sh", args.last())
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
