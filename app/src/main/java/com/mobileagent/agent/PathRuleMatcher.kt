package com.mobileagent.agent

/**
 * 路径触发的 glob 匹配（纯函数：无状态、无 IO、无线程/协程依赖）。
 *
 * 为什么单独抽一个 object：整套「路径规则」里唯一需要反复讨论、反复钉死行为的就是匹配语义
 * （`**` 到底跨不跨段、`*.ts` 要不要在深层目录也命中）。把它做成不依赖 Android、不依赖文件系统
 * 的纯函数，才能用 JVM 单测逐条锁定，也才能被 ToolResultDecorator 实现、技能加载、UI 预览
 * 多处复用而不各自漂移。副作用（读文件、拼提示词、记「已注入」）一律留在调用方。
 *
 * 语义照 OpenHands 的 paths 声明：
 * - `**` 匹配任意多段，**包括零段**，可跨 `/`；
 * - `*` 只在单个路径段内匹配，不跨 `/`；
 * - `?` 匹配单个非 `/` 字符；
 * - 不含 `/` 的模式（如 `*.ts`）等价于在它前面补一段「`**` 加斜杠」，即在任意深度匹配 basename；
 * - 大小写敏感——工作区在 Linux 上就是大小写敏感的，这里「贴心」地忽略大小写只会让
 *   `Foo.kt` 和 `foo.kt` 被当成同一个文件，规则命中得莫名其妙。
 *
 * 刻意不支持的写法：字符类 `[abc]` / `[!abc]`、花括号展开 `{a,b}`。技能声明里用不到，
 * 而一旦「部分字符有通配含义」，`[` 就变成需要转义的陷阱；这里除 `*` `?` 之外**全部按字面**处理。
 */
object PathRuleMatcher {

    /**
     * [patterns] 中任意一条命中 [touchedPath] 即返回 true；空列表恒为 false。
     *
     * 路径只归一化一次再逐条比对，避免每条 pattern 都重复折叠分隔符。
     */
    fun match(patterns: List<String>, touchedPath: String): Boolean {
        val path = normalizePath(touchedPath)
        if (path.isEmpty()) return false
        return patterns.any { matchesNormalized(it, path) }
    }

    /**
     * 返回命中的规则标识（[rules] 的 first），保持 [rules] 的声明顺序。
     *
     * 不做去重：同一规则在入参里出现两次就是调用方的数据问题，这里原样反映，
     * 免得「去重后只剩一条」把上层的重复配置悄悄掩盖掉。
     */
    fun matchedRules(
        rules: List<Pair<String, List<String>>>,
        touchedPath: String
    ): List<String> {
        val path = normalizePath(touchedPath)
        if (path.isEmpty()) return emptyList()
        val hits = ArrayList<String>(rules.size)
        rules.forEach { (ruleId, patterns) ->
            if (patterns.any { matchesNormalized(it, path) }) hits += ruleId
        }
        return hits
    }

    /**
     * 单条 pattern 与**已归一化**路径的比对。
     *
     * 这里每次现编译正则、不做全局缓存：pattern 数量是个位数到几十条，编译开销可忽略；
     * 而加一张全局缓存就等于给「纯函数」偷偷塞进共享可变状态，还得考虑线程安全与失效，
     * 收益远不抵风险。
     */
    private fun matchesNormalized(pattern: String, path: String): Boolean {
        val glob = normalizeGlob(pattern)
        // 空 pattern 不该命中任何东西：`paths:` 下写了空串是配置失误，
        // 让它匹配全部文件会把规则灌进每一次工具结果。
        if (glob.isEmpty()) return false
        return compile(glob).matches(path)
    }

    /** 路径与模式统一成 `/` 分隔、无重复斜杠、无 `./` 前缀的形态，两边用同一套规则才好比。 */
    private fun normalizePath(path: String): String {
        var p = collapseSlashes(path.replace('\\', '/'))
        while (p.startsWith("./")) p = p.removePrefix("./")
        // 去掉前导 `/`：工具回显有时是 `/src/a.kt`、有时是 `src/a.kt`，指同一个文件，
        // 不该因为多一个斜杠就漏命中（真正的绝对路径前缀由调用方先转成工作区相对路径）。
        p = p.removePrefix("/")
        // 目录路径常带尾斜杠（工具回显 `src/`），尾斜杠不影响「碰了这个文件」的判断。
        // 全空白路径直接归零：它不是「工作区根」，让它命中等于规则无条件注入。
        return p.trimEnd('/').takeIf { it.isNotBlank() } ?: ""
    }

    private fun normalizeGlob(pattern: String): String {
        if (pattern.isBlank()) return ""
        var g = collapseSlashes(pattern.replace('\\', '/'))
        while (g.startsWith("./")) g = g.removePrefix("./")
        g = g.removePrefix("/")
        g = g.trimEnd('/')
        // 不含斜杠 → 补 `**/` 前缀，实现「任意深度匹配 basename」。
        // 放在归一化之后判断，是因为 `./*.ts` 这类写法去掉前缀后同样属于「无斜杠」。
        // 单独的 `**` 例外：它本身已经表示「任意路径」，补成 `**/**` 虽然结果一样，
        // 但会让人误以为 `**` 只能匹配至少一段。
        if (g.isNotEmpty() && g != "**" && !g.contains('/')) g = "**/$g"
        return g
    }

    /** `a//b` 与 `a/b` 是同一个路径；不折叠会让 glob 出现「看起来一样却不命中」的怪现象。 */
    private fun collapseSlashes(value: String): String {
        if (!value.contains("//")) return value
        val out = StringBuilder(value.length)
        var prevSlash = false
        value.forEach { ch ->
            if (ch == '/') {
                if (!prevSlash) out.append(ch)
                prevSlash = true
            } else {
                out.append(ch)
                prevSlash = false
            }
        }
        return out.toString()
    }

    /**
     * glob → 正则。`^...$` 全串锚定：路径规则要求整条路径匹配，不是「包含子串就算」，
     * 否则只写了前缀的规则会把任意子目录里的同名文件也算命中。
     */
    private fun compile(glob: String): Regex {
        val regex = StringBuilder("^")
        var i = 0
        while (i < glob.length) {
            val ch = glob[i]
            when {
                ch == '*' && i + 1 < glob.length && glob[i + 1] == '*' -> {
                    var end = i
                    // `***` 之类的手滑写法一律按 `**` 处理，不额外发明语义
                    while (end < glob.length && glob[end] == '*') end++
                    if (end < glob.length && glob[end] == '/') {
                        // 关键点：`**/` 必须能吃掉**零段**，否则 `src/**/*.kt` 匹配不到
                        // `src/Foo.kt`（写成 `.*` + `/` 就强制要求至少一个斜杠）。
                        regex.append("(?:.*/)?")
                        i = end + 1
                    } else {
                        regex.append(".*")
                        i = end
                    }
                }

                ch == '*' -> {
                    regex.append("[^/]*")
                    i++
                }

                ch == '?' -> {
                    regex.append("[^/]")
                    i++
                }

                else -> {
                    // 连续的字面量合并成一段再 escape：`Regex.escape` 会用 \Q...\E 包裹，
                    // 逐字符转义会产生 `\Qa\E\Qb\E` 这种又长又慢的结果。
                    var end = i
                    while (end < glob.length && glob[end] != '*' && glob[end] != '?') end++
                    regex.append(Regex.escape(glob.substring(i, end)))
                    i = end
                }
            }
        }
        regex.append('$')
        return Regex(regex.toString())
    }
}
