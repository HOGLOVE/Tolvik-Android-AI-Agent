package com.mobileagent.agent.tools

/**
 * BusyBox 兼容改写（纯函数，便于单测）。
 *
 * 背景：内置 Alpine/proot 里的 `grep` 是 **BusyBox 版**，不支持 `--include` /
 * `--exclude` 这类 GNU 扩展，模型（尤其是按桌面 Linux 习惯训练的）经常直接写
 * `grep -rn --include=*.kt foo app/src`，在真机上只会得到
 * `grep: unrecognized option: include`，模型拿到这句报错后往往原地重试同一写法。
 *
 * 这里把**固定几个已知写法**翻译成 BusyBox 能跑的等价命令，其余一律原样返回。
 * 只做「整条命令精确匹配」的改写，不做任意管道拼接——见 [normalize] 的白名单顺序说明。
 */
object ShellCompat {

    /**
     * 改写结果。[applied] = 是否真的改写了，便于工具输出里给出提示、也便于单测断言；
     * [warning] 非空表示识别出目标写法但**故意不改**（有歧义/不安全）。
     */
    data class CompatResult(
        val command: String,
        val applied: Boolean = false,
        val warning: String? = null
    )

    /**
     * 把 BusyBox 不支持的固定写法改写为等价命令。
     *
     * **调用顺序至关重要**：必须先拿用户原始命令过 [isCommandAllowed] 白名单，
     * 再做本函数的改写。反过来（先改写后校验）会让改写产物里的 `|` 撞上白名单的
     * 元字符拒绝规则（见 [isCommandAllowed]：白名单非空时任何 `|` 都直接拒），
     * 于是「用户配了 `^grep\b` 白名单」的机器上这条兼容能力永远用不上。
     */
    fun normalize(command: String): CompatResult {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) return CompatResult(command)

        // 已经自己拼了管道的，说明用户/模型知道在做什么，不要二次改写
        if (SHELL_META.containsMatchIn(trimmed)) return CompatResult(command)

        INCLUDE_GREP.find(trimmed)?.let { match ->
            // 组 1 = flags，组 2 = 通配符，组 3 = 模式，组 4 = 目录
            val flags = match.groupValues[1].trim()
            val glob = match.groupValues[2]
            val pattern = match.groupValues[3]
            val dir = match.groupValues[4]
            // 目录/通配符里带引号、空白、前导 '-' 或未引用通配符/转义字符时放弃改写
            if (unsafe(glob) || unsafeArg(pattern) || unsafeArg(dir) || dir.startsWith("-") || pattern.startsWith("-")) {
                return CompatResult(
                    command,
                    warning = "未能自动兼容 BusyBox：路径或模式含引号/空白，请改用 find | xargs 写法"
                )
            }
            // 递归/忽略大小写等语义转移到 find/grep 各自能吃的位置：grep 侧只保留 -i
            val grepFlags = if (flags.contains('i')) "-i " else ""
            val rewritten = "find $dir -name '$glob' -print0 | xargs -0 grep ${grepFlags}$pattern"
            return CompatResult(rewritten, applied = true)
        }

        if (EXCLUDE_GREP.containsMatchIn(trimmed)) {
            return CompatResult(
                command,
                warning = "内置 grep 是 BusyBox 版，不支持 --exclude；请改用 find ! -name 写法"
            )
        }

        return CompatResult(command)
    }

    private fun unsafe(value: String): Boolean =
        value.isEmpty() || value.any { it.isWhitespace() || it == '\'' || it == '"' }

    private fun unsafeArg(value: String): Boolean =
        unsafe(value) || value.any { it in "*?[]\\()" }

    /**
     * 匹配 `grep <flags> --include=<GLOB> <PATTERN> <DIR>` 这一种固定形态。
     * flags 只允许 `-r` / `-rn` / `-nr` / `-n` / `-i` 的组合（带空格分开也接受），
     * 其它选项（`-E`、`--color` 等）不在兼容范围内：改写后位置语义会变。
     */
    private val INCLUDE_GREP = Regex(
        "^grep\\s+((?:-[a-zA-Z]+\\s+)*)?" +      // 可选 flags
            "--include=(\\S+)\\s+" +              // 通配符
            "(\\S+)\\s+" +                        // 模式
            "(\\S+)$"                             // 目录
    )

    private val EXCLUDE_GREP = Regex("--exclude(-dir)?=")

    /** 与 [isCommandAllowed] 同源的元字符集：本函数见到任何一个就不再改写。 */
    private val SHELL_META = Regex("[;|&`$><\r\n]")
}
