package com.mobileagent

import android.content.Context
import com.mobileagent.data.linux.ContainerCredential
import com.mobileagent.data.linux.ExecBackend
import com.mobileagent.data.linux.LinuxCredentialHelper
import com.mobileagent.data.linux.LinuxEnvironment
import com.mobileagent.data.linux.ManageableBackend
import com.mobileagent.data.linux.ProotBackend
import com.mobileagent.data.linux.TerminalNotices
import com.mobileagent.data.linux.TerminalSessions
import com.mobileagent.device.DeviceControllerProvider
import com.mobileagent.device.DeviceRecorder
import com.mobileagent.model.AppSettings
import kotlinx.coroutines.CoroutineScope
import java.io.File

/**
 * 设备 / 终端 / 命令执行后端装配（第 4 阶段从 [ServiceLocator] 拆出）。
 *
 * 所有跨模块依赖以 lambda 注入，保持原有 `by lazy` 惰性构造和实时读取语义。
 */
internal class DeviceModule(
    private val context: Context,
    private val appScope: CoroutineScope,
    /** 最近一次读到的设置（工具 provider 无法挂起，需要同步读到「优先 Root」这类开关）。 */
    private val cachedSettings: () -> AppSettings,
    /** 已登录的 GitHub token；空串表示未登录。 */
    private val githubToken: () -> String,
    /** 内置工作区目录，同时作为终端与 run_shell 的固定工作目录。 */
    private val workspaceRoot: () -> File,
    /** 终端 / proot 的 `/workspace` 该挂哪个目录。 */
    private val workspaceDirectoryForTerminal: () -> File
) {
    /**
     * 命令执行后端。上层（ShellTool / TerminalSessions / 设置页）只认 [ExecBackend]，
     * [LinuxEnvironment] 与 [LinuxRunner] 退为实现细节，换 Termux / SSH 时只换这一行。
     *
     * 凭据源也在这里装配：`githubToken()` 是「已登录账号」的既有出口（与 http_fetch 的
     * auth=github 共用同一个 token）。执行层不认识 GitHub，只拿到一条
     * [ContainerCredential]；换别的服务时在这里多拼一条即可。
     */
    private val prootBackend by lazy {
        ProotBackend(
            env = LinuxEnvironment(context),
            credentialSource = {
                val token = githubToken()
                if (token.isEmpty()) emptyList()
                else listOf(ContainerCredential(LinuxCredentialHelper.TOKEN_ENV, token))
            },
            // 设置页开关：关闭后容器不再挂载宿主 /sdcard（默认开，向后兼容）。
            mountSdcard = { cachedSettings().mountSdcard }
        )
    }

    val execBackend: ExecBackend get() = prootBackend

    /** 设置页要管理的能力集（初始化/重置/兼容模式/体积）；当前唯一实现就是 proot。 */
    val manageableBackend: ManageableBackend get() = prootBackend

    /** 终端会话（多标签常驻 shell，离开页面不销毁）。 */
    val terminalSessions by lazy {
        TerminalSessions(
            scope = appScope,
            notices = TerminalNotices(
                prompt = "$",
                dead = context.getString(R.string.term_session_dead),
                interruptMark = "^C",
                restarted = context.getString(R.string.term_session_restarted),
                exitCode = context.getString(R.string.term_exit_code),
                writeFailed = context.getString(R.string.term_write_failed),
                workspaceSwitched = context.getString(R.string.term_workspace_switched)
            ),
            backend = { execBackend },
            workspaceDir = { workspaceDirectoryForTerminal() },
            storageRoot = { execBackend.storageRoot() },
            initialCwd = { if (execBackend.isReady()) "/workspace" else workspaceRoot().absolutePath }
        )
    }

    /** 设备操作录制器（内存态，供 device 工具录制/回放）。 */
    val deviceRecorder by lazy { DeviceRecorder() }

    /** 设备操作通道（Root/Shizuku/无障碍）。 */
    val deviceControllerProvider by lazy {
        DeviceControllerProvider(
            context,
            File(workspaceRoot(), "screenshots"),
            rootPreferred = { cachedSettings().rootChannel }
        )
    }
}
