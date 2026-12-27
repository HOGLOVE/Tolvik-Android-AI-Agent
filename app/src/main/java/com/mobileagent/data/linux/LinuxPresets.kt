package com.mobileagent.data.linux

/**
 * proot 下 `apk add` 的退出码不可信：装完包后 `busybox trigger` 因 proot 的 execve/路径模拟缺陷返回非 0，
 * apk 便给整次操作记一个 error 并 exit=1，**包其实全部装好了**。因此安装结果不能看 exitCode，
 * 只能逐个 `apk info -e <包名>` 确认目标包确实在。
 */
object LinuxPresets {

    /** 预设安装项 → 目标包名（apk 数据库里的真实包名）。 */
    fun packagesFor(preset: String): List<String> = when (preset) {
        "python" -> listOf("python3", "py3-pip")
        "node" -> listOf("nodejs", "npm")
        "git" -> listOf("git")
        else -> listOf("python3", "py3-pip", "nodejs", "npm", "git", "curl", "vim", "nano", "tree")
    }

    /**
     * 完整命令 = 安装 + 逐包探测。探测段用 `;` 而非 `&&` 分隔：`apk add` 在 proot 下必然返回非 0，
     * 用 `&&` 会让探测段整段不执行。
     */
    fun installAndDetectCommand(preset: String): String {
        val pkgs = packagesFor(preset)
        val detect = pkgs.joinToString("; ") { "apk info -e $it && echo $it" }
        return "mkdir -p /tmp/apk; apk add --no-cache --cache-dir /tmp/apk ${pkgs.joinToString(" ")}; $detect"
    }

    /** 预设安装项 → 安装命令。与 [packagesFor] 的包清单必须保持一致。 */
    fun installCommand(preset: String): String {
        val pkgs = packagesFor(preset).joinToString(" ")
        return "mkdir -p /tmp/apk && apk add --no-cache --cache-dir /tmp/apk $pkgs"
    }

    /**
     * 判定一次安装是否成功：逐包检查 `apk info -e` 的输出行，包名出现在行首即视为已安装。
     *
     * [output] 为该预设命令尾部追加的 `for p in …; do apk info -e $p && echo $p; done` 的输出。
     * 全部命中 → 成功；否则把缺失的包列出来。
     */
    fun judgeInstall(preset: String, output: String): InstallVerdict {
        val wanted = packagesFor(preset)
        val present = output.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        val missing = wanted.filterNot { it in present }
        return InstallVerdict(
            success = missing.isEmpty(),
            installed = wanted - missing.toSet(),
            missing = missing
        )
    }
}

data class InstallVerdict(
    val success: Boolean,
    val installed: List<String>,
    val missing: List<String>
)
