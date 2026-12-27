package com.mobileagent.agent.sidecar

import com.mobileagent.agent.ContextCompressor
import com.mobileagent.agent.NativeToolTraceArchive
import com.mobileagent.model.AppSettings

/**
 * 旁路能力的**全局开关**与**全局提示词覆盖**的生效判定（P2 第 1 步）。
 *
 * 为什么单独一层：设置里存的是「用户意图」（缺键、空白、部分覆盖都合法），
 * 而调用点需要的是「能直接跑的 [SidecarPrompts]」。把回退规则集中在这里，
 * 四个调用点（标题 / 记忆 / 摘要 / 规划）就不必各写一遍 `?: Default`，
 * 也不会出现「某一处忘了判空白」的漂移。
 *
 * 纯 JVM：只依赖 [AppSettings] 与 [ContextCompressor]，不引 UI/Android 类型，可直接单测。
 *
 * 覆盖语义（**四者都只替换指令正文，素材照旧追加**）：
 * - `title`：覆盖文本 + 「用户问题：」「助手回答：」素材块（与 [SidecarPrompts.Default] 同标签）。
 * - `memory`：覆盖文本 + 已有记忆块 + 「对话：」转录块。
 * - `summary`：覆盖文本 + 「【已有摘要】」/「【新增对话】」数据块；`strict == true` 时
 *   仍在**末尾**追加 [ContextCompressor.STRICT_HINT]。
 * - `plan`：覆盖文本 + 「任务：」原文。
 *
 * 素材为什么必须保留：这些函数的入参（用户问题、转录、任务原文）就是模型要处理的材料，
 * 若让覆盖文本连素材一起顶掉，旁路请求会变成「只有指令、没有材料」，
 * 模型只能凭空编一个标题/摘要/步骤。用户覆盖的是「怎么写」，不是「写什么」。
 */
fun AppSettings.isSidecarEnabled(kind: SidecarKind): Boolean = when (kind) {
    // 特例：[SidecarKind.MEMORY] 只认 [AppSettings.autoMemory]，**不读** `sidecarEnabled[memory]`。
    // 记忆抽取历史上由「任务结束后自动总结记忆」这一项单独管；若这里再看新键，同一个能力
    // 就有两个开关，用户在设置页关掉其中一个、另一个仍是开的时候会互相打架。
    SidecarKind.MEMORY -> autoMemory
    // 其余三项：显式存了键以存值为准，缺键视为启用（与加新开关前行为一致）。
    else -> sidecarEnabled[kind.key] ?: true
}

/**
 * 组装四项旁路能力实际生效的提示词。
 *
 * 回退规则：
 * 1. 分别取 `sidecarPrompts[kind.key]`，`trim()` 后为空 → 用 [SidecarPrompts.Default] 对应项；
 * 2. summary 覆盖时，`strict == true` 仍在末尾追加 [ContextCompressor.STRICT_HINT]——
 *    上一次摘要校验失败的原因是「缺小节/用户目标为空」，重试若能被用户文案顶掉这条约束，
 *    就会原样再失败一次，白烧一次请求；
 * 3. 四项都没覆盖时直接返回 [SidecarPrompts.Default] 本体（不复制、不改写它）。
 */
fun AppSettings.effectiveSidecarPrompts(base: SidecarPrompts = SidecarPrompts.Default): SidecarPrompts {
    fun overrideOf(kind: SidecarKind): String? =
        sidecarPrompts[kind.key]?.trim()?.takeIf { it.isNotEmpty() }

    val titleOverride = overrideOf(SidecarKind.TITLE)
    val memoryOverride = overrideOf(SidecarKind.MEMORY)
    val summaryOverride = overrideOf(SidecarKind.SUMMARY)
    val planOverride = overrideOf(SidecarKind.PLAN)

    val defaults = base
    // 没有任何覆盖：返回内置实现本体，调用点行为与新增开关前逐字节一致。
    if (titleOverride == null && memoryOverride == null && summaryOverride == null && planOverride == null) {
        return defaults
    }
    // 素材长度上限与 Default 保持一致，避免覆盖后 token 预算悄悄变大。
    val titleMaterialLimit = 1800 to 2200

    return SidecarPrompts(
        title = { userText, assistantText ->
            if (titleOverride == null) {
                defaults.title(userText, assistantText)
            } else {
                buildString {
                    append(titleOverride).append("\n\n")
                    append("用户问题：\n").append(userText.trim().take(titleMaterialLimit.first)).append("\n\n")
                    append("助手回答：\n").append(assistantText.trim().take(titleMaterialLimit.second))
                }
            }
        },
        memory = { existingBlock, transcript ->
            if (memoryOverride == null) {
                defaults.memory(existingBlock, transcript)
            } else {
                buildString {
                    append(memoryOverride).append("\n\n")
                    append(existingBlock).append("\n\n对话：\n").append(transcript)
                }
            }
        },
        summary = { previousSummary, transcript, strict ->
            if (summaryOverride == null) {
                defaults.summary(previousSummary, transcript, strict)
            } else {
                buildString {
                    append(summaryOverride).append("\n\n")
                    if (!previousSummary.isNullOrBlank()) {
                        append("【已有摘要】\n")
                            .append(NativeToolTraceArchive.visibleSummary(previousSummary)).append("\n\n")
                        // 原生工具轨迹以可读形式保留（与 Default 同一口径），见 SidecarPrompts 注释。
                        NativeToolTraceArchive.readableActions(previousSummary).takeIf { it.isNotBlank() }?.let {
                            append("【已有摘要中的服务端原生工具调用（保留动作与查询词，供摘要参考）】\n")
                                .append(it).append("\n\n")
                        }
                    }
                    append("【新增对话】\n").append(transcript)
                    // 位置与 Default 一致（末尾）：这是「上一次没通过校验」的补救措辞，
                    // 必须最后出现在指令区，才不会被后面的大段转录冲淡。
                    if (strict) append(ContextCompressor.STRICT_HINT)
                }
            }
        },
        plan = { goal ->
            if (planOverride == null) {
                defaults.plan(goal)
            } else {
                buildString {
                    append(planOverride).append("\n\n")
                    append("任务：\n").append(goal)
                }
            }
        }
    )
}