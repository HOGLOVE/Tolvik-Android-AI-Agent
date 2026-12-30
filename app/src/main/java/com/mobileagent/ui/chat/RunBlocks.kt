package com.mobileagent.ui.chat

import com.mobileagent.model.ToolCallEntity
import com.mobileagent.ui.chat.components.AssistantRound

/**
 * 一次提问内「执行过程」的折叠块。
 *
 * 背景：AgentRunner 每个中间轮都单独落一条 assistant 消息，且每条工具结果单独落一条
 * tool 消息。长任务（几十上百次工具调用）平铺渲染时，光工具行就能撑满几十屏，
 * 最终报告被淹在下面几屏之外。
 *
 * 折叠规则（纯逻辑，见 [RunBlocks.split]）：
 * - **最终回答**永远单独一项、不折叠。
 * - 所有中间轮合成**一块**：不再按「带叙述的轮」切阶段。多块折叠时用户要点开
 *   好几行才知道全过程，而块内叙述本来就是过程说明，压成单块后在块内以
 *   6 行上限呈现（见 `BubbleStyle.NARRATION_MAX_LINES`）。
 * - 块内保存原始轮次，展开时逐条显示，信息零丢失（DB 里本来也是全量）。
 */
internal data class ToolBlock(
    /** 块内的中间轮，按时间正序。 */
    val rounds: List<AssistantRound>,
    /** 块序号（从 0 起）：用于展开状态与 stable key。 */
    val index: Int,
    /**
     * 是否把首轮叙述「提到块外」直接显示（1.21.54）。
     *
     * 呈现顺序：一句话说明要做什么 → 一组折叠的步骤 → 下一句话 → 下一组步骤。
     * 为 true 时，首轮叙述画在折叠头上方、不进明细；为 false 时叙述仍在明细里（早期阶段合并块）。
     */
    val surfaceNarration: Boolean = false
) {
    /** 提到块外显示的叙述（[surfaceNarration] 为 true 且首轮确有叙述时才有值）。 */
    val leadNarration: String?
        get() = if (surfaceNarration) {
            rounds.firstOrNull()?.let { MessageGrouping.narrationText(it.message.content) }
        } else {
            null
        }

    /**
     * 明细里是否还有「夹在步骤中间」的叙述：有则明细必须逐轮展开（保持叙述与步骤的先后），
     * 没有则可以把整块的工具调用并成一个面板，相邻同类步骤再合并成一行。
     */
    val hasInnerNarration: Boolean
        get() = rounds.drop(if (surfaceNarration) 1 else 0).any {
            MessageGrouping.narrationText(it.message.content) != null
        }

    /** 与 [calls] 一一对应的截图列表（各轮的 images 按调用序号补齐后展平）。 */
    val images: List<List<com.mobileagent.model.Attachment>> by lazy(LazyThreadSafetyMode.NONE) {
        rounds.flatMap { round ->
            List(round.calls.size) { i -> round.images.getOrNull(i).orEmpty() }
        }
    }

    /** 块内所有工具调用（跨轮展平）。 */
    val calls: List<ToolCallEntity> by lazy(LazyThreadSafetyMode.NONE) {
        rounds.flatMap { it.calls }
    }

    val callCount: Int get() = calls.size

    val failedCount: Int get() = calls.count { !it.ok }

    val elapsedMs: Long get() = calls.sumOf { it.elapsedMs }

    /** 写类调用次数（写入 / 编辑 / 建目录 / 删除）：汇总行给「动了多少东西」的量级。 */
    val writeCount: Int get() = calls.count { it.name in WRITE_TOOLS }

    /** 全部调用都成功（没有失败项）：汇总行据此显示 ✓ 而不是红色失败数。 */
    val allOk: Boolean get() = calls.isNotEmpty() && failedCount == 0

    /**
     * 「失败后重试成功」的次数：同名工具上一条失败、下一条成功即算一次。
     *
     * 判据理由：单看 `failedCount` 会把「先报错、改完再跑通了」的长任务一律标成
     * 红色失败，用户看不出其实已经自愈。按同名相邻判定，不依赖调用顺序之外的字段。
     */
    val retriedOkCount: Int
        get() {
            var count = 0
            ToolCallNames.forEachPair(calls) { prev, next ->
                if (!prev.ok && next.ok && prev.name == next.name) count++
            }
            return count
        }

    /**
     * 块内各轮思考时长之和（毫秒）。
     *
     * 判据理由：`reasoningMs` 为空按 0 累加——该列是后加的（DB 迁移 `ALTER TABLE
     * messages ADD COLUMN reasoningMs`），迁移前的历史消息一律为空，若为此整段不显示，
     * 用户会以为新任务没思考。只累加不去重：每轮的时长互不重叠，求和即总思考量。
     */
    val reasoningMsTotal: Long get() = rounds.sumOf { it.message.reasoningMs ?: 0L }

    /**
     * 块内是否存在思考片段：任一思考文本非空白，**或**任一思考时长大于 0。
     *
     * 判据理由：文本与时长来自两条独立链路——文本是流式增量拼接的结果，时长由首字到
     * 末字的实测得出。短思考可能只留下时长（文本为空或全空白），异常中断的轮可能只留下
     * 文本（时长未及落幕）。任一非空即算有思考：宁可多出一行只带 0ms 的片段，也不漏掉
     * 确实思考过的轮次。
     */
    val hasReasoning: Boolean
        get() = rounds.any {
            !it.message.reasoningContent.isNullOrBlank() || (it.message.reasoningMs ?: 0L) > 0L
        }

    /**
     * 首个失败的调用（按时间正序）。
     *
     * 判据理由：错误提示只指向第一处失败——同一轮里后续失败多半是它的连锁结果，逐条列出
     * 只会把真正的起因淹没。全部成功时为 null。
     */
    val firstErrorCall: ToolCallEntity? get() = calls.firstOrNull { !it.ok }

    /** 末次调用：汇总行副行显示「最后做了什么」。 */
    val lastCall: ToolCallEntity? get() = calls.lastOrNull()

    /** 块内是否有任何可读的叙述/思考。 */
    val hasNarration: Boolean
        get() = rounds.any {
            MessageGrouping.narrationText(it.message.content) != null ||
                !it.message.reasoningContent.isNullOrBlank()
        }

    companion object {
        /** 会改动工作区的工具名：计入 [writeCount]。 */
        val WRITE_TOOLS = setOf("write_file", "edit_file", "apply_patch", "create_dir", "delete_file")
    }
}

/** 相邻调用对遍历：抽出来便于单测直击重试判据。 */
internal object ToolCallNames {

    /** 按时间正序把相邻两条交给 [block]（末条不参与）。 */
    fun forEachPair(calls: List<ToolCallEntity>, block: (ToolCallEntity, ToolCallEntity) -> Unit) {
        for (i in 1 until calls.size) block(calls[i - 1], calls[i])
    }
}

/**
 * 折叠块汇总行的文案模板：界面用 `stringResource` 取好传进来，
 * 拼装逻辑保持纯函数（无 Compose / Android 依赖，可 JVM 单测）。
 */
internal data class RunSummaryLabels(
    val lastStep: String,
    val written: String,
    val allOk: String,
    val retried: String,
    val elapsed: String
)

/**
 * 折叠块「结束态」汇总行的拼装。
 *
 * 只做「哪些片段该出现」的判定与顺序排列，不做数值格式化：判定逻辑（写了几次、
 * 有没有自愈、耗时是否值得显示）是这里唯一容易出错的部分，故单独抽出并配单测。
 * 失败次数不在这里输出——标题行右侧已用红色单列，避免同一事实说两遍。
 */
internal object RunSummary {

    /** 有实际耗时才显示，太短的调用（如纯本地读）报 0ms 反而是噪音。 */
    const val MIN_ELAPSED_MS = 1000L

    /**
     * @param lastStepTitle 末次调用的一行标题（如「读取: /a.kt」）；null 表示无调用
     * @return 汇总行片段，按「最后一步 → 写文件 → 成败 → 耗时」排列
     */
    fun facts(block: ToolBlock, lastStepTitle: String?, labels: RunSummaryLabels): List<String> =
        buildList {
            if (lastStepTitle != null && block.lastCall != null) {
                add(labels.lastStep.format(lastStepTitle))
            }
            if (block.writeCount > 0) add(labels.written.format(block.writeCount))
            if (block.allOk) add(labels.allOk)
            // 「重试后成功」只在确有失败时才有意义：全成功时不会出现
            val retried = block.retriedOkCount
            if (retried > 0) add(labels.retried.format(retried))
            if (block.elapsedMs >= MIN_ELAPSED_MS) {
                add(labels.elapsed.format(StepTime.human(block.elapsedMs)))
            }
        }

    /** 拼接成一行（中文间隔点，与界面其他地方一致）。 */
    fun line(block: ToolBlock, lastStepTitle: String?, labels: RunSummaryLabels): String =
        facts(block, lastStepTitle, labels).joinToString(" · ")
}

/**
 * 折叠块的两态。只单向前进：RUNNING → DONE，不存在回退路径。
 */
internal enum class RunFoldPhase { RUNNING, DONE }

/** 折叠块的文案模板：界面用 `stringResource` 取好传进来，拼装保持纯函数（可 JVM 单测）。 */
internal data class RunFoldLabels(
    /** 「执行中 · %1$d/%2$d」：轮次进度。 */
    val runningTitle: String,
    /** 「已 %1$d 步 · 工具 %2$d 次」。 */
    val runningStats: String,
    /** 「正在执行：%1$s」。 */
    val runningNow: String,
    /** 「执行过程 · %1$d 步 · 工具 %2$d 次」。 */
    val doneTitle: String,
    val allOk: String,
    /** 「%1$d 次失败」。 */
    val failed: String,
    /**
     * 「思考共 %1$s」：**模板串**，界面用 `stringResource(R.string.runfold_sub_thinking)`
     * 取好传入，`%1$s` 位置由 [StepTime.human] 的结果填充。放在字段末尾是为了不让既有
     * 位置参数构造发生错位（新增字段不改动前面字段的顺序）。
     */
    val thinkingTotal: String
)

/**
 * 「执行过程」折叠块的状态判定与折叠态文案。
 *
 * 折叠态就两行且**形状不随轮次增长而变**：第一行标题（运行中是轮次进度 +
 * 正在执行什么，结束时定格为「执行过程 · N 步 · 工具 K 次 · 成败」），第二行是
 * 累计统计（只存在于运行态）。已完成的步骤在折叠态一律不渲染，只进计数。
 *
 * 展开与否**只由用户点击决定**（[showDetail]）：任何自动展开/自动收起都会在
 * 每轮边界造成「放出去又收回来」的闪烁，故这里刻意不留运行态入参。
 */
internal object RunFold {

    /**
     * 块阶段：只前进不回退。
     *
     * @param rawRunning 当前是否正在跑（块内含 runningMessageId 那一轮）
     * @param settled 本块此前是否已定格为完成；为 true 后不再回到 [RunFoldPhase.RUNNING]
     */
    fun phase(rawRunning: Boolean, settled: Boolean): RunFoldPhase =
        if (rawRunning && !settled) RunFoldPhase.RUNNING else RunFoldPhase.DONE

    /** 明细是否渲染：只看用户是否点开，与运行状态无关。 */
    fun showDetail(expanded: Boolean): Boolean = expanded

    /**
     * 尾部「正在执行」行是否保留（全局只保留一处「现在在干什么」）。
     *
     * 正在跑的那一轮落在执行块内时，块内副行原地刷新「正在执行：xxx」，尾部指示行退场；
     * 只有「正在跑的那一轮还不是中间轮」才由它兜底——首轮中间消息尚未落库、块还不存在，
     * 或最终回答正在流式输出（它不属于任何块）。
     *
     * @param lastAssistantIsIntermediate 最后一条助手消息是否为中间轮（带工具调用）
     */
    fun showRunningIndicator(
        assistantRunning: Boolean,
        lastAssistantIsIntermediate: Boolean?
    ): Boolean = assistantRunning && lastAssistantIsIntermediate != true

    /** 第一行标题：运行中=轮次进度+正在执行什么；完成=定格统计+成败。 */
    fun title(
        block: ToolBlock,
        phase: RunFoldPhase,
        currentRound: Int,
        maxRounds: Int,
        runningTool: String?,
        labels: RunFoldLabels
    ): String = when (phase) {
        RunFoldPhase.RUNNING -> listOfNotNull(
            if (maxRounds > 0) labels.runningTitle.format(currentRound, maxRounds) else null,
            runningTool?.takeIf { it.isNotBlank() }?.let { labels.runningNow.format(it) }
        ).joinToString(" · ")
        RunFoldPhase.DONE -> listOfNotNull(
            labels.doneTitle.format(block.rounds.size, block.callCount),
            outcome(block, labels)
        ).joinToString(" · ")
    }

    /** 第二行副行：只在运行态存在，换步骤时原地改文字、不新增行。 */
    fun subtitle(block: ToolBlock, phase: RunFoldPhase, labels: RunFoldLabels): String? =
        when (phase) {
            // 运行态按「已跑多少步 → 工具多少次 → 成败 → 思考量」排列：前两项是进行中的
            // 量化，思考量放在末尾，用户扫一眼副行即可判断「模型是在想还是在动手」。
            RunFoldPhase.RUNNING -> listOfNotNull(
                labels.runningStats.format(block.rounds.size, block.callCount),
                outcome(block, labels),
                if (block.hasReasoning) {
                    labels.thinkingTotal.format(StepTime.human(block.reasoningMsTotal))
                } else null
            ).joinToString(" · ")
            RunFoldPhase.DONE -> null
        }

    /** 成败片段：无调用时返回 null（空块不说「全部成功」）。 */
    fun outcome(block: ToolBlock, labels: RunFoldLabels): String? = when {
        block.calls.isEmpty() -> null
        block.failedCount > 0 -> labels.failed.format(block.failedCount)
        else -> labels.allOk
    }
}

/** 毫秒 → 人读时长（纯函数）。 */
internal object StepTime {

    fun human(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        return when {
            safe < 1000L -> "${safe}ms"
            safe < 60_000L -> String.format(java.util.Locale.ROOT, "%.1fs", safe / 1000.0)
            else -> {
                val totalSec = safe / 1000L
                val min = totalSec / 60
                val sec = totalSec % 60
                if (sec == 0L) "${min}m" else "${min}m${sec}s"
            }
        }
    }
}

/** 一组 [AssistantRound] 的渲染布局：折叠的执行块 + 可选最终回答。 */
internal data class RunLayout(
    val blocks: List<ToolBlock>,
    val finalRound: AssistantRound?
) {
    /** 没有任何中间轮：退回逐轮平铺的旧路径（视觉与折叠前一致）。 */
    val isPlain: Boolean get() = blocks.isEmpty()
}

/**
 * 把一组的 [AssistantRound] 切成「执行块 + 最终回答」。
 *
 * 入参必须是 AssistantRun 里的轮次顺序（时间正序），
 * 且最终回答由 [MessageGrouping.isIntermediate] 判定（带 tool_calls = 中间轮）。
 */
internal object RunBlocks {

    /**
     * @param rounds 该组全部轮次（正序）
     * @param running 该组是否还在运行：运行中不合并早期阶段（用户要看得到过程），
     *   收尾后按 [MAX_VISIBLE_STAGES] 合并。false 时行为与改前完全一致。
     * @return 折叠布局；`blocks` 为空表示无需折叠
     */
    fun split(rounds: List<AssistantRound>, running: Boolean = false): RunLayout {
        if (rounds.isEmpty()) return RunLayout(emptyList(), null)

        // 一条工具调用轮都没有：整组就是单条回答（或异常终止的几条），不折叠
        val hasAnyToolRound = rounds.any { MessageGrouping.isIntermediate(it.message) }
        if (!hasAnyToolRound) return RunLayout(emptyList(), rounds.last())

        // 最终回答只能是时间序最后一条且不带工具调用的轮次；
        // 绝不向前倒扫命中更早的无工具过渡轮（如 NUDGE_RETRY），避免运行中在工具轮与流式占位轮之间反复闪现/缩回。
        val last = rounds.last()
        val finalRound = last.takeIf { !MessageGrouping.isIntermediate(it.message) }
        val intermediates = if (finalRound != null) rounds.dropLast(1) else rounds
        if (intermediates.isEmpty()) return RunLayout(emptyList(), finalRound ?: last)

        return RunLayout(stages(intermediates, running), finalRound)
    }

    /** 可见阶段数上限：更早的阶段并成一个折叠块，避免长任务把对话撑成几十段。 */
    const val MAX_VISIBLE_STAGES = 6

    /**
     * 运行中的可见阶段数软上限：比收尾后的 [MAX_VISIBLE_STAGES] 宽得多，但不是无上限。
     *
     * 判据理由：渲染容器是普通 Column、没有虚拟化，30+ 轮的阶段块会同时组合，叠加流式
     * 思考的逐 token 刷新就明显掉帧。20 足以覆盖绝大多数任务的全过程可见需求，超出部分
     * 只是提前进入收尾态的合并形态，不影响信息完整性。
     */
    private const val RUNNING_MAX_VISIBLE_STAGES = 20

    /**
     * 把中间轮切成「阶段」：每个**带叙述**的轮开一个新阶段，后面没说话的轮并进当前阶段。
     * 阶段数超过上限时，最早的若干阶段合成一块（叙述留在明细里）。
     *
     * @param running 运行中用 [RUNNING_MAX_VISIBLE_STAGES] 的软上限：上限内每个阶段单独成块，
     *   用户看得到它在推进；超出后最早的阶段仍合并成可点开的一块（不是丢弃），兼顾可见性与
     *   组合成本。
     */
    internal fun stages(intermediates: List<AssistantRound>, running: Boolean): List<ToolBlock> {
        fun narrated(round: AssistantRound) =
            MessageGrouping.narrationText(round.message.content) != null
        val groups = mutableListOf<MutableList<AssistantRound>>()
        intermediates.forEach { round ->
            if (groups.isEmpty() || narrated(round)) {
                groups += mutableListOf(round)
            } else {
                groups.last() += round
            }
        }
        val cap = if (running) RUNNING_MAX_VISIBLE_STAGES else MAX_VISIBLE_STAGES
        val blocks = if (groups.size <= cap) {
            groups.map { it to narrated(it.first()) }
        } else {
            val mergeCount = groups.size - (cap - 1)
            listOf(groups.take(mergeCount).flatten() to false) +
                groups.drop(mergeCount).map { it to narrated(it.first()) }
        }
        return blocks.mapIndexed { i, (rounds, surface) ->
            ToolBlock(rounds, i, surfaceNarration = surface)
        }
    }
}
