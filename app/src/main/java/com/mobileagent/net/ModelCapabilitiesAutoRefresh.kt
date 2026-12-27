package com.mobileagent.net

import com.mobileagent.model.AppSettings
import com.mobileagent.model.isPluginProviderId
import com.mobileagent.util.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 在实际模型使用路径上异步补齐 /models 能力信息。
 *
 * 不阻塞首轮聊天；首轮仍使用手动窗口或原有保守回退。刷新成功后，后续请求和会话自动
 * 使用能力缓存。端点级 in-flight 去重与失败冷却避免并发会话反复请求不支持 /models 的代理。
 */
internal class ModelCapabilitiesAutoRefresher(
    private val scope: CoroutineScope,
    /** 单调时钟：系统时间被 NTP/用户调整时不会意外延长或缩短失败冷却。 */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val retryCooldownMs: Long = DEFAULT_RETRY_COOLDOWN_MS
) {
    private val lock = Any()
    private val inFlight = mutableSetOf<String>()
    private val lastAttemptAt = mutableMapOf<String, Long>()
    private val emptyMetadataCooldownUntil = mutableMapOf<String, Long>()

    /** 返回本次新调度的端点数；不会等待网络请求完成。 */
    fun schedule(
        candidates: Iterable<AppSettings>,
        clientFactory: (AppSettings) -> OpenAiClient
    ): Int {
        val eligible = candidates.filter { candidate ->
            !isPluginProviderId(candidate.providerId) &&
                candidate.baseUrl.isNotBlank() && candidate.model.isNotBlank()
        }
        val endpoints = eligible.groupBy { candidate ->
            endpointKey(candidate)
        }
        var scheduled = 0
        endpoints.forEach { (endpointKey, endpointCandidates) ->
            val first = endpointCandidates.first()
            val scopeKey = cacheScope(first)
            val missingMetadata = endpointCandidates.any { candidate ->
                !ModelCapabilitiesCache.hasUsefulCapabilities(
                    candidate.baseUrl,
                    candidate.model,
                    scope = cacheScope(candidate)
                )
            }
            if (!missingMetadata) return@forEach

            val now = clock()
            val accepted = synchronized(lock) {
                if (endpointKey in inFlight) {
                    false
                } else {
                    val lastAttempt = lastAttemptAt[endpointKey]
                    val emptyUntil = emptyMetadataCooldownUntil[endpointKey]
                    if ((emptyUntil != null && now < emptyUntil) ||
                        (lastAttempt != null && (now < lastAttempt || now - lastAttempt < retryCooldownMs))
                    ) {
                        false
                    } else {
                        inFlight += endpointKey
                        lastAttemptAt[endpointKey] = now
                        // 限制长生命周期进程中失败端点键的增长。
                        if (lastAttemptAt.size > MAX_TRACKED_ENDPOINTS) {
                            val oldest = lastAttemptAt.entries
                                .filter { it.key !in inFlight }
                                .minByOrNull { it.value }
                                ?.key
                            if (oldest != null) {
                                lastAttemptAt.remove(oldest)
                                emptyMetadataCooldownUntil.remove(oldest)
                            }
                        }
                        true
                    }
                }
            }
            if (!accepted) return@forEach

            scheduled++
            scope.launch {
                try {
                    val models = clientFactory(first).listModelInfo()
                    // 空目录/不兼容响应不应清空旧能力快照。
                    if (models.isNotEmpty()) {
                        ModelCapabilitiesCache.merge(first.baseUrl, models, scope = scopeKey)
                        val enriched = models.count { it.toCapabilities()?.hasUsefulMetadata() == true }
                        if (enriched == 0) {
                            synchronized(lock) {
                                emptyMetadataCooldownUntil[endpointKey] = clock() + EMPTY_METADATA_COOLDOWN_MS
                            }
                            AppLog.info("model-capabilities", "自动刷新模型能力完成：返回 ${models.size} 个模型，其中 0 个含能力元数据（退避 24 小时）")
                        } else {
                            synchronized(lock) { emptyMetadataCooldownUntil.remove(endpointKey) }
                            AppLog.info("model-capabilities", "自动刷新模型能力完成：返回 ${models.size} 个模型，其中 $enriched 个含能力元数据")
                        }
                    } else {
                        AppLog.info("model-capabilities", "自动刷新模型能力未返回模型信息；本轮继续使用已有/保守预算")
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    // 不输出异常正文，部分 HTTP 客户端异常可能包含 URL 或自定义认证信息。
                    AppLog.info("model-capabilities", "自动刷新模型能力失败（${error::class.simpleName}）；本轮继续使用已有/保守预算")
                } finally {
                    synchronized(lock) { inFlight.remove(endpointKey) }
                }
            }
        }
        return scheduled
    }

    private fun endpointKey(settings: AppSettings): String =
        settings.baseUrl.trim().trimEnd('/').lowercase() + "|" + cacheScope(settings)

    private fun cacheScope(settings: AppSettings): String = ModelCapabilitiesCache.scope(
        settings.apiPath,
        settings.apiKey,
        settings.extraHeaders,
        settings.providerId
    )

    companion object {
        const val DEFAULT_RETRY_COOLDOWN_MS = 30L * 60L * 1000L
        private const val EMPTY_METADATA_COOLDOWN_MS = 24L * 60L * 60L * 1000L
        private const val MAX_TRACKED_ENDPOINTS = 128
    }
}

/** 进程级后台刷新器；生命周期与应用进程一致，不依赖页面是否仍处于前台。 */
object ModelCapabilitiesAutoRefresh {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refresher = ModelCapabilitiesAutoRefresher(scope)

    fun schedule(
        candidates: Iterable<AppSettings>,
        clientFactory: (AppSettings) -> OpenAiClient
    ): Int = refresher.schedule(candidates, clientFactory)

    internal fun cancelAll() {
        scope.coroutineContext[kotlinx.coroutines.Job]?.children?.forEach { it.cancel() }
    }
}
