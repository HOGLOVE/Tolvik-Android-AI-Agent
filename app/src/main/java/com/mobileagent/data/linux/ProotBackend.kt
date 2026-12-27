package com.mobileagent.data.linux

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.File

/**
 * 内置 proot 后端：[LinuxEnvironment] + [LinuxRunner] 的薄封装。
 *
 * 刻意只做转发，不放任何新逻辑——抽接口的目的是换后端时不动上层，
 * 不是顺手优化执行语义（proot 的参数顺序、超时、输出上限都是调过的，见 `docs/patch-notes/`）。
 *
 * 唯一的例外是 [credentialSource]：它是宿主装配进来的「凭据供应函数」，
 * 这里只负责每次执行前取一次快照并透传，不判断内容、不缓存、不落盘。
 * 由函数而非固定列表注入，是为了让用户在设置页改了凭据后，下一条命令立即生效。
 */
class ProotBackend(
    private val env: LinuxEnvironment,
    /** 返回本次要注入容器的凭据；默认空 = 不注入（与加这个能力之前的行为一致）。 */
    private val credentialSource: () -> List<ContainerCredential> = { emptyList() },
    /**
     * 是否允许把宿主共享存储挂到容器 /sdcard。默认 true = 与加开关前行为一致（向后兼容）。
     * 关闭时 [storageRoot] 返回 null，LinuxRunner 就不会加 `-b ...:/sdcard` 挂载参数，
     * 容器内命令便看不到宿主相册/下载，降低提示注入下借 shell 读改用户文件的风险。
     */
    private val mountSdcard: () -> Boolean = { true }
) : ManageableBackend {

    override fun isReady(): Boolean = env.isReady()

    override suspend fun ensureReady(onProgress: (String) -> Unit): Result<Unit> =
        env.initialize(onProgress)

    override suspend fun run(
        command: String,
        workspace: File?,
        cwd: String,
        timeoutSec: Long,
        storageRoot: String?
    ): ExecResult = runInterruptible(Dispatchers.IO) {
        // LinuxRunner.run 是阻塞实现，调用方原先各自包了 Dispatchers.IO，这里统一收口
        val result = LinuxRunner.run(
            env = env,
            workspace = workspace,
            cwd = cwd,
            command = command,
            timeoutSeconds = timeoutSec,
            storageRoot = storageRoot,
            credentials = credentials()
        )
        ExecResult(result.output, result.exitCode)
    }

    override fun startShell(workspace: File?, cwd: String, storageRoot: String?): Process? =
        LinuxRunner.startShell(env, workspace, cwd, storageRoot, credentials())

    override fun supportsPty(): Boolean = LinuxRunner.hasScript(env)

    override fun storageRoot(): String? = if (mountSdcard()) env.storageRoot() else null

    /**
     * 通用凭据入口：把「已登录账号的 token」翻译成容器内可直接消费的环境变量。
     *
     * 这里只做两件事，都不含具体服务判断：
     *  1. 有 token 时注入 [LinuxCredentialHelper.TOKEN_ENV]；
     *  2. 同时注入 `GIT_ASKPASS` 指向容器内助手脚本，让容器里的 git 自动应答。
     * 没有 token、或脚本没释放成功时返回空列表 —— 行为与加这个能力之前完全一致。
     */
    override fun credentials(): List<ContainerCredential> {
        val token = credentialSource().firstOrNull { it.envVar == LinuxCredentialHelper.TOKEN_ENV }
            ?.value.orEmpty()
        if (token.isEmpty()) return emptyList()
        val scriptOk = env.isCredentialHelperReady() || env.ensureCredentialHelper()
        val askpass = LinuxCredentialHelper.askpassValue(hasToken = true, scriptOk = scriptOk)
            ?: return emptyList()
        return listOf(
            ContainerCredential(LinuxCredentialHelper.TOKEN_ENV, token),
            ContainerCredential("GIT_ASKPASS", askpass)
        )
    }

    override fun sizeBytes(): Long = env.sizeBytes()
    override suspend fun reset(): Result<Unit> = runCatching { env.reset() }

    override fun compatModeEnabled(): Boolean = env.compatModeEnabled()

    override fun setCompatMode(enabled: Boolean) = env.setCompatMode(enabled)

    override fun isCompatShimReady(): Boolean = env.isCompatShimReady()

    override fun ensureCompatShim(): Boolean = env.ensureCompatShim()
}
