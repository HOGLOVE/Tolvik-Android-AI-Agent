package com.mobileagent.model

import kotlinx.serialization.Serializable

/**
 * 会话级运行配置（1.23.42）。
 *
 * 三个维度（模型 / 思考档 / 执行节奏）此前只有全局设置：会话 A 用 Kimi、会话 B 改 DeepSeek，
 * 切回 A 就被改掉了。这里给每个会话一份**可空覆盖**，null 表示继承全局；清除覆盖即回到继承。
 *
 * [providerId] 是模型的必要伴随项：只改 model 不改 provider，会拿 A 家的 Key 去打 B 家的模型名。
 * 二者在 UI 上永远成对写入、成对清除。
 *
 * 存储形态是字符串（Room 不做枚举 TypeConverter），解析失败按「继承」处理——
 * 旧版本残留的未知枚举值不应让会话打不开。
 */
@Serializable
data class SessionOverride(
    val providerId: String? = null,
    val model: String? = null,
    val thinkingLevel: ThinkingLevel? = null,
    val perfMode: PerfMode? = null,
    /**
     * 图像模型覆盖（DB v34）。与 [model] 相互独立：对话模型与图像模型来自不同供应商目录，
     * 单独覆盖它不会动 providerId / model。null = 继承全局图像模型。
     */
    val imageModel: String? = null,
    /**
     * 视频模型覆盖（DB v40）。与 [model] / [imageModel] 相互独立；
     * null = 继承全局视频模型。
     */
    val videoModel: String? = null
) {
    val isEmpty: Boolean
        get() = providerId.isNullOrBlank() && model.isNullOrBlank() &&
            thinkingLevel == null && perfMode == null &&
            imageModel.isNullOrBlank() && videoModel.isNullOrBlank()

    /** 只覆盖思考档/节奏时保留模型与供应商，避免部分更新把另两项清掉。 */
    fun merge(
        providerId: String? = this.providerId,
        model: String? = this.model,
        thinkingLevel: ThinkingLevel? = this.thinkingLevel,
        perfMode: PerfMode? = this.perfMode,
        imageModel: String? = this.imageModel,
        videoModel: String? = this.videoModel
    ): SessionOverride = SessionOverride(providerId, model, thinkingLevel, perfMode, imageModel, videoModel)

    companion object {
        val NONE = SessionOverride()

        /** 从 Room 的字符串列还原；未知值按 null（继承）处理。 */
        fun of(
            providerId: String?,
            model: String?,
            thinkingLevel: String?,
            perfMode: String?,
            imageModel: String? = null,
            videoModel: String? = null
        ): SessionOverride = SessionOverride(
            providerId = providerId?.takeIf { it.isNotBlank() },
            model = model?.takeIf { it.isNotBlank() },
            thinkingLevel = thinkingLevel?.let {
                runCatching { ThinkingLevel.valueOf(it) }.getOrNull()
            },
            perfMode = perfMode?.let {
                runCatching { PerfMode.valueOf(it) }.getOrNull()
            },
            imageModel = imageModel?.takeIf { it.isNotBlank() },
            videoModel = videoModel?.takeIf { it.isNotBlank() }
        )
    }
}

/**
 * 会话实体上的覆盖视图。字段全是可空字符串，这里统一做一次安全解析。
 */
val SessionEntity.runOverride: SessionOverride
    get() = SessionOverride.of(providerOverride, modelOverride, thinkingOverride, perfOverride, imageModelOverride, videoModelOverride)

/**
 * 把会话覆盖叠加到全局设置上，得到「本会话实际生效」的设置。
 * 供应商切换在内存里完成，不写 DataStore：切会话不应改变全局槽位，也不该触发 Keystore 写入。
 * 目标供应商没有可用配置（未填 Key / 未填地址）时**放弃供应商覆盖**——
 * 宁可回退到全局可用配置，也不能拿上一家的 Key 去打另一家的端点。
 */
fun AppSettings.withRunOverrides(override: SessionOverride): AppSettings {
    if (override.isEmpty) return this
    var result = this

    val targetProvider = override.providerId?.takeIf { it.isNotBlank() }
    // 目标供应商没切成功时，绝不能单独套用 model：那会拿全局供应商的 Key 去打别家的模型名。
    var providerApplied = targetProvider == null || targetProvider == providerId
    if (targetProvider != null && targetProvider != providerId) {
        val cfg = providerConfigs.firstOrNull { it.providerId == targetProvider }
        if (cfg != null && cfg.apiKey.isNotBlank() && cfg.baseUrl.isNotBlank()) {
            result = result.copy(
                providerId = cfg.providerId,
                baseUrl = cfg.baseUrl,
                apiKey = cfg.apiKey,
                apiPath = cfg.apiPath,
                extraHeaders = cfg.extraHeaders,
                model = cfg.model.ifBlank { result.model }
            )
            providerApplied = true
        }
    }

    if (providerApplied) {
        override.model?.takeIf { it.isNotBlank() }?.let { result = result.copy(model = it) }
    }
    override.thinkingLevel?.let { result = result.copy(thinkingLevel = it) }
    override.perfMode?.let { result = result.copy(perfMode = it) }
    // 图像模型与对话模型互不牵连：只叠它，不动 providerId / model / thinkingLevel / perfMode。
    override.imageModel?.takeIf { it.isNotBlank() }?.let { result = result.copy(imageModel = it) }
    override.videoModel?.takeIf { it.isNotBlank() }?.let { result = result.copy(videoModel = it) }
    return result
}
