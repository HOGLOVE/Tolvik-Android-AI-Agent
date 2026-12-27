package com.mobileagent.ui.settings

import com.mobileagent.R
import com.mobileagent.data.linux.LinuxEnvironment
import com.mobileagent.data.linux.LinuxPresets
import com.mobileagent.data.linux.ManageableBackend
import com.mobileagent.data.linux.linuxSelfCheckPassed
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Linux 容器（proot 环境）的状态、自检与包装，从 SettingsViewModel 拆出。
 *
 * 拆分理由同 GithubLoginController：这块只依赖 [ManageableBackend] 与文案函数，
 * 却是设置页里最长的一段（初始化/重置/兼容模式/自检/装包），
 * 留在 1400 行的 ViewModel 里既难审查也难定位回归。
 *
 * 只认 [ManageableBackend]：换成不支持容器管理的后端（SSH 等）时，这些入口本就该隐藏。
 */
internal class LinuxEnvController(
    private val scope: CoroutineScope,
    private val backend: ManageableBackend,
    private val str: (Int, Array<out Any?>) -> String
) {
    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _progress = MutableStateFlow<String?>(null)
    val progress: StateFlow<String?> = _progress.asStateFlow()

    private val _size = MutableStateFlow(0L)
    val size: StateFlow<Long> = _size.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    /** 容器兼容模式（默认开）：开 = 注入 LD_PRELOAD shim，关 = 旧行为。 */
    private val _compatMode = MutableStateFlow(true)
    val compatMode: StateFlow<Boolean> = _compatMode.asStateFlow()

    /** 兼容 shim 是否已释放到 rootfs（界面上给出可见反馈）。 */
    private val _shimReady = MutableStateFlow(false)
    val shimReady: StateFlow<Boolean> = _shimReady.asStateFlow()

    private var refreshJob: Job? = null
    private val compatMutex = Mutex()

    fun refresh() {
        refreshJob?.cancel()
        refreshJob = scope.launch {
            val (ready, compat, shim, size) = withContext(Dispatchers.IO) {
                arrayOf(
                    backend.isReady(),
                    backend.compatModeEnabled(),
                    backend.isCompatShimReady(),
                    runCatching { backend.sizeBytes() }.getOrDefault(0L)
                )
            }
            _ready.value = ready as Boolean
            _compatMode.value = compat as Boolean
            _shimReady.value = shim as Boolean
            _size.value = size as Long
        }
    }

    fun init() {
        if (_busy.value) return
        _busy.value = true
        scope.launch {
            try {
                _message.value = str(R.string.linux_initializing, emptyArray())
                backend.ensureReady { message ->
                    _progress.value = message
                    _message.value = str(R.string.msg_linux_initializing_progress, arrayOf(message))
                }
                    .onSuccess {
                        _message.value = str(R.string.msg_linux_ready, emptyArray())
                    }
                    .onFailure {
                        _message.value = str(
                            R.string.msg_linux_init_failed,
                            arrayOf(it::class.simpleName, it.message)
                        ) + it.stackTraceToString().lineSequence().take(6).joinToString("\n")
                    }
            } finally {
                _busy.value = false
                _progress.value = null
                refresh()
            }
        }
    }

    fun reset() {
        if (_busy.value) return
        _busy.value = true
        scope.launch {
            try {
                backend.reset()
            } finally {
                _busy.value = false
                refresh()
            }
        }
    }

    fun dismissMessage() {
        _message.value = null
    }

    /**
     * 容器兼容模式：开 = 给容器内命令注入 LD_PRELOAD shim（修 accept / 删目录）；
     * 关 = 回退旧行为。立刻写盘（同步 store），随后新开的终端与命令即生效。
     */
    fun setCompatMode(enabled: Boolean) {
        if (_compatMode.value == enabled) return
        _compatMode.value = enabled
        scope.launch {
            compatMutex.withLock {
                val shimReady = withContext(Dispatchers.IO) {
                    backend.setCompatMode(enabled)
                    if (enabled) backend.ensureCompatShim()
                    backend.isCompatShimReady()
                }
                _shimReady.value = shimReady
                _message.value = str(
                    if (enabled) R.string.linux_compat_msg_on else R.string.linux_compat_msg_off,
                    emptyArray()
                )
            }
        }
    }

    /** 自检：确认 proot 隔离是否真的生效（应看到 rootfs 自带的 Alpine 版本、且根目录无 system）。 */
    fun selfCheck() {
        if (_busy.value) return
        _busy.value = true
        scope.launch {
            try {
                if (!backend.isReady()) {
                    _message.value = str(R.string.msg_linux_not_ready, emptyArray())
                    return@launch
                }
                _message.value = str(R.string.msg_linux_selfchecking, emptyArray())
                val result = backend.run(
                    command = "echo release=$(cat /etc/alpine-release); echo dirs=$(ls / | tr '\\n' ' ')",
                    cwd = "/",
                    timeoutSec = 60
                )
                val ok = linuxSelfCheckPassed(result.output, LinuxEnvironment.ROOTFS_ALPINE_RELEASE)
                _message.value = (
                    if (ok) {
                        str(R.string.msg_linux_selfcheck_ok, emptyArray())
                    } else {
                        str(R.string.msg_linux_selfcheck_doubt, emptyArray())
                    }
                    ) + "\n" + result.output.trim()
            } finally {
                _busy.value = false
            }
        }
    }

    fun installPackages(preset: String) {
        if (_busy.value) return
        _busy.value = true
        scope.launch {
            try {
                if (!backend.isReady()) {
                    _message.value = str(R.string.msg_linux_not_ready, emptyArray())
                    return@launch
                }
                val command = LinuxPresets.installAndDetectCommand(preset)
                _message.value = str(R.string.msg_linux_installing, emptyArray())
                val result = backend.run(command = command, cwd = "/root", timeoutSec = 900)
                // proot 下 apk add 的退出码必然非 0（busybox trigger 假失败），改用逐包探测判定。
                val verdict = LinuxPresets.judgeInstall(preset, result.output)
                val head = if (verdict.success) {
                    str(R.string.msg_linux_install_done, emptyArray())
                } else {
                    str(
                        R.string.msg_linux_install_partial,
                        arrayOf(verdict.installed.size, verdict.missing.joinToString("、"))
                    )
                }
                val tail = if (result.exitCode == 0) {
                    result.output.trim().takeLast(1500)
                } else {
                    // apk 那句 `1 error; N MiB in M packages` 是 proot trigger 噪音，包其实已装好；
                    // 这里的数字是全部已安装包的汇总计数，不是本次下载量。
                    str(R.string.msg_linux_install_trigger_noise, emptyArray()) +
                        "\n" + result.output.trim().takeLast(1500)
                }
                _message.value = "$head\n$tail"
            } finally {
                _busy.value = false
                refresh()
            }
        }
    }
}
