package com.mobileagent.agent

import com.mobileagent.agent.tools.SearchTool
import com.mobileagent.util.asBooleanOrNull
import com.mobileagent.util.asTextOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 工具输出的「上下文友好化」：超长输出不再一律按字符数腰斩，而是先判断这段输出是否
 * 含错误信号——编译/测试失败的输出里，真正的错行往往夹在几百行日志中间，
 * 按头 2000 + 尾 500 硬截断恰好会把它们切掉，模型于是看不到失败原因，反复重跑同一条命令。
 *
 * 纯函数，便于单测；调用点见 [clipToolOutputForModel]。
 */
internal object OutputClipping {

    /** 错误行判定：命中任一即认为该行值得保留。 */
    private val ERROR_MARKERS = listOf(
        "error:", "error ", "Error:", "ERROR", "FAILED", "FAILURE", "Failed",
        "fatal", "Fatal", "FATAL", "Exception", "exception",
        "Traceback", "panic:", "Caused by:", "FAIL:", "AssertionError",
        "cannot find symbol", "undefined reference", "No such file or directory",
        "command not found", "Permission denied", "exit code", "exit status"
    )

    /**
     * 输出是否带错误信号。1.23.9 收窄：
     *
     * 旧实现对任意一行做子串匹配（`Exception` / `error ` / `Failed` …），读一份源码或文档几乎必中，
     * 于是普通的 `cat` / `sed -n` 输出被当成「失败」放宽到约 24k 字符，两三条就吃光 48k 的历史预算，
     * 逼出裁头，把任务原文裁出窗口（模型随后只看到记忆块，表现为「忘了任务」）。
     *
     * 现在只认两类信号，且都只依赖文本本身（回灌历史时拿不到 isError，必须与本轮口径一致，
     * 否则同一条消息前后两次请求的文本不同，前缀缓存会整段失效）：
     * 1. shell 输出的 `exit=N` 头：N≠0 即失败；
     * 2. **行首**错误特征（`error:` / `Traceback` / `BUILD FAILED` / `Caused by:` / `Foo.BarException:` …）。
     *    管道吞掉退出码的情形（`… 2>&1 | tail`）仍靠第 2 条识别。
     */
    fun looksLikeFailure(text: String): Boolean {
        if (text.isEmpty()) return false
        val code = shellExitCode(text)
        if (code != null && code != 0) return true
        // 只看每行前 300 字符：错误特征都在行首，且能避免压缩 JSON 这类超长单行上的正则回溯
        return text.lineSequence().any { line -> FAILURE_LINE.containsMatchIn(line.take(FAILURE_LINE_SCAN_CHARS)) }
    }

    /**
     * 解析 run_shell / ShellUserService 输出头部的 `exit=N`。
     * 只看前 3 行（compatNote 的 `note=…` 行可能排在前面），避免正文里恰好有一行以 `exit=` 开头。
     */
    fun shellExitCode(text: String): Int? {
        var seen = 0
        for (line in text.lineSequence()) {
            if (seen++ >= 3) break
            val m = EXIT_HEADER.matchEntire(line.trim()) ?: continue
            return m.groupValues[1].toIntOrNull()
        }
        return null
    }

    private const val FAILURE_LINE_SCAN_CHARS = 300

    private val EXIT_HEADER = Regex("exit=(-?\\d+)")

    /**
     * 行首错误特征：错误行必须顶格（第 0 列）。源码里的 `error: String?` 形参、`error = null` 命名实参、
     * `fetchError: String?` 声明都带缩进，不会命中；编译器/测试框架/shell 的报错都是顶格的。
     * 例外是 gcc 风格 `file:12:5: error:`，它允许缩进。
     */
    private val FAILURE_LINE = Regex(
        "^(?:" +
            "(?:error|Error)[:\\[]|ERROR\\b|FAILED\\b|FAILURE\\b|BUILD FAILED|FAIL:|" +
            "Traceback \\(most recent call last\\)|panic:|fatal:|FATAL\\b|Caused by:|" +
            "AssertionError|Exception in thread|(?:\\w+\\.)+\\w*(?:Exception|Error):|\\w*(?:Exception|Error):|" +
            "\\S+: .*(?:command not found|No such file or directory|Permission denied)" +
            ")|^\\s*.*:\\d+(?::\\d+)?: error:"
    )

    fun isErrorLine(line: String): Boolean =
        ERROR_MARKERS.any { line.contains(it) }

    /**
     * 保头 + 保尾 + **额外保全部错误行**。
     *
     * @param content 原始输出
     * @param head 头部保留字符数
     * @param tail 尾部保留字符数
     * @param errorLineBudget 错误行最多额外保留多少字符（防止把整个日志全搬进来）
     * @return 截断后的文本；未超限则原样返回
     */
    fun clip(
        content: String,
        head: Int,
        tail: Int,
        errorLineBudget: Int = DEFAULT_ERROR_LINE_BUDGET
    ): String = clipDetailed(content, head, tail, errorLineBudget).text

    /** 带保留字符统计的裁剪结果（1.23.33）：text 与 [clip] 字节级一致。 */
    data class DetailedClip(val text: String, val retainedOriginalChars: Int)

    /**
     * [clip] 的统计变体：额外报告「输出中实际保留的原文字符数」，
     * 供结构化摘要精确填写 returned_count / omitted_count。
     */
    fun clipDetailed(
        content: String,
        head: Int,
        tail: Int,
        errorLineBudget: Int = DEFAULT_ERROR_LINE_BUDGET
    ): DetailedClip {
        if (head < 0 || tail < 0) return DetailedClip(content, content.length)
        if (content.length.toLong() <= head.toLong() + tail.toLong()) return DetailedClip(content, content.length)

        val headEnd = safeHeadCut(content, head)
        val tailStart = safeTailStart(content, content.length - tail)
        val headPart = content.substring(0, headEnd)
        val tailPart = content.substring(tailStart)

        // 只在「被省略的中间段」里找错误行：头尾本来就会保留，不必重复
        val omitted = content.substring(headEnd, tailStart)
        val kept = mutableListOf<String>()
        var used = 0
        var keptChars = 0
        for (line in omitted.lineSequence()) {
            if (!isErrorLine(line)) continue
            val trimmed = line.trim()
            val cost = trimmed.length + 1
            if (used + cost > errorLineBudget) continue
            kept += trimmed
            keptChars += trimmed.length
            used += cost
        }

        val omittedChars = tailStart - headEnd
        val text = buildString {
            append(headPart)
            if (kept.isNotEmpty()) {
                append("\n…（中间省略 $omittedChars 字符，以下是其中的错误行）…\n")
                append(kept.joinToString("\n"))
                append("\n…（错误行结束）…\n")
            } else {
                append("\n…（已省略 $omittedChars 字符）…\n")
            }
            append(tailPart)
        }
        return DetailedClip(text, headEnd + (content.length - tailStart) + keptChars)
    }

    /** 错误行最多额外保留多少字符。 */
    const val DEFAULT_ERROR_LINE_BUDGET = 6000
}

/**
 * 单条工具结果回灌给模型时的最终文本。
 *
 * 规则（自上而下第一条命中即生效）：
 * 1. 出错（[isError]）或文本带错误信号 → 放宽到 [FAILURE_MAX_CHARS]，错误行全保；
 *    失败时上下文里最需要的就是完整错因，截断它等于逼模型重复踩坑。
 * 2. 其余输出维持 2000 + 500 的保守截断。
 */
internal fun clipToolOutputForModel(
    content: String,
    isError: Boolean,
    policy: ToolOutputPolicy = ToolOutputPolicy.DEFAULT
): String = clipToolOutputForModelDetailed(content, isError, policy).text

/** 带统计的裁剪结果（1.23.33）：text 与 [clipToolOutputForModel] 字节级一致。 */
internal data class ClippedToolOutput(
    val text: String,
    /** 输出中实际保留的原文字符数（不含省略标记）。 */
    val retainedOriginalChars: Int,
    val headChars: Int,
    val tailChars: Int,
    val clipped: Boolean
)

/**
 * [clipToolOutputForModel] 的统计变体：额外报告保留字符数与头尾切分，
 * 供结构化摘要精确填写 returned_count / omitted_count / current_range。
 */
internal fun clipToolOutputForModelDetailed(
    content: String,
    isError: Boolean,
    policy: ToolOutputPolicy = ToolOutputPolicy.DEFAULT
): ClippedToolOutput {
    val failure = isError || OutputClipping.looksLikeFailure(content)
    if (failure) {
        val max = policy.errorMaxChars
        if (content.length <= max) return ClippedToolOutput(content, content.length, content.length, 0, false)
        val errorLines = minOf(OutputClipping.DEFAULT_ERROR_LINE_BUDGET, max / 4)
        val textBudget = (max - errorLines).coerceAtLeast(0)
        val head = (textBudget * 2 / 3).coerceAtLeast(1)
        val tail = (textBudget - head).coerceAtLeast(0)
        val detailed = OutputClipping.clipDetailed(
            content = content,
            head = head,
            tail = tail,
            errorLineBudget = errorLines
        )
        return ClippedToolOutput(detailed.text, detailed.retainedOriginalChars, head, tail, true)
    }
    // 回灌口径 = 工具自己声明的 maxInlineChars（DEFAULT 为 2_500，1.23.86 起与交付的
    // DEFAULT_DELIVERY_INLINE_CHARS 分档）。计价（wireCharCount）与回灌走同一函数，
    // 口径天然一致；工具显式声明了额度（如 read_url 的 MAX_READ_CHARS）则不再二次收紧。
    if (content.length <= policy.maxInlineChars) {
        return ClippedToolOutput(content, content.length, content.length, 0, false)
    }
    return when (policy.clipMode) {
        ToolOutputClipMode.HEAD_TAIL -> {
            val head = minOf(TOOL_OUTPUT_HEAD_CHARS, policy.maxInlineChars)
            val tail = (policy.maxInlineChars - head).coerceAtLeast(0)
            ClippedToolOutput(clipToolOutput(content, head = head, tail = tail), head + tail, head, tail, true)
        }
        ToolOutputClipMode.PREFIX -> {
            // 输出正文可能含 emoji/CJK 扩展字：切点落在低位代理上就前移一位，
            // 否则历史里会留下孤立高位，序列化给模型时成乱码或被接口拒收。
            val cut = safeHeadCut(content, minOf(policy.maxInlineChars, content.length))
            ClippedToolOutput(
                content.substring(0, cut) +
                    "\n…（已省略 ${content.length - cut} 字符；${policy.continuationHint}）…",
                cut, cut, 0, true
            )
        }
    }
}

/** 从头切到 [index]：切点落在低位代理上则前移一位，避免留下孤立高位。 */
private fun safeHeadCut(text: String, index: Int): Int =
    if (index in 1 until text.length && Character.isLowSurrogate(text[index])) index - 1 else index

/** 从 [index] 截尾：起点落在低位代理上则后移一位，避免留下孤立低位。 */
private fun safeTailStart(text: String, index: Int): Int =
    if (index in 1 until text.length && Character.isLowSurrogate(text[index])) index + 1 else index

/** 失败输出放宽后的总上限（字符）。 */
internal const val FAILURE_MAX_CHARS = 24_000
internal const val FAILURE_HEAD_CHARS = 12_000
internal const val FAILURE_TAIL_CHARS = 6_000

/**
 * 把一个 shell 命令序列拼成一条可复用命令（纯函数，便于单测）。
 *
 * 目的：模型习惯一次一条 `run_shell`，十条命令就是十轮往返。
 * 注入的执行策略要求它把连续小命令用 `&&` 串起来；这里提供落点，
 * 保证拼接不会破坏已有的 `&&` / 管道 / 重定向语义。
 */
internal object CommandChain {

    /** 单条命令是否适合串进 `&&` 链（不含换行、不是空、不以注释开头）。 */
    fun chainable(command: String): Boolean {
        val trimmed = command.trim()
        return trimmed.isNotEmpty() &&
            !trimmed.contains('\n') &&
            !trimmed.startsWith("#")
    }

    /**
     * 依次用 `&&` 拼接；空命令与多行脚本（heredoc/循环体）单独成段，
     * 不与相邻命令串行——多行块用 `&&` 连会破坏缩进与退出码判定。
     */
    fun chain(commands: List<String>): String {
        val filtered = commands.filter { it.isNotBlank() }
        if (filtered.isEmpty()) return ""
        val out = StringBuilder()
        var prevChainable = false
        for (command in filtered) {
            val canChain = chainable(command)
            if (out.isNotEmpty()) {
                out.append(if (prevChainable && canChain) " && " else "\n")
            }
            out.append(if (canChain) command.trim() else command)
            prevChainable = canChain
        }
        return out.toString()
    }

    /** 模型给的命令是否已经是一条链（用来提示「别拆开」）。 */
    fun isChained(command: String): Boolean =
        command.contains("&&") || command.contains(";") || command.contains("|")
}

/** 执行策略提示（注入 system，不改变工具协议）。 */
internal object ExecStrategyTexts {
    const val CHAIN_COMMANDS =
        "执行策略：把互相独立的连续小命令用 && 串成一条 run_shell 提交，不要每条命令单独调用一次。" +
            "先一次跑完再一起看结果，避免多轮往返；需要分支判断或中途看输出的地方才拆成多条。" +
            "命令失败时先看完整错误输出再决定下一步，不要原样重复同一条命令。" +
            "run_shell 返回 exit= 即代表该命令已结束：即使输出里出现 91s/102s 之类的耗时数字、" +
            "也表示已计时的结果而非仍在运行，据 exit= 与输出推进任务，不要用 run_shell 反复轮询同一状态。" +
            "持续轮询只读命令（status/ps/ls/wc/tail 等）却不产生写入或决策视为空转，本轮将被作废。"
}

/** 仅在 read_file 启用时注入，避免禁用该工具时仍指挥模型调用不存在的工具。 */
internal const val EXEC_STRATEGY_READ_FILE_RULE =
    "读取文件用 read_file，同一路径在一次任务里只读一次（后续内容以已读到的为准）。"

/** 把执行策略提示拼进 system 段（纯函数，便于单测）。 */
internal fun appendExecStrategy(
    system: String,
    enabled: Boolean,
    readFileEnabled: Boolean = false
): String {
    if (!enabled) return system
    val strategy = if (readFileEnabled) {
        ExecStrategyTexts.CHAIN_COMMANDS + EXEC_STRATEGY_READ_FILE_RULE
    } else {
        ExecStrategyTexts.CHAIN_COMMANDS
    }
    return if (system.isBlank()) strategy else system + "\n\n" + strategy
}

/**
 * 读缓存键的分隔符：Unit Separator（U+001F）。
 * 不可出现在路径或 query 里，因此「[0] 工具名、[1] 路径、[2] 参数指纹」的位置永远稳定。
 */
internal const val READ_CACHE_KEY_SEP = '\u001F'

/**
 * 取一个可选的整数参数（startLine / endLine / offset 这类），缺省或非法返回 null。
 * internal 而非 private：[SkillTool] 的 offset 续读要复用同一套解析口径，避免两处行为漂移。
 */
internal fun optionalIntArg(args: JsonObject, key: String): Int? =
    (args[key] as? JsonPrimitive)?.content?.trim()?.toIntOrNull()

/**
 * 一次会话内的读缓存键：只读工具 + 路径 + **行段/查询指纹**。
 * 供 [ReadCache] 判定「同一文件/同一查询是否已经下发过且此后没被改」。
 *
 * 必须带行段：否则先读 `a.kt` 全文、再读 `a.kt` 第 101–200 行会命中同一个键，
 * 第二次直接被占位文本吃掉 → 后段永远读不到，模型只能改用 run_shell + sed 重读。
 *
 * 必须带 search 的语义参数：`regex` 与 `max_results` 会实质改变结果集，
 * 若不入键，先 `max_results=5` 再 `max_results=200` 的第二次会被判定为重复读而返回占位文本，
 * 后 195 条命中永远到不了模型手里；`regex=false/true` 同理。
 *
 * skill 也必须带 offset：先读前 16000 字符、再读 offset=16000 是两次不同的下发，
 * 若不入键，续读会被当成重复读吃掉 → 截断之后永远读不到后文。
 * 代价是 [invalidatedByWrite] 认不出技能名，覆盖导入技能后要显式调 [ReadCache.invalidateSkill]。
 */
internal fun readCacheKey(toolName: String, args: JsonObject): String? {
    val path = (args["path"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
    return when (toolName) {
        "read_file" -> {
            if (path == null) return null
            val from = optionalIntArg(args, "startLine")?.toString() ?: "*"
            val to = optionalIntArg(args, "endLine")?.toString() ?: "*"
            "read_file$READ_CACHE_KEY_SEP$path$READ_CACHE_KEY_SEP$from-$to"
        }
        // search 的 path 是可选的（requiredArgs 只有 query），无 path 记为 "*"（全域）
        "search" -> {
            val query = (args["query"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
                ?: return null
            // 与 SearchTool.invoke 的取值/钳制口径保持一致，否则「键相同」并不代表「结果集相同」
            val useRegex = args["regex"].asBooleanOrNull() ?: false
            val limit = (args["max_results"].asTextOrNull()?.toIntOrNull() ?: SearchTool.DEFAULT_RESULTS)
                .coerceIn(1, SearchTool.MAX_RESULTS)
            val glob = (args["glob"] as? JsonPrimitive)?.content?.trim().orEmpty()
            val caseSensitive = args["case_sensitive"].asBooleanOrNull() ?: true
            val contextLines = (args["context_lines"].asTextOrNull()?.toIntOrNull() ?: 0)
                .coerceIn(0, SearchTool.MAX_CONTEXT_LINES)
            // 段位：[0]=工具名 [1]=路径 [2]=query（沿用旧位次）[3]=正则开关 [4]=条数上限 [5]=glob [6]=大小写敏感 [7]=上下文行数。
            // 失效逻辑只读 [1]，新增段不影响。
            "search$READ_CACHE_KEY_SEP${path ?: "*"}$READ_CACHE_KEY_SEP$query" +
                "$READ_CACHE_KEY_SEP${if (useRegex) 1 else 0}$READ_CACHE_KEY_SEP$limit" +
                "$READ_CACHE_KEY_SEP$glob$READ_CACHE_KEY_SEP${if (caseSensitive) 1 else 0}$READ_CACHE_KEY_SEP$contextLines"
        }
        // skill：只有 action=load 的正文值得缓存（list 是轻量目录，每次现取更省事也更安全）。
        // 段位：[0]=工具名 [1]=技能名 [2]=offset。
        // 注意：失效逻辑只把 [1] 当「路径」用，这里的 [1] 是技能名，
        // 所以 install_skill 覆盖导入后必须走 ReadCache.invalidateSkill()，靠 invalidatedByWrite 清不掉。
        "skill" -> {
            val action = (args["action"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() } ?: "list"
            if (action != "load") return null
            val skillName = (args["name"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
                ?: return null
            val offset = optionalIntArg(args, "offset") ?: 0
            "skill$READ_CACHE_KEY_SEP$skillName$READ_CACHE_KEY_SEP$offset"
        }
        else -> null
    }
}

/** 该工具是否走读缓存（[readCacheKey] 有键即为是）。 */
internal fun isReadCacheableTool(toolName: String): Boolean =
    toolName == "read_file" || toolName == "search" || toolName == "skill"

/**
 * 写操作会失效的缓存键前缀：同目录/同文件的读缓存一律作废。
 * 保守做法——认不出具体路径时直接清空全部读缓存。
 */
internal fun invalidatedByWrite(toolName: String, args: JsonObject): String? {
    if (toolName !in setOf("write_file", "edit_file", "apply_patch", "delete_file", "create_dir")) return null
    val path = (args["path"] as? JsonPrimitive)?.content
    return path?.takeIf { it.isNotBlank() }
}

/**
 * 只读工具名单（单一来源）。
 *
 * 原先挂在「收尾自检」策略对象上；该功能已删，名单迁此独立维护——
 * AgentRunner.LoopDetector 的 FORCE_STOP 豁免名单仍复用它，故不能随旧策略一起消失。
 * 名单里的名字必须是**工具实际注册的 name**（`AgentTool.name`，插件工具另带 `plg_` 前缀）。
 * 1.23.93 前此处误写 `skill_list` / `list_scripts` —— 两者都不是工具名（`skill` 工具
 * 的 action 是 list/load；list_scripts 是 `device` 工具的一个 action），导致这两个只读工具
 * 被 LoopDetector 当成「有副作用」的工具，同参连发 5 次即 FORCE_STOP。
 * 带 action 的工具按**工具名整体登记**：宁可少豁免一次，也不要让只读工具被误强停。
 */
internal object ToolReadOnlyPolicy {

    /**
     * 只读工具名单（单一来源）。收尾自检功能已删，迁此独立维护。
     *
     * 逐条对应 `AgentTool.name` 的实际取值；新增只读工具时**必须**同时登记到这里，
     * 否则它在 LoopDetector 里等同于有副作用工具。
     * 已核对的取舍：
     * - `memory` / `settings` / `task` / `todo` 带写 action，但写操作本身幂等性可控，
     *   且历史上一直在 AgentRunner 的追加名单里，此处保持一致、不重复登记；
     * - `skill` 的 list/load 都是纯读，整体登记无风险；
     * - `device` **不登记**：它含 run_script / record_* 等真正有副作用的 action，
     *   整体豁免会让空转回放脚本被无限放过。原先的 `list_scripts` 是它的 action 而非
     *   工具名，登记在这里从未生效，已移除。
     */
    val READ_ONLY_TOOLS = setOf(
        "read_file", "list_files", "search", "github_search_repos", "note_list",
        "todo_list", "recall_task", "memory_list", "weather_now", "http_fetch",
        "npm_version", "pypi_version", "maven_version",
        // 1.23.93 修正：原名误写 skill_list（不存在该工具），skill 因此被当成有副作用工具
        "skill",
        // 只读扩展文件工具：列插件/技能 + 读其私有目录文件，三个 action 都不写盘
        "extension_files"
    )
}
