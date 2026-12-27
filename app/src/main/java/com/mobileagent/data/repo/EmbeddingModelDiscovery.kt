package com.mobileagent.data.repo

/**
 * Embedding 模型名的「候选发现」纯函数（无网络、无 Android 依赖，可直接单测）。
 *
 * 存在的理由：`/models` 的响应只有 `id/object/created/owned_by`，协议层**没有**任何
 * 「这是 chat 模型还是 embedding 模型」的字段；不少兼容供应商甚至根本不返回 embedding
 * 模型，或者干脆不支持 `/models`。所以这里只做两件事：
 *
 * 1. [rankCandidates]：按模型名里的通用词族特征挑出「像 embedding 的」排在前面，
 *    给用户一个可点的候选列表，减少手敲模型名的机会；
 * 2. 真正「这个模型能不能用」永远以一次真实 `/embeddings` 请求的结果为准
 *    （见 SettingsViewModel 的探测逻辑），本文件不猜测、不宣称可用。
 *
 * 注意：这里的匹配规则是**模型名层面的通用词族**（embedding / bge / gte / e5 等，
 * 跨供应商通用），不含任何具体供应商或插件的特判。
 */
internal object EmbeddingModelDiscovery {

    /**
     * 命中即视为「强 embedding 信号」的词族（小写比较）。
     *
     * 这些词族在 OpenAI 兼容生态里几乎只用于向量模型，不会误伤 chat 模型：
     * - `embedding` / `embed`：OpenAI `text-embedding-3-small`、`nomic-embed-text` 等；
     * - `bge`：BAAI BGE 系列（bge-m3、bge-large-zh）；
     * - `gte`：Alibaba GTE 系列；
     * - `e5`：intfloat/multilingual-e5；
     * - `m3e` / `text2vec`：国内常见的开源向量模型；
     * - `voyage` / `jina-embed`：Voyage AI、Jina 的向量模型族。
     */
    private val STRONG_TOKENS = listOf(
        "embedding", "embed", "bge", "gte-", "e5-", "m3e", "text2vec", "voyage", "jina-embed"
    )

    /**
     * 强信号之外的「弱信号」：名字里带这些也可能是向量模型，但确定性低，
     * 排在强信号之后（例如某些网关把向量模型命名为 `-vector` / `-dense`）。
     */
    private val WEAK_TOKENS = listOf("vector", "dense")

    /**
     * 明确是「非 embedding」的模型族：命中即排除，强信号也救不回来。
     *
     * 这些能力（语音、图像、审核、重排）与向量检索是互斥的模型族，
     * 名字里再带 embedding 字样也不可能是能算向量的模型。
     */
    private val HARD_NEGATIVE_TOKENS = listOf(
        "whisper", "tts", "speech", "audio", "dall-e", "dalle", "image", "video",
        "moderation", "rerank", "vision", "omni", "coder"
    )

    /**
     * 「歧义」词族：**只有**在同时命中强 embedding 信号时才放行。
     *
     * 这里踩过坑：`instruct` / `chat` 曾与上面同级硬排除，结果把
     * `gte-Qwen2-7B-instruct`、`e5-mistral-7b-instruct` 这类**本身就是向量模型**的
     * 模型误杀了——「instruct 微调过的向量模型」是常见命名，不能当反证。
     * 因此改成条件排除：`gte-Qwen2-7B-instruct` 命中 `gte-` 强信号 → 保留；
     * `qwen2.5-instruct` 无强信号 → 排除。
     */
    private val AMBIGUOUS_TOKENS = listOf("instruct", "chat")

    /** 这条模型名看起来是不是向量模型。 */
    fun looksLikeEmbedding(id: String): Boolean {
        val lower = id.trim().lowercase()
        if (lower.isEmpty()) return false
        if (HARD_NEGATIVE_TOKENS.any { lower.contains(it) }) return false
        val strong = STRONG_TOKENS.any { lower.contains(it) }
        if (!strong) {
            // 弱信号单独成立时，只要名字里还有 chat/instruct 就按对话模型处理，
            // 避免把 `qwen-plus-chat` 之类误当向量模型。
            if (AMBIGUOUS_TOKENS.any { lower.contains(it) }) return false
            return WEAK_TOKENS.any { lower.contains(it) }
        }
        return true
    }

    /**
     * 从 `/models` 的 id 列表里挑出候选，按「强信号优先、短名优先、字典序」排序。
     *
     * 只做排序与筛选，**不改变候选集合的语义**：调用方拿到的每个候选都仍需一次真实
     * `/embeddings` 请求验证才能宣称可用。
     */
    fun rankCandidates(ids: List<String>): List<String> {
        return ids.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .filter { looksLikeEmbedding(it) }
            .distinct()
            .sortedWith(
                compareByDescending<String> { id -> isStrong(id) }
                    .thenBy { it.length }
                    .thenBy { it }
            )
            .toList()
    }

    private fun isStrong(id: String): Boolean {
        val lower = id.trim().lowercase()
        if (HARD_NEGATIVE_TOKENS.any { lower.contains(it) }) return false
        return STRONG_TOKENS.any { lower.contains(it) }
    }
}
