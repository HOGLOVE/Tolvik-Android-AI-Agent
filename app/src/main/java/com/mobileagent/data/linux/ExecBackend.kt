package com.mobileagent.data.linux

import java.io.File

/**
 * 一次命令执行的结果。
 *
 * [output] 已由后端按上限截断；[exitCode] < 0 表示超时或进程起不来（与 [LinuxRunner.Result] 语义一致）。
 */
data class ExecResult(val output: String, val exitCode: Int)

/**
 * 命令执行后端：上层（[com.mobileagent.agent.tools.ShellTool]、[TerminalSessions]、设置页）
 * 只依赖这个接口，不再直接碰 [LinuxEnvironment] / [LinuxRunner]。
 *
 * 现在唯一实现是 [ProotBackend]（内置 proot + Alpine rootfs）。将来接 Termux / SSH / Shizuku
 * 时只加一个实现类，UI 与工具层不动。
 */
interface ExecBackend {

    /** 环境是否已就绪（可执行文件与 rootfs 都在位）。同步、可频繁调用。 */
    fun isReady(): Boolean

    /** 首次使用前确保环境可用（释放二进制 / 解压 rootfs）。已就绪时应快速返回。 */
    suspend fun ensureReady(onProgress: (String) -> Unit = {}): Result<Unit>

    /**
     * 执行一条命令并等待结束。
     *
     * @param command   要执行的命令
     * @param workspace 宿主机上要挂到容器 `/workspace` 的目录；null = 不挂
     * @param cwd       容器内工作目录
     * @param timeoutSec 超时秒数，到点强制终止
     * @param storageRoot 要挂到容器 `/sdcard` 的共享存储根；null = 不挂
     *
     * [workspace] / [storageRoot] 是「本机目录挂载」概念，远程后端（SSH 等）可以忽略。
     */
    suspend fun run(
        command: String,
        workspace: File? = null,
        cwd: String = "/workspace",
        timeoutSec: Long = 120,
        storageRoot: String? = null
    ): ExecResult

    /**
     * 起一个常驻 shell（命令从 stdin 逐行写入）。
     * 不支持常驻会话的后端返回 null，调用方会退化成系统 `/system/bin/sh`。
     */
    fun startShell(workspace: File?, cwd: String, storageRoot: String? = null): Process?

    /** 常驻会话是否挂在真 PTY 上（proot 靠 rootfs 里的 util-linux `script` 实现）。 */
    fun supportsPty(): Boolean

    /** 可挂载的共享存储根（无权限或无此概念时为 null）。 */
    fun storageRoot(): String? = null

    /**
     * 本次执行要注入容器的凭据（见 [ContainerCredential]）。
     *
     * 默认不注入；实现类从「当前已登录的账号」取，返回空列表即等于关闭。
     * 这是**通用能力**入口：宿主不知道也不判断具体服务，新增服务只改装配处，不改执行层。
     * 同步、无副作用，可每次执行都调。
     */
    fun credentials(): List<ContainerCredential> = emptyList()
}

/**
 * proot 后端才有的管理能力：设置页的「初始化 / 重置 / 兼容模式 / 体积」只在它上面出现。
 * 换成远程后端时这些入口没有意义，UI 应隐藏（见 `ManageableBackend` 的判空用法）。
 */
interface ManageableBackend : ExecBackend {

    /** 环境占用空间（host 二进制 + rootfs）。 */
    fun sizeBytes(): Long

    /** 删除 rootfs，回到未初始化状态。 */
    suspend fun reset(): Result<Unit>

    /** 容器兼容模式开关的当前值（同步读，见 [com.mobileagent.data.prefs.LinuxCompatStore]）。 */
    fun compatModeEnabled(): Boolean

    /** 写兼容模式开关；立即落盘，新开的终端与命令即生效。 */
    fun setCompatMode(enabled: Boolean)

    /** 兼容 shim 是否已释放到 rootfs 固定路径。 */
    fun isCompatShimReady(): Boolean

    /** 释放兼容 shim（幂等）；失败只记日志、不抛。返回是否可用。 */
    fun ensureCompatShim(): Boolean
}
