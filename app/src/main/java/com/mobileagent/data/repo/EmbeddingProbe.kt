package com.mobileagent.data.repo

import kotlinx.coroutines.CancellationException

/**
 * Embedding 模型探测的**编排逻辑**（纯 JVM，无 Android、无网络、无字符串资源）。
 *
 * 抽出来的理由：这段逻辑此前内联在 `SettingsViewModel.probeEmbeddingModel()` 里，
 * 直接依赖 `locator`、`R.string` 和真实 HTTP client，导致「第几个候选会停」「`/models`
 * 挂掉怎么办」「embed 抛异常还继续吗」这些**真正容易写错的判定**一条都测不到。
 *
 * 现在把「发请求」和「做决定」分开：
 * - 本文件只做决定，通过 [listModels] / [embed] 两个函数参数要数据；
 * - 生产侧传入真实 client 调用，测试侧传入假的，两边跑的是同一段编排代码。
 *
 * 界面文案不在这里拼（那需要 R.string），只回结构化 [Outcome]，
 * 由调用方按 [Outcome] 的字段决定显示哪条文案。
 */
internal object EmbeddingProbe {

    /**
     * 探测结果（结构化，不含文案）。
     *
     * [verifiedModel] 非空才算「真通过了一次 /embeddings」，这是唯一的可用性判据；
     * [candidates] 始终是「名字像 embedding」的猜测，**不代表能用**。
     */
    data class Outcome(
        val candidates: List<String>,
        val verifiedModel: String? = null,
        val verifiedDim: Int? = null,
        /** `/models` 是否返回了内容；false 表示该供应商不支持或返回空。 */
        val modelsAvailable: Boolean = true,
        /** 最后一次失败的原因摘要，供界面拼「失败：xxx」。 */
        val lastError: String? = null
    ) {
        /** 是否验证成功。 */
        val verified: Boolean get() = verifiedModel != null
    }

    /**
     * 执行一次探测。
     *
     * 判定顺序（每一步都刻意设计过，改之前先读测试）：
     * 1. [listModels] 失败**不致命**——很多兼容供应商没有 `/models`，退回空候选继续走；
     * 2. 候选按 [EmbeddingModelDiscovery.rankCandidates] 排序，只试前 [maxTries] 个；
     * 3. [embed] 抛异常算「这个候选不行」，记下原因后**继续试下一个**，不整体失败；
     * 4. 返回空向量同样算不行（有些网关会返回 `[]` 而不是报错）；
     * 5. 第一个真正返回非空向量的候选即定案，后面的不再请求。
     *
     * @param maxTries 最多实测几个候选；<=0 表示一个都不试（直接返回未验证）。
     */
    suspend fun run(
        maxTries: Int,
        listModels: suspend () -> List<String>,
        embed: suspend (candidate: String) -> List<FloatArray>?
    ): Outcome {
        val ids = runCatching { listModels() }.getOrElse { error ->
            if (error is CancellationException) throw error
            emptyList()
        }
        val candidates = EmbeddingModelDiscovery.rankCandidates(ids)

        var verified: String? = null
        var dim: Int? = null
        var lastError: String? = null

        for (candidate in candidates.take(maxTries.coerceAtLeast(0))) {
            val vectors = runCatching { embed(candidate) }.getOrElse { error ->
                // 取消必须原样抛出：吞掉会让上游以为探测结束，协程却还在跑。
                if (error is CancellationException) throw error
                lastError = error.message ?: error::class.simpleName
                null
            }
            val first = vectors?.firstOrNull()
            if (first != null && first.isNotEmpty()) {
                verified = candidate
                dim = first.size
                break
            }
        }

        return Outcome(
            candidates = candidates,
            verifiedModel = verified,
            verifiedDim = dim,
            modelsAvailable = ids.isNotEmpty(),
            lastError = lastError
        )
    }
}
