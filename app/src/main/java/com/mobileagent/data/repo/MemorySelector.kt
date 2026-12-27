package com.mobileagent.data.repo

import com.mobileagent.model.MemoryEntity
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 记忆检索配置（来自 prefs，见 [com.mobileagent.data.prefs.SettingsStore.memoryRecallConfig]）。
 *
 * 抽成数据类而不是直接读 prefs：检索是纯函数，可单测；prefs 解析只在一处。
 */
data class MemoryRecallConfig(
    /** 类别检索顺序（靠前 = 更相关）。未列出的类别排在最后。 */
    val categoryOrder: List<String> = emptyList(),
    /** 触发词标签：类别 → 触发词列表。命中即视为强相关。 */
    val triggers: Map<String, List<String>> = emptyMap(),
    /** 最多注入几条。 */
    val topK: Int = DEFAULT_TOP_K,
    /** 同一类别最多占几条，防同类把名额吃光。 */
    val perCategoryQuota: Int = DEFAULT_PER_CATEGORY_QUOTA,
    /**
     * 注入内容的总字符预算（1.21.18 新增）。
     *
     * 从「按条数截断」改成「按字符预算截断」：一条长记忆（几千字的强制工作流）就能吃掉
     * 半个上下文，条数相同而体量差十倍。按分数从高到低整条累加，放不下就停，不切半条。
     */
    val budgetChars: Int = DEFAULT_BUDGET_CHARS
) {
    companion object {
        const val DEFAULT_TOP_K = 8
        const val DEFAULT_PER_CATEGORY_QUOTA = 3
        /** 800 字符 ≈ 8 条短记忆或 1 条长记忆 + 若干短条目，是实测比较稳的量级。 */
        const val DEFAULT_BUDGET_CHARS = 800

        /**
         * 三个可配置项的合法值域（1.23.99）。
         *
         * 存在的理由是「界面与存储各写一份约束」这个历史坑：界面步进器限 1..20，
         * 而 setMemoryTopK 放行到 50，于是从模型工具通道写进 50 之后，步进器的
         * `enabled = value < range.last` 判定为 false——加号永久变灰，用户再也调不回来。
         * 值域只留这一份定义，界面与存储都引用它，两边就不可能再各说各话。
         */
        val TOP_K_RANGE = 1..50
        val PER_CATEGORY_QUOTA_RANGE = 1..20
        /** 下限 200：再低会被固定开销吃光，变成「一条都注不进去」。 */
        val BUDGET_RANGE = 200..8000
    }
}

/** 检索结果：条目 + 分数 + 命中原因（reasons 供「记忆可见化」与排查用，不参与排序）。 */
data class ScoredMemory(
    val memory: MemoryEntity,
    val score: Double,
    val reasons: List<String>
)

/**
 * 记忆检索（纯函数，无向量库、无新依赖）。
 *
 * 旧行为是「触发词 → 分词命中数 → pinned → 类别顺序」四路加总，检索面只有字面完全一致的词，
 * 中文长句几乎打不中；1.21.18 起改为：
 *
 * 1. **查询扩展**：原分词 ∪ 中文相邻二元组（bigram），后者救「老张今天在发布流程上踩坑」这类
 *    整段无空格的中文查询——分词把整句当一个词，只有 bigram 能命中记忆里的「发布」。
 * 2. **IDF 加权**：`ln(1 + N/(1+df))`，命中「用户」「项目」这种满库都有的词加得少，
 *    命中「BusyBox」「--include」这种稀有词加得多。
 * 3. **字段权重**：正文 1.0 / 关键词 0.6 / 类别 0.2。
 * 4. **置信度缩放**：词面分 × `0.6 + 0.4×confidence/100`，自动抽取的低置信记忆自然靠后；
 *    触发词、pinned、类别顺序三项**不**缩放，保证强信号不会被低置信度压掉。
 * 5. **使用次数轻加权**：`min(0.15, useCount × 0.01)`，只加不减，封顶 0.15。
 * 6. **字符预算**：见 [MemoryRecallConfig.budgetChars]。
 *
 * 分数上限：词面项封顶 [SCORE_TERM]（2.0），因此触发词（3.0）永远压过任何词面命中，
 * 而词面命中（最低约 1.38）又压过 pinned（1.0）——量级顺序是刻意设计的，改常量前先看这里的说明。
 */
object MemorySelector {

    /** 触发词命中的权重：高于词面命中，因为触发词是用户自己标注的强信号。 */
    private const val SCORE_TRIGGER = 3.0
    /** 词面命中的分数上限（单条记忆最多加这么多）。 */
    private const val SCORE_TERM = 2.0

    /**
     * 词面/语义两路权重（本轮 P2-2 B 引入）。
     *
     * 两者之和为 1.0：只用词面时（退化路径）等价于改造前的 `SCORE_TERM * normalized`，
     * 因此历史记忆的分数一分不变；启用语义时按 6:4 混合，词面仍是主体，
     * 避免纯语义把「字面完全无关但向量相近」的记忆顶上来。
     */
    private const val W_LEXICAL = 0.6
    private const val W_SEMANTIC = 0.4

    private const val SCORE_PINNED = 1.0
    /** 类别顺序加分的步长：排第 i 位的类别加 (0.5 - i*0.05)，保证靠前的一定更高。 */
    private const val SCORE_ORDER_BASE = 0.5
    private const val SCORE_ORDER_STEP = 0.05

    /** 字段权重：正文最重，关键词次之，类别名只作弱提示。 */
    private const val FIELD_CONTENT = 1.0
    private const val FIELD_KEYWORDS = 0.6
    private const val FIELD_CATEGORY = 0.2

    /** 使用次数轻加权：每次 +0.01，封顶 0.15（约等于 1/7 个 pinned）。 */
    private const val USAGE_PER_USE = 0.01
    private const val USAGE_BONUS_CAP = 0.15

    /** 每条注入项在提示词里的额外开销（"- " 前缀与换行），算进字符预算。 */
    private const val INJECT_ITEM_OVERHEAD = 8

    /** 编号、行分隔符等注入块固定开销（头部/尾部长度在预算里另算）。 */
    private const val INJECT_FIXED_OVERHEAD = 16

    /**
     * 预算再紧也得给至少一条留位置，避免扣完固定开销后变成 0 而一条都注不进去。
     *
     * 直接引用 [MemoryRecallConfig.BUDGET_RANGE] 的下限而不是再写一个 200：
     * 这两个数说的是同一件事，分开定义就会出现「界面允许 200、选记忆时又按别的数兜底」。
     */
    private val MIN_BUDGET_CHARS = MemoryRecallConfig.BUDGET_RANGE.first

    /**
     * 选出发给模型的记忆。
     *
     * @param all 当前助手可用的启用记忆（未启用的已在上游过滤，这里再兜一层）
     * @param query 本轮用户输入 + 最近几轮文本；空串时退化为「pinned → 类别顺序 → 更新时间」
     */
    fun select(
        all: List<MemoryEntity>,
        query: String,
        config: MemoryRecallConfig
    ): List<MemoryEntity> = selectDetailed(all, query, config).map { it.memory }

    /**
     * 同 [select]，但带回每条的分与命中原因。
     *
     * 注入路径要拿 id 做「命中回写」（useCount/lastUsedAt），而调试与「记忆可见化」
     * 需要知道为什么这条被选中，所以保留打分明细而不是只返回条目。
     */
    fun selectDetailed(
        all: List<MemoryEntity>,
        query: String,
        config: MemoryRecallConfig,
        /** 查询侧向量；null = 未启用向量通道，打分退化为纯词面（与改造前逐值一致）。 */
        queryVector: FloatArray? = null,
        /** 当前配置的嵌入模型名；与记忆自身 embeddingModel 不一致的旧向量作废。 */
        currentEmbeddingModel: String? = null,
        predecodedVectors: Map<Long, FloatArray>? = null
    ): List<ScoredMemory> {
        if (all.isEmpty()) return emptyList()
        val topK = config.topK.takeIf { it > 0 } ?: MemoryRecallConfig.DEFAULT_TOP_K
        val quota = config.perCategoryQuota.takeIf { it > 0 }
            ?: MemoryRecallConfig.DEFAULT_PER_CATEGORY_QUOTA
        val rawBudget = config.budgetChars.takeIf { it > 0 } ?: MemoryRecallConfig.DEFAULT_BUDGET_CHARS
        // 预算要扣掉注入块的固定开销（头部/尾部/编号），否则线上拼出来的整段会超出设定值。
        val budget = (rawBudget - MemoryInjection.HEADER.length - MemoryInjection.FOOTER.length -
            INJECT_FIXED_OVERHEAD).coerceAtLeast(MIN_BUDGET_CHARS)

        // 已推翻（supersededBy 非空）与已过期的记忆不参与检索：
        // 旧结论保留在库里可追溯，但绝不能继续注入给模型。
        val now = System.currentTimeMillis()
        val enabled = all.filter { memory ->
            val expiresAt = memory.expiresAt ?: 0L
            memory.enabled && memory.supersededBy == null && (expiresAt <= 0L || expiresAt > now)
        }
        if (enabled.isEmpty()) return emptyList()

        val terms = expandTerms(query)
        val ranked: List<ScoredMemory> = if (terms.isEmpty() && queryVector == null) {
            // 无可用词面/向量查询：pinned 优先，其次类别顺序，最后按更新时间新→旧。
            enabled
                .sortedWith(
                    compareByDescending<MemoryEntity> { it.pinned }
                        .thenBy { rankOrLast(it.category, config.categoryOrder) }
                        .thenByDescending { it.updatedAt }
                )
                .map { ScoredMemory(it, 0.0, emptyList()) }
        } else {
            val normalizedQuery = query.lowercase()
            val indexed = enabled.map {
                IndexedMemory(
                    memory = it,
                    contentLower = it.content.lowercase(),
                    keywordsLower = it.keywords.lowercase(),
                    categoryLower = it.category.lowercase(),
                )
            }
            val df = documentFrequency(indexed, terms)
            indexed
                .map {
                    score(
                        it, normalizedQuery, terms, df, indexed.size, config,
                        queryVector = queryVector,
                        currentEmbeddingModel = currentEmbeddingModel,
                        predecodedVector = predecodedVectors?.get(it.memory.id)
                    )
                }
                .sortedWith(
                    compareByDescending<ScoredMemory> { it.score }
                        .thenByDescending { it.memory.pinned }
                        .thenBy { rankOrLast(it.memory.category, config.categoryOrder) }
                        .thenByDescending { it.memory.updatedAt }
                )
        }

        val quoted = applyQuota(ranked, quota)
        return takeWithinBudget(quoted, topK, budget)
    }

    private class IndexedMemory(
        val memory: MemoryEntity,
        val contentLower: String,
        val keywordsLower: String,
        val categoryLower: String,
    )

    /** 加总各类信号。强信号（触发词/pinned/类别）不乘置信度系数，只有词面分乘。 */
    private fun score(
        indexed: IndexedMemory,
        normalizedQuery: String,
        terms: List<String>,
        df: Map<String, Int>,
        docCount: Int,
        config: MemoryRecallConfig,
        queryVector: FloatArray? = null,
        currentEmbeddingModel: String? = null,
        predecodedVector: FloatArray? = null
    ): ScoredMemory {
        val memory = indexed.memory
        val reasons = ArrayList<String>(4)
        val content = indexed.contentLower
        val keywords = indexed.keywordsLower
        val categoryText = indexed.categoryLower

        var covered = 0.0
        var hits = 0
        for (term in terms) {
            val weight = when {
                content.contains(term) -> FIELD_CONTENT
                keywords.contains(term) -> FIELD_KEYWORDS
                categoryText.contains(term) -> FIELD_CATEGORY
                else -> 0.0
            }
            if (weight > 0.0) {
                covered += idf(term, df, docCount) * weight
                hits++
            }
        }
        var score = 0.0
        // 语义候选不应被「至少命中一个词面词」这个条件挡住：Embedding 的主要价值
        // 正是召回措辞不同但语义接近的记忆。没有向量时仍严格退化为原词面分数。
        val memoryVector = queryVector?.let {
            predecodedVector ?: MemoryVector.usableVector(memory, currentEmbeddingModel)
        }
        if (hits > 0 || memoryVector != null) {
            // sqrt 阻尼：命中越多越相关，但长查询不能凭条数刷分；整体封顶 SCORE_TERM。
            val normalized = if (hits > 0) {
                (covered / sqrt(hits.toDouble())).coerceAtMost(1.0)
            } else 0.0
            val confidenceFactor = 0.6 + 0.4 * (memory.confidence.coerceIn(0, 100) / 100.0)
            // 无向量/维度不符/模型不一致时退化成纯词面；有向量时即使零词面命中
            // 也保留语义分，支持跨措辞召回。
            val cosinePart = if (memoryVector != null) {
                MemoryVector.cosine(requireNotNull(queryVector), memoryVector)?.coerceIn(0.0, 1.0) ?: normalized
            } else normalized
            score = SCORE_TERM * (W_LEXICAL * normalized + W_SEMANTIC * cosinePart) * confidenceFactor
            if (hits > 0) reasons += "term:$hits"
            if (memoryVector != null) reasons += "vec"
        }

        val triggers = config.triggers[memory.category].orEmpty()
        if (triggers.any { it.isNotBlank() && normalizedQuery.contains(it.lowercase()) }) {
            score += SCORE_TRIGGER
            reasons += "trigger"
        }

        if (memory.pinned) {
            score += SCORE_PINNED
            reasons += "pinned"
        }

        val rank = categoryRank(memory.category, config.categoryOrder)
        if (rank >= 0) {
            score += (SCORE_ORDER_BASE - rank * SCORE_ORDER_STEP).coerceAtLeast(0.0)
            reasons += "order"
        }

        val usage = min(USAGE_BONUS_CAP, memory.useCount.coerceIn(0, 10_000) * USAGE_PER_USE)
        if (usage > 0.0) {
            score += usage
            reasons += "usage"
        }

        return ScoredMemory(memory, score, reasons)
    }

    /**
     * 类别顺序索引：未配置或未列出的类别返回 -1（不参与加分）。
     *
     * 注意 -1 只是「没有顺序分」，排序时必须用 [rankOrLast] 换成 Int.MAX_VALUE 才排到最后：
     * 直接拿 -1 进升序比较会让未列出的类**排最前**（历史实现就踩过这个坑）。
     */
    fun categoryRank(category: String, order: List<String>): Int = order.indexOf(category)

    private fun rankOrLast(category: String, order: List<String>): Int {
        val rank = categoryRank(category, order)
        return if (rank < 0) Int.MAX_VALUE else rank
    }

    /** 按类别配额截取：保留原顺序（此时已是分数降序），同类超配额的丢弃。 */
    private fun applyQuota(sorted: List<ScoredMemory>, quota: Int): List<ScoredMemory> {
        val used = HashMap<String, Int>(8)
        val out = ArrayList<ScoredMemory>(sorted.size)
        for (item in sorted) {
            val key = item.memory.category
            val count = used[key] ?: 0
            if (count < quota) {
                used[key] = count + 1
                out += item
            }
        }
        return out
    }

    /**
     * 按字符预算整条截断：顺序已定，放不下就停（不切半条，也不跳过去再捡短的）。
     * 至少保留 1 条——第一条是个超长记忆时也要注入，否则「命中了却什么都不给」更难解释。
     *
     * 1.21.34 P1：pinned 条目豁免预算（硬上限 [PINNED_ITEM_MAX_CHARS]，允许它作为
     * 第一个超预算条目注入）——工作流约束类长记忆不该被 800 字符预算截死。
     */
    private fun takeWithinBudget(
        sorted: List<ScoredMemory>,
        topK: Int,
        budgetChars: Int
    ): List<ScoredMemory> {
        val out = ArrayList<ScoredMemory>(min(topK, sorted.size))
        var used = 0
        for (item in sorted) {
            if (out.size >= topK) break
            val cost = item.memory.content.length + INJECT_ITEM_OVERHEAD
            val pinnedExempt = item.memory.pinned && out.all { !it.memory.pinned } &&
                cost <= PINNED_ITEM_MAX_CHARS
            if (out.isNotEmpty() && !pinnedExempt && used + cost > budgetChars) break
            out += item
            used += cost
        }
        return out
    }

    /** pinned 豁免条目的长度硬上限（超过照旧按预算截断处理）。 */
    private const val PINNED_ITEM_MAX_CHARS = 2_000

    /** 查询扩展：分词 ∪ 中文相邻二元组 ∪ 同义扩展，去重后截断。 */
    fun expandTerms(query: String): List<String> {
        val out = LinkedHashSet<String>()
        out.addAll(tokenize(query))
        // 同义词放在 bigram 之前：同义词来自显式表、数量有限且价值最高，
        // 若放在最后，长查询把 MAX_TERMS 占满时扩展词会被静默丢掉。
        out.addAll(synonymExpansion(query))
        out.addAll(cjkBigrams(query))
        return out.take(MAX_TERMS)
    }

    /**
     * 同义词表（双向匹配，全部小写）。
     *
     * 存在的理由是 [cjkBigrams] 的能力边界：[cjkBigrams] 只能救「同一个词被整段吞掉」，
     * 对**无公共字的同义表达**完全无能为力——「部署流程」的 bigram 是 部署/署流/流程，
     * 「上线步骤」是 上线/线步/步骤，两者交集为空；分词也都只有整句。
     * 于是用户说「上线」、记忆里写「部署」时，词面通道必然 miss。
     *
     * 只收**真同义**（可互换而不改变断言真假），不收近义/上下位：
     * 「部署/上线/发布」可以互换，「优化/重构」不行——后者互换会把结论改错。
     */
    private val SYNONYM_PAIRS: List<Pair<String, String>> = listOf(
        "部署" to "上线",
        "发布" to "上线",
        "报错" to "异常",
        "错误" to "异常",
        "配置" to "设置",
        "编译" to "构建",
        "单测" to "测试",
        "提交" to "commit",
        "分支" to "branch",
        "缓存" to "cache",
        "数据库" to "database",
        "签名" to "sign",
        "版本号" to "versioncode",
        "内存" to "memory",
        "网关" to "gateway",
        "队列" to "queue",
        "部署" to "deploy"
    )

    /**
     * 同义扩展：命中任一侧就把另一侧也作为 term 参与打分。
     *
     * 只做「加词」不做「换词」：原词照旧保留，扩展词只增加命中机会，
     * 不会让原本能命中的记忆失配（换词会造成这种回归）。
     * 返回的词与 [tokenize]/[cjkBigrams] 同口径（小写、去重），后续 hits/covered
     * 按「命中的 term 种类数」统计的语义因此不变。
     */
    private val asciiSynonymRegexes: Map<String, Regex> by lazy {
        SYNONYM_PAIRS
            .flatMap { (a, b) -> listOf(a, b) }
            .filter { term -> term.all { it.code < 128 } }
            .associateWith { term -> Regex("\b${Regex.escape(term)}\b") }
    }

    private fun matchesSynonymTerm(q: String, term: String): Boolean {
        val regex = asciiSynonymRegexes[term]
        return if (regex != null) regex.containsMatchIn(q) else q.contains(term)
    }

    fun synonymExpansion(query: String): List<String> {
        if (query.isBlank()) return emptyList()
        val q = query.lowercase()
        val out = LinkedHashSet<String>()
        for ((a, b) in SYNONYM_PAIRS) {
            if (matchesSynonymTerm(q, a)) out += b else if (matchesSynonymTerm(q, b)) out += a
        }
        return out.toList()
    }

    /**
     * 中文相邻二元组：弥补 [tokenize] 不做中文分词。
     *
     * 只对**连续 ≥3 个汉字**的片段生效：2 个汉字的片段本身就是一个 token，再拆成 bigram 是重复。
     * 英文/数字/标点都是分隔符——中文夹杂英文时不能把两种语言的字符拼成跨语言的假词。
     */
    fun cjkBigrams(query: String): List<String> {
        if (query.isBlank()) return emptyList()
        val out = LinkedHashSet<String>()
        val run = StringBuilder()
        fun flush() {
            if (run.length >= 3) {
                for (i in 0 until run.length - 1) {
                    out += run.substring(i, i + 2)
                }
            }
            run.setLength(0)
        }
        for (ch in query.lowercase()) {
            if (isCjk(ch)) run.append(ch) else flush()
        }
        flush()
        return out.toList()
    }

    private fun isCjk(ch: Char): Boolean =
        ch.code in 0x4E00..0x9FFF || ch.code in 0x3400..0x4DBF

    /** 每个 term 在多少条记忆里出现过（正文或关键词算一次），用于 IDF。 */
    private fun documentFrequency(
        docs: List<IndexedMemory>,
        terms: List<String>
    ): Map<String, Int> {
        val df = HashMap<String, Int>(terms.size * 2)
        for (term in terms) {
            var count = 0
            for (doc in docs) {
                if (doc.contentLower.contains(term) ||
                    doc.keywordsLower.contains(term)
                ) {
                    count++
                }
            }
            df[term] = count
        }
        return df
    }

    /** idf = ln(1 + N/(1+df))：df 越大权重越低，且 df 取 0 时不会爆炸。 */
    private fun idf(term: String, df: Map<String, Int>, docCount: Int): Double {
        val appeared = df[term] ?: 0
        return ln(1.0 + docCount.toDouble() / (1.0 + appeared))
    }

    /**
     * 查询分词：按非字母数字切分，去掉单字符与常见虚词。
     * 中文不做分词（不引依赖），长中文片段靠 [cjkBigrams] 兜底。
     */
    fun tokenize(query: String): List<String> {
        if (query.isBlank()) return emptyList()
        return query.lowercase()
            .split(Regex("[^\\p{L}\\p{N}_]+"))
            .filter { it.length >= 2 && it !in STOP_WORDS }
            .distinct()
            .take(MAX_TERMS)
    }

    private val STOP_WORDS = setOf(
        "the", "and", "for", "with", "this", "that", "you", "are", "was", "have",
        "请", "帮我", "一下", "能否", "可以"
    )

    private const val MAX_TERMS = 40
}
