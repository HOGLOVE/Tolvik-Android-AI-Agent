package com.mobileagent.agent

import com.mobileagent.model.ToolResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * 路径触发规则装饰器（1.23.105）——[ToolResultDecorator] 的第一个实现。
 *
 * 行为：文件类工具（读/写/编辑）执行后，若被触碰的路径命中某条技能声明的 `paths:`，
 * 就把该技能的规则正文追加进这次的工具结果。模型下一步推理时必然看到它，
 * 不依赖它「自己想起来去加载技能」。
 *
 * 与 [SkillCatalog.selectRelevant] 的分工：那边是**关键词打分**（可能漏——用户没说出那个词
 * 技能就不出现），这里是**路径确定性匹配**（文件碰了就一定出现）。硬约束类规则
 * （「改 migrations 必须可回滚」）走这边，能力提示类走那边。
 *
 * 三条实现要点：
 * 1. 只对**文件类工具**生效，靠 [FILE_PATH_ARGS] 白名单取路径参数，不靠工具名硬编码判断
 *    （不同 ToolSource 可能提供同名语义的工具）；
 * 2. 每条规则**每会话只注入一次**，记账键 `"<id>:<规则id>"` 存 [DecoratorContext.alreadyInjected]；
 * 3. 注入正文有字符上限，且**不占用**工具自身的结果预算——规则被截断是可惜，但把工具
 *    结果挤掉更糟，所以这里独立截断并显式标注。
 */
class PathRuleDecorator(
    /** 规则来源：返回「规则 id → (匹配模式列表, 规则正文)」。由调用方注入，便于测试。 */
    private val rulesProvider: () -> List<PathRule>
) : ToolResultDecorator {

    override val id: String get() = "path-rule"

    override suspend fun decorate(ctx: DecoratorContext, result: ToolResult): ToolResult {
        // 错误结果不注入：工具都失败了，此刻塞一段规则说明只会干扰模型排查故障。
        if (result.isError) return result
        val path = extractPath(ctx.argsJson) ?: return result
        val rules = rulesProvider()
        if (rules.isEmpty()) return result

        val hits = rules.filter { rule ->
            PathRuleMatcher.match(rule.patterns, path) &&
                !ctx.alreadyInjected.contains(key(rule.id))
        }
        if (hits.isEmpty()) return result

        // 先记账再拼正文：拼的过程若因超大正文出问题，也不会让同一条规则下次重复注入。
        hits.forEach { ctx.alreadyInjected.add(key(it.id)) }

        val block = buildString {
            append("\n\n---\n")
            append("以下规则因你刚才触碰了 `").append(path).append("` 而自动加载")
            append("（同一会话内只提示一次）：\n")
            hits.forEach { rule ->
                append("\n### ").append(rule.title.ifBlank { rule.id }).append('\n')
                append(rule.body.trim().take(MAX_RULE_CHARS).let {
                    if (it.length < rule.body.trim().length) {
                        it + "\n…（规则过长，已截断）"
                    } else {
                        it
                    }
                })
                append('\n')
            }
        }
        return result.copy(text = result.text + block)
    }

    private fun key(ruleId: String): String = "$id:$ruleId"

    /**
     * 从工具参数里取被触碰的路径。
     *
     * 按 [FILE_PATH_ARGS] 逐个候选键取值，命中即返回。刻意**不**做「参数里任何字符串
     * 长得像路径就当成路径」的猜测：那会把 `write_file` 的正文内容里出现的路径也当成
     * 触碰目标，注入到完全无关的调用上。
     */
    private fun extractPath(argsJson: String): String? {
        if (argsJson.isBlank()) return null
        val obj: JsonObject = runCatching { Json.parseToJsonElement(argsJson).jsonObject }
            .getOrNull() ?: return null
        FILE_PATH_ARGS.forEach { key ->
            val value = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (!value.isNullOrBlank()) return value
        }
        return null
    }

    /** 一条路径规则。 */
    data class PathRule(
        val id: String,
        val title: String,
        val patterns: List<String>,
        val body: String
    )

    private companion object {
        /**
         * 可能承载「被触碰路径」的参数名。
         *
         * 覆盖现有文件类工具的约定（`path` 是主流），加 `file_path`/`filename` 是为了
         * 兼容未来可能接入的外部 ToolSource。这张表是**参数名**白名单，不是工具名白名单。
         */
        val FILE_PATH_ARGS = listOf("path", "file_path", "filepath", "filename")

        /** 单条规则正文的字符上限；超出显式标注截断，不做静默丢弃。 */
        const val MAX_RULE_CHARS = 2_000
    }
}
