package com.mobileagent.agent

import com.mobileagent.util.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import com.mobileagent.model.ToolResult

/** 供设置页展示的工具元信息。 */
data class ToolInfo(
    val name: String,
    val description: String,
    val sourceId: String,
    val isReadOnly: Boolean
)

/**
 * 工具注册表。来源（内置 / MCP / Skill / 插件）由 provider 动态提供，
 * 便于运行时增删扩展工具而无需重建本对象。
 */
class ToolRegistry(private val sourcesProvider: () -> List<ToolSource>) {

    /** 来源与工具结果的快照：两者必须一起换，否则并发下可能拿到“新来源 + 旧工具”。 */
    private class Cache(val keys: List<Any>, val tools: List<AgentTool>)

    /**
     * 工具实例缓存：按「来源的内容指纹列表」失效。
     *
     * 扩展发布（装插件/MCP/技能、改启用状态）时调用方每次都会新建一批 Source 实例，
     * 直接比 `List<ToolSource>` 只在 [BuiltinToolSource] 覆写 equals 时才能命中，
     * 装了任一扩展后缓存就永久失效（见 [ToolSource.cacheKey] 的注释）。
     */
    @Volatile
    private var cache: Cache? = null

    fun sources(): List<ToolSource> = sourcesProvider()

    fun all(): List<AgentTool> {
        val sources = sourcesProvider()
        val keys = sources.map { it.cacheKey() }
        cache?.let { if (it.keys == keys) return it.tools }
        return synchronized(this) {
            cache?.let { if (it.keys == keys) return@synchronized it.tools }
            val tools = sources.flatMap { it.tools() }
            cache = Cache(keys, tools)
            tools
        }
    }

    fun metadata(): List<ToolInfo> = all().map {
        ToolInfo(it.name, it.description, it.sourceId, it.isReadOnly)
    }

    fun isReadOnly(name: String): Boolean =
        all().firstOrNull { it.name == name }?.isReadOnly ?: false

    fun isParallelSafe(name: String): Boolean =
        all().firstOrNull { it.name == name }?.parallelSafe ?: false

    /** 工具自描述的输出策略；未知/动态工具安全回落到通用文本策略。 */
    fun outputPolicy(name: String?): ToolOutputPolicy =
        name?.let { target -> all().firstOrNull { it.name == target }?.outputPolicy }
            ?: ToolOutputPolicy.DEFAULT

    /** 工具自描述的输出元数据（1.23.33）；未知/动态工具回落通用默认值。 */
    fun outputMetadata(name: String?): ToolOutputMetadata =
        name?.let { target -> all().firstOrNull { it.name == target }?.outputMetadata }
            ?: ToolOutputMetadata.DEFAULT

    /**
     * 工具输出的信任等级（1.23.44）。未知工具按可信处理：真走到这一步说明 [invoke] 已经
     * 返回过「未注册的工具」错误，那条文本是宿主自己写的，不需要围栏。
     */
    fun trust(name: String?): ToolTrust =
        name?.let { target -> all().firstOrNull { it.name == target }?.trust } ?: ToolTrust.TRUSTED

    /**
     * 该工具这次调用的 diff 预演文本（UX Batch 2.2）。
     * 无预览能力、或预览本身失败都返回 null——确认浮层退回只显示参数 JSON。
     */
    suspend fun preview(name: String, args: JsonObject): String? {
        val tool = all().firstOrNull { it.name == name } ?: return null
        return try {
            kotlinx.coroutines.withTimeoutOrNull(PREVIEW_TIMEOUT_MS) { tool.preview(args) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }?.takeIf { it.isNotBlank() }
    }

    /**
     * 参数级确认判断（1.23.40）：工具自己说「这次调用要不要确认」。
     *
     * Fail-Closed（安全修复）：工具实现抛异常时不能再退回「不额外确认」——那会让一个
     * 判断逻辑崩溃的敏感工具在全局 ALLOW 下静默放行。取消（[CancellationException]，
     * 含超时）必须原样透传，不能被降级成「需要确认」而吞掉上层取消意图；
     * 其余异常记 error 日志并按「需要确认」返回 true，把决定交还用户。
     */
    suspend fun needsConfirmation(name: String, args: JsonObject): Boolean {
        val tool = all().firstOrNull { it.name == name } ?: return false
        try {
            return tool.needsConfirmation(args)
        } catch (e: CancellationException) {
            // 取消不能被吞：否则上层停止/超时会被误当作一次「需要确认」的普通失败。
            throw e
        } catch (e: Throwable) {
            AppLog.error("tool", "工具 $name 参数级确认判断异常，按需要确认处理", e)
            return true
        }
    }

    /** 确认放行是否只对本次调用有效（设置类工具为 true，避免「本会话允许」放大权限）。 */
    fun confirmPerCall(name: String): Boolean =
        all().firstOrNull { it.name == name }?.confirmPerCall ?: false

    suspend fun invoke(name: String, args: JsonObject): ToolResult {
        // all()（含 sourcesProvider：插件/MCP/技能工具的装载）也必须进兑底：
        // 来源装载抛异常以前会直接击穿本层，绕过人话转换一路漏到 UI 兕底文案。
        val tool = runCatching { all().firstOrNull { it.name == name } }
            .getOrElse {
                if (it is kotlinx.coroutines.CancellationException) throw it
                AppLog.error("tool", "工具 $name 来源装载失败", it)
                return ToolResult.error("工具 $name 来源装载失败: ${it.message ?: it::class.simpleName}")
            }
            ?: return ToolResult.error("未注册的工具: $name")
        val limit = tool.timeoutMs
        val result = runCatching {
            // 超时按工具声明取值：null（自行管理时限）直接调用不套外层刀，
            // 否则固定刀会砍掉 spawn_agent 这类耗时随任务规模变化的长任务。
            if (limit == null) tool.invoke(args) else withTimeout(limit) { tool.invoke(args) }
        }.getOrElse {
            // 超时必须先判：TimeoutCancellationException 是 CancellationException 的子类，
            // 先落到下面的取消分支会被原样抛出，超时兜底就白加了。
            if (it is TimeoutCancellationException) {
                val seconds = (limit ?: AgentTool.DEFAULT_TIMEOUT_MS) / 1000
                AppLog.error("tool", "工具 $name 超时 ${limit}ms")
                return ToolResult.error(
                    "工具 $name 执行超时（$seconds 秒）仍未返回，已中止。" +
                        "若是脚本/插件类工具，请检查是否有死循环。"
                )
            }
            // 取消不能被降级成工具错误，否则上层会当成“工具执行失败”继续流程
            if (it is kotlinx.coroutines.CancellationException) throw it
            AppLog.error("tool", "工具 $name 执行失败", it)
            ToolResult.error("工具 $name 执行失败: ${it.message ?: it::class.simpleName}")
        }
        // 出口统一兜底：任何工具/插件都不允许以「空内容」这第三态收尾。
        return normalizeEmptyResult(name, result)
    }

    private companion object {
        /** 预演超时：预览只是辅助信息，不能因为它把确认流程卡住。 */
        const val PREVIEW_TIMEOUT_MS = 5_000L
    }
}

fun JsonObject.stringArg(key: String, default: String = ""): String {
    val value = (this[key] as? JsonPrimitive)?.content ?: return default
    return value.takeIf { it.isNotEmpty() && it != "null" } ?: default
}

/** 空结果的结构化错误码前缀：模型与 UI 据此区分「工具没返回任何东西」与普通失败。 */
internal const val EMPTY_RESULT_CODE = "EMPTY_RESULT"

/**
 * 工具结果契约二选一：要么有内容，要么是带原因的结构化错误。
 *
 * - 成功但内容为空且无附件 → 错误态 [EMPTY_RESULT_CODE]（不能当作「成功」继续喂给模型，
 *   否则模型会在没有任何信息的情况下继续推进）；
 * - 错误态但原因为空 → 补一条可读原因，保证错因对模型可见；
 * - 其余（含只有附件的结果）原样返回。
 *
 * 与具体工具/插件无关：宿主对所有来源一视同仁。
 */
internal fun normalizeEmptyResult(name: String, result: ToolResult): ToolResult {
    if (result.isError) {
        return if (result.text.isBlank()) {
            result.copy(text = "$EMPTY_RESULT_CODE: 工具 $name 报告失败，但没有给出任何原因")
        } else {
            result
        }
    }
    if (result.text.isBlank() && result.attachments.isEmpty()) {
        AppLog.error("tool", "工具 $name 返回空内容且未报告错误，按错误态处理")
        return ToolResult.error(
            "$EMPTY_RESULT_CODE: 工具 $name 未返回任何内容，也未报告错误；" +
                "无法确认是否执行成功，请换一种方式验证结果。"
        )
    }
    return result
}
