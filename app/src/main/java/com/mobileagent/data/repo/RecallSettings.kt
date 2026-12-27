package com.mobileagent.data.repo

import com.mobileagent.model.MEMORY_FACT
import com.mobileagent.model.MEMORY_OTHER
import com.mobileagent.model.MEMORY_PREF
import com.mobileagent.model.MEMORY_PROJECT

/**
 * 记忆检索配置的**界面侧**纯函数（解析 / 排序 / 归一化），便于单测。
 *
 * 之前这些值只有 prefs 键和 [MemoryRecallConfig] 数据类，用户完全改不到；
 * 这个文件承载「用户输入文本 → 结构化配置」的全部转换，不碰 Compose、不碰 prefs，
 * 所以每条分支都能直接单测。
 */
object RecallSettings {

    /** 界面上可排序的全部类别，顺序即默认优先级（偏好在前：多数人最常命中）。 */
    val DEFAULT_ORDER: List<String> =
        listOf(MEMORY_PREF, MEMORY_FACT, MEMORY_PROJECT, MEMORY_OTHER)

    /** 触发词输入框每行的分隔符：类别与词之间用冒号（中英文都收）。 */
    private val CATEGORY_SEPARATORS = charArrayOf(':', '：')

    /** 同一类别内多个触发词的分隔符（中英文逗号、顿号、空格都算）。 */
    private val WORD_SEPARATORS = Regex("[、,，;；\\s]+")

    /** 单条触发词的字符上限：太长的词几乎不可能命中，只会拖慢打分。 */
    const val MAX_TRIGGER_WORD_CHARS = 24

    /**
     * 把 prefs 里的类别顺序补全成「所有类别各一次」的完整列表。
     *
     * prefs 里可能只存了用户动过的几个类别（或残留了已废弃的类别名），
     * 直接拿去排序会让没列出的类别失去加成。这里：合法类别按用户顺序在前，
     * 其余按 [DEFAULT_ORDER] 补齐，未知类别丢弃。
     */
    fun normalizeOrder(order: List<String>): List<String> {
        val known = DEFAULT_ORDER.toSet()
        val picked = order.map { it.trim() }.filter { it in known }.distinct()
        return picked + DEFAULT_ORDER.filterNot { it in picked }
    }

    /**
     * 单步移动：把 [category] 与相邻项交换。
     *
     * @param delta -1 上移，+1 下移；越界时原样返回（界面上的按钮同时会置灰，
     *   这里再兜一层是为了防止快速连点在越界时把列表弄乱）。
     */
    fun move(order: List<String>, category: String, delta: Int): List<String> {
        val list = normalizeOrder(order)
        val index = list.indexOf(category)
        if (index < 0) return list
        val target = index + delta
        if (target !in list.indices) return list
        return list.toMutableList().apply {
            this[index] = list[target]
            this[target] = list[index]
        }
    }

    /**
     * 解析触发词文本，形如：
     * ```
     * pref: 简洁、详细
     * fact：BusyBox
     * ```
     *
     * 返回 [Result]：失败时带**行号**（从 1 起）与原因码，界面据此提示到具体某一行，
     * 而不是笼统一句「格式错误」。空行与 `#` 开头的行直接忽略。
     */
    fun parseTriggers(text: String): Result<Map<String, List<String>>> {
        val out = LinkedHashMap<String, MutableList<String>>()
        text.lineSequence().forEachIndexed { index, raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
            val lineNo = index + 1
            val cut = line.indexOfFirst { it in CATEGORY_SEPARATORS }
            if (cut <= 0 || cut == line.lastIndex) {
                return Result.failure(TriggerParseError(lineNo, TriggerErrorKind.FORMAT))
            }
            val category = line.substring(0, cut).trim()
            if (category !in DEFAULT_ORDER) {
                return Result.failure(
                    TriggerParseError(lineNo, TriggerErrorKind.UNKNOWN_CATEGORY, category)
                )
            }
            val words = line.substring(cut + 1)
                .split(WORD_SEPARATORS)
                .map { it.trim().take(MAX_TRIGGER_WORD_CHARS) }
                .filter { it.isNotEmpty() }
            if (words.isEmpty()) {
                return Result.failure(TriggerParseError(lineNo, TriggerErrorKind.FORMAT))
            }
            out.getOrPut(category) { mutableListOf() }.addAll(words)
        }
        return Result.success(
            out.mapValues { (_, words) -> words.distinct() }.filterValues { it.isNotEmpty() }
        )
    }

    /**
     * 把触发词映射回文本框内容（反向操作，保证「打开界面时看到的就是存着的东西」）。
     * 类别顺序按 [DEFAULT_ORDER]，同类别内词序保持原样。
     */
    fun formatTriggers(triggers: Map<String, List<String>>): String =
        DEFAULT_ORDER.mapNotNull { category ->
            val words = triggers[category].orEmpty().filter { it.isNotBlank() }
            if (words.isEmpty()) null else "$category: ${words.joinToString("、")}"
        }.joinToString("\n")

    /** 类别 → 触发词的合并：新增一条不覆盖同类别已有词。 */
    fun withTrigger(triggers: Map<String, List<String>>, category: String, word: String): Map<String, List<String>> {
        val value = word.trim().take(MAX_TRIGGER_WORD_CHARS)
        if (value.isEmpty() || category !in DEFAULT_ORDER) return triggers
        val current = triggers[category].orEmpty()
        if (value in current) return triggers
        return triggers + (category to (current + value))
    }
}

/** 触发词解析失败的类别。界面按类型取不同文案。 */
enum class TriggerErrorKind { FORMAT, UNKNOWN_CATEGORY }

/** 触发词解析失败：带行号，好让提示指到具体某一行。 */
data class TriggerParseError(
    val lineNo: Int,
    val kind: TriggerErrorKind,
    val category: String = ""
) : Exception("triggers line $lineNo: $kind")
