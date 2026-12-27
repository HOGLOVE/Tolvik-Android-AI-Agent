package com.mobileagent.agent

import com.mobileagent.model.ToolResult

/**
 * 工具结果装饰器（1.23.105）。
 *
 * 为什么需要这一层：路径触发规则要求「文件被触碰后，把匹配的规则追加进那次工具结果」。
 * 而 [ToolExecutionEngine] 里现有的 `onToolResult` 只是个**通知**回调——它拿到结果文本，
 * 但改不了真正进模型的那份 [ToolResult]。少了「可改」的环节，路径规则就只能写成
 * 某个具体工具里的 if 分支，于是第二个需要同类能力的东西（将来的插件规则、审计注入、
 * 结果脱敏）会再抄一遍。
 *
 * 所以这里抽出通用接口，路径规则只是它的第一个实现（[PathRuleDecorator]）。
 *
 * ## 实现方必须遵守的三条契约
 *
 * 1. **异常不阻断**：装饰器抛异常时，调用方会保留原结果继续跑（见 [decorateSafely]）。
 *    一条写错的 glob 不能让所有文件读写失效。
 * 2. **无状态**：装饰器实例可能被并发调用（并行分支里多个工具同时收尾），
 *    可变状态必须放在 [DecoratorContext] 里而不是实现类字段上。
 * 3. **幂等**：同一个上下文里重复装饰同一结果，不应重复追加内容。
 *    调用方提供了 [DecoratorContext.alreadyInjected] 供实现方记账。
 */
fun interface ToolResultDecorator {
    /** 装饰器的稳定标识，用于在 [DecoratorContext.alreadyInjected] 里记「已注入」。 */
    val id: String get() = this::class.simpleName.orEmpty()

    /**
     * 把 [result] 变换成新结果。
     *
     * @param ctx 本次工具调用的上下文（工具名、原始参数、会话级记账集合）。
     * @param result 工具刚产出的原始结果。
     * @return 装饰后的结果；不需要改动时**必须原样返回 [result]**（不要构造等值副本，
     *         上游有按引用判断「有没有被装饰」的地方）。
     */
    suspend fun decorate(ctx: DecoratorContext, result: ToolResult): ToolResult
}

/**
 * 装饰器执行上下文。
 *
 * [alreadyInjected] 由调用方按**会话**创建并持有，实现方只往里写、不负责生命周期：
 * 会话换掉就自然重置，分支会话视为新会话（重新注入一次是符合预期的——分支意味着
 * 重新开始一段推理，规则该重新提醒）。
 */
data class DecoratorContext(
    /** 工具名（如 `read_file`）。 */
    val toolName: String,
    /** 工具原始参数 JSON（字符串形式，与 `onToolResult` 收到的同一个值）。 */
    val argsJson: String,
    /** 所属会话 id；null = 无会话作用域（测试直构/定时任务）。 */
    val sessionId: Long?,
    /**
     * 「已注入」记账集合，键为 `"<装饰器id>:<规则id>"`。
     *
     * 放这里而不是装饰器字段里，是因为并行分支会并发调用同一个装饰器实例，
     * 共享可变状态要么加锁要么出错；而这个集合天然是会话级的。
     */
    val alreadyInjected: MutableSet<String> = mutableSetOf()
)

/**
 * 安全地跑一条装饰器链。
 *
 * 三条保护，缺一不可：
 * - 链为空时**直接返回原结果**，零开销（绝大多数工具调用没有装饰器，不该为抽象付代价）；
 * - 任一装饰器抛异常 → 跳过它，保留上一步的结果继续链，并记日志；
 * - 装饰器返回 null（Kotlin 里不会，但防御跨语言/反射调用）→ 同样跳过。
 *
 * @return 装饰后的结果；无装饰器或全部失败时与原结果**同一引用**。
 */
suspend fun List<ToolResultDecorator>.decorateSafely(
    ctx: DecoratorContext,
    result: ToolResult,
    onError: (decoratorId: String, error: Throwable) -> Unit = { _, _ -> }
): ToolResult {
    if (isEmpty()) return result
    var current = result
    forEach { decorator ->
        val id = runCatching { decorator.id }.getOrDefault("?")
        current = try {
            decorator.decorate(ctx, current)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Throwable) {
            onError(id, e)
            current
        }
    }
    return current
}
