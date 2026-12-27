package com.mobileagent.agent

import com.mobileagent.model.SkillConfig

/**
 * 技能目录（拼进系统提示的那段“可用技能”清单）的渲染与相关性筛选。
 *
 * 为什么单独抽出来：这段文本是**每个新会话固定付出**的前缀开销，且随已装技能数线性增长，
 * 必须有一个可测的上限。抽成纯函数是为了能直接单测，不必拉起 ChatViewModel。
 *
 * 两段文本，两个位置，两套约束（1.23.97）：
 * - [render] 进**系统提示首段**：必须跨轮逐字一致才能命中前缀缓存（见 AgentRunner
 *   buildMessages 的注释），所以它只按传入顺序确定性输出，不做任何按输入变化的重排。
 * - [renderRelevant] 进**历史之后、本轮用户提问之前**的独立 system 消息：这一段本来
 *   就每轮不同（与记忆注入同通道），按相关性筛选不会伤到前缀缓存。
 */
internal object SkillCatalog {
    /** 单条技能行的字符上限。当前最长内置技能约 322 字符，取 400 保证正常技能零损失。 */
    const val MAX_LINE_CHARS = 400

    /** 整个目录的字符上限。当前 9 个内置技能合计 2075 字符，取 6000 留足余量。 */
    const val MAX_TOTAL_CHARS = 6_000

    const val HEADER = "\n\n可用的技能包（需要时用 skill 工具加载正文）："

    /** 相关性片段的首行。与系统提示那份目录刻意措辞不同，模型才知道这是本轮的优先项。 */
    const val RELEVANT_HEADER = "\n\n与本轮请求可能相关的技能（需要时用 skill 工具加载正文）："

    /**
     * 相关性片段的字符上限。
     *
     * 定 2000 而不是复用 [MAX_TOTAL_CHARS]：这一段是**每轮**付的钱（进历史之后的位置），
     * 而系统提示那份目录是**每会话**付一次。取 2000 约 5 条常规技能，够覆盖真实命中面。
     */
    const val MAX_RELEVANT_CHARS = 2_000

    /** 相关性筛选最多返回几条：再多也只是把系统提示那份目录抄一遍。 */
    const val DEFAULT_RELEVANT_TOP_K = 5

    /** 截断标记。 */
    private const val ELLIPSIS = "…"

    /** 名称命中的权重：名称是技能的选择依据，比描述更能说明「这条是不是用户要的」。 */
    private const val SCORE_NAME_EXACT = 6.0
    private const val SCORE_NAME_PART = 3.0
    private const val SCORE_DESCRIPTION = 1.0

    /** 单个查询最多展开多少个词项，防止超长输入把打分拖成平方级。 */
    private const val MAX_TERMS = 24

    /**
     * 渲染技能目录。
     *
     * 逐条按 `- <name>：<description>` 输出（每条以换行开头），单行过长截断，总量到顶就停下并
     * 用一行提示告知还有多少技能没列出来。纯函数：同样输入永远得到同样输出。
     */
    fun render(skills: List<SkillConfig>): String {
        if (skills.isEmpty()) return ""
        val sb = StringBuilder()
        sb.append(HEADER)
        var listed = 0
        for (skill in skills) {
            val line = buildLine(skill)
            // 累计长度会把下一行顶出上限就停止追加，剩余数量在下面统一提示
            if (sb.length + line.length > MAX_TOTAL_CHARS) break
            sb.append(line)
            listed++
        }
        val remaining = skills.size - listed
        if (remaining > 0) {
            // 这一行不受 MAX_TOTAL_CHARS 硬限制，但它本身很短（几十个字符），不会撑爆前缀
            sb.append("\n- …（另有 ").append(remaining).append(" 个技能未列出，用 skill 工具 list 查看全部）")
        }
        return sb.toString()
    }

    /**
     * 按本轮输入挑出最相关的技能，供 [renderRelevant] 注入。
     *
     * 复用记忆检索的思路（查询分词 + 中文二元组 + 字段权重），但不引入 IDF：
     * 技能库通常只有个位数到几十条，IDF 的统计意义不足以抵掉它的复杂度与不稳定。
     *
     * @param query 本轮用户输入；空白时返回空列表（调用方据此不注入这一段）
     * @return 按分数降序的技能；分数相同保持传入顺序（[sortedByDescending] 是稳定排序）。
     *         **无任何命中时返回空列表**——宁可不提，也不要拿「全都相关」的假信号误导模型。
     */
    fun selectRelevant(
        skills: List<SkillConfig>,
        query: String,
        topK: Int = DEFAULT_RELEVANT_TOP_K
    ): List<SkillConfig> {
        if (skills.isEmpty() || query.isBlank()) return emptyList()
        val terms = expandTerms(query)
        if (terms.isEmpty()) return emptyList()

        val scored = skills.map { skill ->
            val name = skill.name.lowercase()
            val description = skill.description.lowercase()
            var score = 0.0
            for (term in terms) {
                score += when {
                    name == term -> SCORE_NAME_EXACT
                    name.contains(term) -> SCORE_NAME_PART
                    description.contains(term) -> SCORE_DESCRIPTION
                    // 资源文件名（脚本名）也是选择依据：用户说「跑那个 check.sh」时只有它能命中
                    skill.resources.any { it.path.lowercase().contains(term) } -> SCORE_DESCRIPTION
                    else -> 0.0
                }
            }
            skill to score
        }
        return scored
            .filter { it.second > 0.0 }
            .sortedByDescending { it.second }
            .take(topK.takeIf { it > 0 } ?: DEFAULT_RELEVANT_TOP_K)
            .map { it.first }
    }

    /**
     * 渲染「本轮相关技能」片段；空列表返回空串，调用方据此跳过注入。
     *
     * 与 [render] 的差别不只是标题：这里**不输出「另有 N 个未列出」提示**——系统提示那份
     * 目录已经完整列过一遍，再说一次「还有 N 个」只会让模型重复去 list。
     */
    fun renderRelevant(skills: List<SkillConfig>): String {
        if (skills.isEmpty()) return ""
        val sb = StringBuilder()
        sb.append(RELEVANT_HEADER)
        var listed = 0
        for (skill in skills) {
            val line = buildLine(skill)
            if (sb.length + line.length > MAX_RELEVANT_CHARS) break
            sb.append(line)
            listed++
        }
        // 理论上一条都放不进预算时整段作废：只剩标题的片段只会让模型去找不存在的内容。
        // 实际不可达——buildLine 已把单行截到 MAX_LINE_CHARS(400)，远小于 MAX_RELEVANT_CHARS(2000)，
        // 首条必进。保留此判断是为了「预算常量将来被调小」时不至于退化成一个空标题。
        return if (listed == 0) "" else sb.toString()
    }

    /** 拼单条技能行，超过 [MAX_LINE_CHARS] 时截断并以省略号收尾（总长仍不超上限）。 */
    private fun buildLine(skill: SkillConfig): String {
        val raw = "\n- ${skill.name}：${skill.description}"
        if (raw.length <= MAX_LINE_CHARS) return raw
        var keep = MAX_LINE_CHARS - ELLIPSIS.length
        // 不要把一个代理对（emoji 等）切成两半，否则会出现乱码残字
        if (keep > 0 && Character.isHighSurrogate(raw[keep - 1])) keep--
        return raw.substring(0, keep) + ELLIPSIS
    }

    /**
     * 查询扩展：按非字母数字切分（小写），再给含汉字的长片段补相邻二元组。
     *
     * 二元组救的是「整段中文被当一个词」的老问题：用户说「帮我把技能列表排一下」，
     * 切分后是整句，只有 bigram 能命中技能描述里的「技能」「列表」。
     */
    private fun expandTerms(query: String): List<String> {
        val out = LinkedHashSet<String>()
        val tokens = query.lowercase().split(NON_WORD)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        for (token in tokens) {
            if (out.size >= MAX_TERMS) break
            out.add(token)
        }
        outer@ for (token in tokens) {
            if (out.size >= MAX_TERMS) break
            // 只对含汉字的token补 bigram；英文单词补二元组只会制造噪音（"sh"、"he"…）
            if (token.any { isCjk(it) }) {
                for (i in 0 until token.length - 1) {
                    if (out.size >= MAX_TERMS) break@outer
                    val pair = token.substring(i, i + 2)
                    if (pair.all { isCjk(it) }) out.add(pair)
                }
            }
        }
        return out.toList()
    }

    private val NON_WORD = Regex("[^\\p{L}\\p{N}_]+")

    private fun isCjk(c: Char): Boolean {
        val block = Character.UnicodeBlock.of(c)
        return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
            block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
            block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS ||
            block == Character.UnicodeBlock.HIRAGANA ||
            block == Character.UnicodeBlock.KATAKANA
    }
}
