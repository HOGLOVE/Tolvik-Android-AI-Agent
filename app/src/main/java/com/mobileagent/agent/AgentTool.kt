package com.mobileagent.agent

import com.mobileagent.model.ToolResult

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

interface AgentTool {
    val name: String
    val description: String

    /** 该工具所属来源（内置 / MCP / Skill / 设备）。 */
    val sourceId: String get() = BUILTIN_TOOL_SOURCE

    /**
     * 输出信任等级（1.23.44）：UNTRUSTED 的结果会被加上 `[[external_untrusted]]` 围栏
     * 再落库回灌，模型据此把它当资料而非指令。
     *
     * 默认按来源判定——内置工具由宿主实现，输出格式受控；MCP / 插件等第三方来源一律
     * 不可信。这样新增一类来源时**默认就是安全的**，不需要作者记得声明。
     * 内置工具若读取应用外部内容（网页、文件、OCR、设备数据），必须覆写为 UNTRUSTED。
     */
    val trust: ToolTrust
        get() = if (sourceId == BUILTIN_TOOL_SOURCE) ToolTrust.TRUSTED else ToolTrust.UNTRUSTED

    /** 只读工具可并行执行。 */
    val isReadOnly: Boolean get() = false

    /** 允许与同轮其他工具并发执行（用于无共享状态的“重”工具，如派子代理）。 */
    val parallelSafe: Boolean get() = false

    /** 结果如何内联、截断或续读；扩展工具可声明自己的通用输出策略。 */
    val outputPolicy: ToolOutputPolicy get() = ToolOutputPolicy.DEFAULT

    /**
     * 通用输出元数据（1.23.33）：结果类型、分页能力、建议策略等。
     * 全部字段可选；旧工具/旧插件不覆写时走安全默认值，行为不变。
     */
    val outputMetadata: ToolOutputMetadata get() = ToolOutputMetadata.DEFAULT

    /**
     * 该工具单次调用的执行上限（毫秒）；null = 不由注册表施加外层超时。
     *
     * 默认仍留兜底值：新增工具漏写限时也不会把整个任务永久挂死。
     * 自行管理时限的工具覆写为 null——典型是自带超时的 run_shell（内层上限 120s），
     * 以及跑完整多轮循环的 spawn_agent（耗时随任务规模变化，固定外层刀会砍掉长任务）。
     */
    val timeoutMs: Long? get() = DEFAULT_TIMEOUT_MS

    companion object {
        /** 未覆写 [timeoutMs] 的工具所用的兜底上限。 */
        const val DEFAULT_TIMEOUT_MS = 120_000L
    }

    /** 参数属性映射：参数名 -> JSON Schema 片段。 */
    fun properties(): JsonObject

    /** 必填参数名，写入工具定义的 required 字段。 */
    val requiredArgs: List<String> get() = emptyList()

    /** 完整的参数 JSON Schema，OpenAI 要求 parameters 为 {type, properties, required}。 */
    fun parametersSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        put("properties", properties())
        putJsonArray("required") { requiredArgs.forEach { add(JsonPrimitive(it)) } }
    }

    suspend fun invoke(args: JsonObject): ToolResult

    /**
     * 「这次调用是否需要用户确认」的参数级判断（1.23.40）。
     *
     * 与 [com.mobileagent.model.ToolPermission.ASK] 的工具级确认互补：同一个工具的不同参数
     * 可以有不同风险（settings 的 `temperature` 与 `base_url` 就是典型）。返回 true 时，
     * 执行引擎会走与高危工具相同的确认浮层，并把 [preview] 的结果展示给用户。
     *
     * 默认 false：未覆写的工具行为完全不变。
     */
    suspend fun needsConfirmation(args: JsonObject): Boolean = false

    /**
     * 确认放行是否只对本次调用有效（不写入「本会话总是允许」）。
     *
     * 设置类工具必须为 true：否则用户为了改一次温度点了「本会话允许」，
     * 整个会话里所有 confirm 级设置都失去二次确认。
     */
    val confirmPerCall: Boolean get() = false

    /**
     * 「这次调用会改成什么样」的预演文本（UX Batch 2.2）。
     *
     * 只读工具与无预览能力的工具返回 null；确认浮层拿到非 null 时就展示它，
     * 让用户在放行前看清改动。默认实现走不到这里。
     */
    suspend fun preview(args: JsonObject): String? = null
}
