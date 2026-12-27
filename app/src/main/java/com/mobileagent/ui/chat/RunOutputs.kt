package com.mobileagent.ui.chat

import com.mobileagent.model.ToolCallEntity
import com.mobileagent.util.WireJson
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** 一次任务产出的一个文件。 */
internal data class OutputFile(
    val path: String,
    /** true = 本次有过 write_file（新建或覆盖）；false = 只做过 edit_file（局部修改）。 */
    val written: Boolean
) {
    /** 文件名（路径最后一段）。 */
    val name: String get() = path.trimEnd('/').substringAfterLast('/')

    /** 所在目录（不含文件名）；没有目录部分时为空串。 */
    val dir: String get() = path.trimEnd('/').substringBeforeLast('/', "")
}

/**
 * 从一次任务的工具调用里提取「产出文件」，用于最终回答下方的产出卡片（1.21.53）。
 *
 * 规则（纯函数，可 JVM 单测）：
 * - 只看成功的 `write_file` / `edit_file`，路径取参数里的 `path`；
 * - 同一路径只出现一次，按**首次出现**的顺序；有过 write_file 就算「写入」；
 * - 之后又被成功 `delete_file` 的路径不算产出（文件已经不在了）。
 */
internal object RunOutputs {

    /** 卡片最多直接列出的文件数，其余折成「还有 N 个」。 */
    const val MAX_SHOWN = 5
    /** 每次渐进展开的批量，避免长任务一次性创建数百个文件行。 */
    const val PAGE_SIZE = 20

    /** 当前批次后仍有文件时返回下一批可见数量；结果始终限制在 total 内。 */
    fun nextVisibleCount(total: Int, current: Int): Int =
        (current.coerceAtLeast(0) + PAGE_SIZE).coerceAtMost(total.coerceAtLeast(0))

    private val json = WireJson.parsing

    fun extract(calls: List<ToolCallEntity>): List<OutputFile> {
        val files = LinkedHashMap<String, Boolean>()
        calls.forEach { call ->
            if (!call.ok) return@forEach
            val path = pathOf(call.argsJson) ?: return@forEach
            when (call.name) {
                "write_file" -> files[path] = true
                "edit_file", "apply_patch" -> if (path !in files) files[path] = false
                "delete_file" -> files.remove(path)
            }
        }
        return files.map { (path, written) -> OutputFile(path, written) }
    }

    private fun pathOf(argsJson: String): String? = runCatching {
        val value = json.parseToJsonElement(argsJson).jsonObject["path"] as? JsonPrimitive
        value?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
    }.getOrNull()
}
