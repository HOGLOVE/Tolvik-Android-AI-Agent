package com.mobileagent.ui.chat

import com.mobileagent.model.ToolCallEntity

/**
 * 步骤行的一个显示单元（1.21.53）：单步，或「同类连续多步」合并成的一行。
 *
 * [items] 保留每步在原调用列表里的序号，界面展开合并行时据此取对应的截图与展开状态。
 */
internal data class StepGroup(
    /** [StepInfo.iconKeyFor] 的语义键（"read" / "shell" / …）。 */
    val kind: String,
    val items: List<IndexedValue<ToolCallEntity>>
) {
    /** 是否由多步合并而成（单步按原样渲染）。 */
    val isMerged: Boolean get() = items.size > 1

    val elapsedMs: Long get() = items.sumOf { it.value.elapsedMs }
}

/** 合并行标题模板，每条含一个 `%1$d`（步数）。界面用 `stringResource` 取好传入。 */
internal data class GroupLabels(
    val read: String,
    val write: String,
    val edit: String,
    val list: String,
    val search: String,
    val shell: String,
    val web: String
)

/**
 * 把相邻的同类成功步骤合并成一行：「读取了 5 个文件」「运行了 3 条命令」。
 *
 * 规则（纯函数，可 JVM 单测）：
 * 1. 只合并**相邻**且**类型相同**的调用；中间隔了别的类型就断开，保持时间顺序；
 * 2. 失败的调用永远单独成行——失败不能被折进「运行了 3 条命令」里看不见；
 * 3. 删除、建目录、子代理与未知工具不合并（每次都有各自的含义）。
 */
internal object StepGrouping {

    private val MERGEABLE = setOf("read", "file", "edit", "list", "search", "shell", "web")

    fun group(calls: List<ToolCallEntity>): List<StepGroup> {
        // Mutable builders avoid repeatedly copying an ever-growing items list when a long
        // task contains hundreds of adjacent reads/shell calls (the previous path was O(n²)).
        val kinds = mutableListOf<String>()
        val canMerge = mutableListOf<Boolean>()
        val itemsByGroup = mutableListOf<MutableList<IndexedValue<ToolCallEntity>>>()
        calls.forEachIndexed { index, call ->
            val kind = StepInfo.iconKeyFor(call.name)
            val mergeable = call.ok && kind in MERGEABLE
            val lastIndex = itemsByGroup.lastIndex
            val lastItems = itemsByGroup.getOrNull(lastIndex)
            if (mergeable && lastItems != null && canMerge[lastIndex] && kinds[lastIndex] == kind) {
                lastItems += IndexedValue(index, call)
            } else {
                kinds += kind
                canMerge += mergeable
                itemsByGroup += mutableListOf(IndexedValue(index, call))
            }
        }
        return kinds.indices.map { index ->
            StepGroup(kinds[index], itemsByGroup[index].toList())
        }
    }

    /**
     * 一个阶段的收尾标题：按类型汇总整段调用，如「读取了 3 个文件 · 运行了 2 条命令」。
     * 类型按首次出现的顺序，最多列 [maxParts] 类，超出补「 …」；没有可汇总的调用返回 null。
     */
    fun summary(calls: List<ToolCallEntity>, labels: GroupLabels, maxParts: Int = 3): String? {
        val counts = LinkedHashMap<String, Int>()
        calls.forEach { call ->
            val kind = StepInfo.iconKeyFor(call.name)
            if (kind in MERGEABLE) counts[kind] = (counts[kind] ?: 0) + 1
        }
        if (counts.isEmpty()) return null
        val parts = counts.entries.take(maxParts).mapNotNull { (kind, n) -> title(kind, n, labels) }
        return parts.joinToString(" · ") + if (counts.size > maxParts) " …" else ""
    }

    /** 合并行标题；不可合并的类型返回 null（调用方回退为单步标题）。 */
    fun title(kind: String, count: Int, labels: GroupLabels): String? = when (kind) {
        "read" -> labels.read
        "file" -> labels.write
        "edit" -> labels.edit
        "list" -> labels.list
        "search" -> labels.search
        "shell" -> labels.shell
        "web" -> labels.web
        else -> null
    }?.format(count)
}
