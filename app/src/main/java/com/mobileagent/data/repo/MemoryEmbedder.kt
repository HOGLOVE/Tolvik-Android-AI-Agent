package com.mobileagent.data.repo

import com.mobileagent.net.OpenAiClient
import com.mobileagent.util.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 嵌入请求所需的连接参数（纯数据，不引 android/androidx）。
 *
 * 刻意不直接吃 [com.mobileagent.model.AppSettings]：那一坨带 R.string 资源引用，
 * 塞进这个纯 JVM 类会让单测依赖 Android 运行时。这里只留用得到的四个字段。
 */
internal data class MemoryEmbeddingConfig(
    val baseUrl: String,
    val apiKey: String,
    val apiPath: String,
    val headers: Map<String, String> = emptyMap(),
    /** 嵌入模型名；空串 = 未启用向量通道（不发任何请求）。 */
    val model: String
)

/**
 * 记忆向量的计算入口（写入侧补算 / 查询侧向量化）。
 *
 * 约束：
 * - 只持有构造参数 [clientFactory] 与 [configProvider]，无 Android 依赖，纯 JVM 可测；
 * - 未配置嵌入模型时**不发任何网络请求**（直接返回 null）；
 * - 失败只记日志、返回 null，绝不抛——向量通道是加分项，不能拖垮记忆写入。
 */
interface MemoryVectorizer {
    /** 当前配置的嵌入模型名；空串 = 未启用。 */
    val model: String

    /** 计算一段文本的向量；不可用（未配置/失败）返回 null。 */
    suspend fun embed(text: String): FloatArray?

    /** 批量计算向量；默认逐条执行，生产实现覆盖为单次批量请求。 */
    suspend fun embedAll(texts: List<String>): List<FloatArray>? =
        texts.map { embed(it) ?: return null }
}

/**
 * 基于 OpenAI 兼容 /embeddings 接口的 [MemoryVectorizer] 实现。
 *
 * 与 [com.mobileagent.agent.TaskPlanner] 同构：只持有 clientFactory，无 android 依赖，
 * 失败安全（失败返回 null）。
 */
internal class MemoryEmbedder(
    private val clientFactory: (baseUrl: String, apiKey: String, apiPath: String, headers: Map<String, String>) -> OpenAiClient,
    private val configProvider: () -> MemoryEmbeddingConfig?
) : MemoryVectorizer {

    override val model: String
        get() = configProvider()?.model?.takeIf { it.isNotBlank() } ?: ""

    override suspend fun embed(text: String): FloatArray? {
        if (text.isBlank()) return null
        return embedAll(listOf(text))?.firstOrNull()
    }

    override suspend fun embedAll(texts: List<String>): List<FloatArray>? {
        if (texts.isEmpty() || texts.all { it.isBlank() }) return emptyList()
        val config = configProvider() ?: return null
        // 模型没配 = 用户没开向量通道：一个网络请求都不许发。
        if (config.model.isBlank()) return null
        return runCatching {
            val client = clientFactory(config.baseUrl, config.apiKey, config.apiPath, config.headers)
            withContext(Dispatchers.IO) {
                client.embed(texts, config.model)
            }
        }.getOrElse { error ->
            // 取消不是「嵌入失败」：原样抛出，否则上游取消后这条协程还会继续跑。
            if (error is CancellationException) throw error
            AppLog.error("memory-embed", "向量嵌入失败：${error.message ?: error::class.simpleName}")
            null
        }
    }
}
