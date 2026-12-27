package com.mobileagent.data.linux

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 执行后端抽象层的接缝测试：终端只认 [ExecBackend]，不再直接碰 [LinuxEnvironment]。
 *
 * 这里用假后端而不是假 LinuxEnvironment——后者构造要真实 `Context.filesDir`，
 * 本模块单测没有 Robolectric，构造不出来（也不值得为此改它的签名）。
 */
class TerminalSessionsBackendTest {

    private val scope = CoroutineScope(Dispatchers.IO + Job())

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun linuxReadyFollowsBackend() {
        assertTrue(sessions(FakeBackend(ready = true)).linuxReady())
        assertFalse(sessions(FakeBackend(ready = false)).linuxReady())
    }

    /**
     * PTY 提示的判定与抽接口前一致：`isReady() && supportsPty()`。
     * 少了前半个条件，环境没就绪时界面会误报「vim/top 可用」。
     */
    @Test
    fun ptyReadyRequiresReadyAndPtySupport() {
        assertTrue(sessions(FakeBackend(ready = true, pty = true)).ptyReady())
        assertFalse(sessions(FakeBackend(ready = true, pty = false)).ptyReady())
        assertFalse(sessions(FakeBackend(ready = false, pty = true)).ptyReady())
    }

    @Test
    fun startShellNotCalledWhenBackendNotReady() {
        val backend = FakeBackend(ready = false)
        val sut = sessions(backend, workspace = File("/tmp/tolvik-test-workspace"))

        // 后端未就绪时应退回系统 sh（此处起不来 → 会话直接标记 dead），而不是去调后端的 startShell
        val session = sut.create()

        assertFalse(backend.startShellCalled)
        assertFalse(session.alive)
    }

    /**
     * 切换工作区后必须重建会话：proot 的 `-b` 绑定只在进程启动时生效，
     * 不重建的话终端 `/workspace` 会一直指向切换前的目录。
     */
    @Test
    fun restartAllRebuildsEverySessionWithCurrentWorkspaceDir() {
        var workspace: File? = File("/tmp/ws-a")
        val backend = FakeBackend(ready = true)
        val sut = TerminalSessions(
            scope = scope,
            notices = TerminalNotices(),
            backend = { backend },
            workspaceDir = { workspace },
            storageRoot = { null },
            initialCwd = { "/workspace" }
        )
        sut.create()
        sut.create()
        backend.startShellCalls.clear()

        workspace = File("/tmp/ws-b")
        sut.restartAll()

        // 每个会话按新目录各起一次（旧的两个会话各重建一次）
        assertEquals(listOf("/tmp/ws-b", "/tmp/ws-b"), backend.startShellCalls.map { it.first?.path })
        assertTrue(sut.sessions.value.size == 2)
    }

    /** 没有会话时不必重建（启动阶段的 StateFlow 初始值会走到这条路径）。 */
    @Test
    fun restartAllDoesNothingWithoutSessions() {
        val backend = FakeBackend(ready = true)
        val sut = sessions(backend)

        sut.restartAll()

        assertTrue(backend.startShellCalls.isEmpty())
    }

    private fun sessions(
        backend: ExecBackend,
        workspace: File? = null
    ) = TerminalSessions(
        scope = scope,
        notices = TerminalNotices(),
        backend = { backend },
        workspaceDir = { workspace },
        storageRoot = { null },
        initialCwd = { "/workspace" }
    )

    private class FakeBackend(
        private val ready: Boolean,
        private val pty: Boolean = false
    ) : ExecBackend {
        var startShellCalled = false
            private set

        /** 每次 startShell 的入参，供「是否跟随新工作区」断言。 */
        val startShellCalls = mutableListOf<Pair<File?, String>>()

        override fun isReady(): Boolean = ready

        override suspend fun ensureReady(onProgress: (String) -> Unit): Result<Unit> = Result.success(Unit)

        override suspend fun run(
            command: String,
            workspace: File?,
            cwd: String,
            timeoutSec: Long,
            storageRoot: String?
        ): ExecResult = ExecResult("", 0)

        override fun startShell(workspace: File?, cwd: String, storageRoot: String?): Process? {
            startShellCalled = true
            startShellCalls += workspace to cwd
            return null
        }

        override fun supportsPty(): Boolean = pty
    }
}
