package com.mobileagent.data.linux

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * 终端会话管理：多标签、进程与缓冲都在这里，离开终端页也不销毁。
 *
 * 有 Linux 环境时用 proot + Alpine 的常驻 `/bin/sh`；否则退化为 `/system/bin/sh`
 * （两者走同一套标记协议）。
 */
class TerminalSessions(
    private val scope: CoroutineScope,
    private val notices: TerminalNotices,
    private val backend: () -> ExecBackend,
    private val workspaceDir: () -> File?,
    private val storageRoot: () -> String?,
    private val initialCwd: () -> String
) {

    private val _sessions = MutableStateFlow<List<TerminalSession>>(emptyList())
    val sessions: StateFlow<List<TerminalSession>> = _sessions.asStateFlow()

    private val _activeId = MutableStateFlow<Long?>(null)
    val activeId: StateFlow<Long?> = _activeId.asStateFlow()

    private val lock = Any()
    private var nextId = 1L

    /** 进入终端页时调用：没有会话就建一个（原子幂等，避免并发创建重复会话）。 */
    fun ensureSession(): TerminalSession {
        var createdNew: TerminalSession? = null
        val session = synchronized(lock) {
            _sessions.value.firstOrNull()?.let { existing ->
                if (_activeId.value == null) _activeId.value = existing.id
                existing
            } ?: run {
                val id = nextId++
                TerminalSession(
                    id = id,
                    index = id.toInt(),
                    notices = notices,
                    scope = scope,
                    shellFactory = { cwd -> startShellProcess(cwd) }
                ).also { created ->
                    _sessions.value = _sessions.value + created
                    _activeId.value = id
                    createdNew = created
                }
            }
        }
        createdNew?.start(initialCwd())
        return session
    }

    fun create(): TerminalSession {
        val session = synchronized(lock) {
            val id = nextId++
            TerminalSession(
                id = id,
                index = id.toInt(),
                notices = notices,
                scope = scope,
                shellFactory = { cwd -> startShellProcess(cwd) }
            ).also { created ->
                _sessions.value = _sessions.value + created
                _activeId.value = id
            }
        }
        session.start(initialCwd())
        return session
    }

    fun select(id: Long) {
        synchronized(lock) { _activeId.value = id }
    }

    /**
     * 工作区切换后重建所有常驻会话。
     *
     * proot 的 `-b` 绑定只在进程启动时生效，已开的 shell 仍指向旧目录：
     * 不重建的话，用户在应用里切了工作区、到终端敲 `ls` 看到的还是上一个目录的内容。
     * 代价与 [TerminalSession.interrupt] 一致——各会话里 `export` 的环境变量会丢。
     */
    fun restartAll() {
        val current = synchronized(lock) { _sessions.value }
        if (current.isEmpty()) return
        current.forEach { session ->
            session.close()
            val stillTracked = synchronized(lock) { _sessions.value.any { it.id == session.id } }
            if (!stillTracked) return@forEach
            session.start(initialCwd())
            val stillTrackedAfterStart = synchronized(lock) { _sessions.value.any { it.id == session.id } }
            if (!stillTrackedAfterStart) {
                session.close()
                return@forEach
            }
            session.appendNotice(notices.workspaceSwitched)
        }
    }

    fun active(): TerminalSession? = synchronized(lock) {
        _sessions.value.firstOrNull { it.id == _activeId.value } ?: _sessions.value.firstOrNull()
    }

    fun close(id: Long) {
        val target = synchronized(lock) {
            val found = _sessions.value.firstOrNull { it.id == id } ?: return
            val remaining = _sessions.value.filterNot { it.id == id }
            _sessions.value = remaining
            if (_activeId.value == id) _activeId.value = remaining.lastOrNull()?.id
            found
        }
        target.close()
    }

    fun closeAll() {
        val targets = synchronized(lock) {
            val old = _sessions.value
            _sessions.value = emptyList()
            _activeId.value = null
            old
        }
        targets.forEach { it.close() }
    }

    /** 当前环境下是否有真实 Linux（用于界面提示）。 */
    fun linuxReady(): Boolean = backend().isReady()

    /**
     * 当前 Linux 环境的常驻会话是否挂在真 PTY 上（proot 后端看 rootfs 里有没有 util-linux 的 `script`）。
     * 界面据此提示「vim/top 可用」或「无 PTY，交互式程序受限」。
     */
    fun ptyReady(): Boolean {
        val exec = backend()
        return exec.isReady() && exec.supportsPty()
    }

    private fun startShellProcess(cwd: String): Process? {
        val exec = backend()
        if (exec.isReady()) {
            return exec.startShell(workspaceDir(), cwd, storageRoot())
        }
        val dir = workspaceDir() ?: return null
        return runCatching {
            ProcessBuilder("/system/bin/sh", "-i")
                .directory(dir)
                .redirectErrorStream(true)
                .start()
        }.getOrNull()
    }
}
