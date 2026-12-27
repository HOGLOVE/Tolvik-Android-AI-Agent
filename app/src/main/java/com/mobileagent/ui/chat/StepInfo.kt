package com.mobileagent.ui.chat

import com.mobileagent.agent.ToolTrustFence
import com.mobileagent.util.WireJson
import java.net.URI
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * 步骤行文案模板：界面用 `stringResource` 取好传进来，纯函数本身不依赖 Compose。
 * 与 device 层 `DeviceStepLabels` 同一思路。
 */
data class StepLabels(
    val write: String,
    val read: String,
    val edit: String,
    val list: String,
    val delete: String,
    val create: String,
    val search: String,
    val shell: String,
    val web: String,
    val params: String,
    val result: String
)

/**
 * 一步工具调用的三段展示文本，供「步骤详情」分层渲染。
 *
 * 分成三段而不是拼成一整段，是因为三类信息的**性质不同、读法也不同**：
 * - [params]：调用前的输入（通常是 JSON），用户扫一眼确认「参数对不对」；
 * - [result]：调用成功时的输出，属于正常内容；
 * - [error]：调用失败时的报错原文，是**需要立刻被认出来的信号**。
 *
 * 若把错误文本和正常输出混在同一段、用同一颜色同一字重渲染，用户在长对话里根本分不清
 * 这条记录是「跑成功了给了结果」还是「失败了给了报错」；所以失败调用的返回文本必须走
 * 独立的 error 段，由界面用 colorScheme.error 渲染，正常返回走 result 段。
 *
 * 三个字段都是**已美化/已截断过的展示文本**，不含任何标题文案（标题由界面取资源键渲染），
 * 没有内容时为 null，界面据此隐藏对应的段。
 */
data class StepDetail(
    val params: String? = null,
    val result: String? = null,
    val error: String? = null
)

/**
 * 「工具调用 → 一行标题 + 详情文本」的推导（纯逻辑，无 Compose / Android 依赖，可 JVM 单测）。
 * 参数缺失或 JSON 非法一律回退成工具名本身，不抛异常。
 */
object StepInfo {

    private const val SHELL_MAX = 60
    private const val OTHER_MAX = 60
    private const val DETAIL_MAX = 400

    /** 失败步骤「一行错误摘要」的最大长度（含末位省略号）。 */
    private const val ERROR_HEAD_MAX = 120

    private val json = WireJson.parsing
    private val prettyJson = Json { prettyPrint = true }

    /** 语义图标键（"file"/"read"/…），界面按它选图标；纯函数不引 Compose 类型。 */
    fun iconKeyFor(name: String): String = when (name) {
        "write_file" -> "file"
        "read_file" -> "read"
        "edit_file", "apply_patch" -> "edit"
        "list_files" -> "list"
        "delete_file" -> "delete"
        "create_dir" -> "create"
        "search" -> "search"
        "run_shell" -> "shell"
        "http_fetch", "web_fetch" -> "web"
        else -> "other"
    }

    /** 一行标题，如 `写入: /workspace/test.txt`；参数缺失或 JSON 非法时回退为工具名。 */
    fun titleFor(name: String, argsJson: String, labels: StepLabels): String {
        val obj = argsObject(argsJson)
        return (when (name) {
            "write_file" -> stringArg(obj, "path")?.let { labels.write.format(it) }
            "read_file" -> stringArg(obj, "path")?.let { labels.read.format(it) }
            "edit_file", "apply_patch" -> stringArg(obj, "path")?.let { labels.edit.format(it) }
            "list_files" -> stringArg(obj, "path")?.let { labels.list.format(it) }
            "delete_file" -> stringArg(obj, "path")?.let { labels.delete.format(it) }
            "create_dir" -> stringArg(obj, "path")?.let { labels.create.format(it) }
            "search" -> stringArg(obj, "query")?.let { labels.search.format(it) }
            "run_shell" -> stringArg(obj, "command")
                ?.let { labels.shell.format(truncate(oneLine(it), SHELL_MAX)) }

            "http_fetch", "web_fetch" -> stringArg(obj, "url")?.let { labels.web.format(hostPath(it)) }
            else -> firstStringValue(obj)?.let { "$name: ${truncate(oneLine(it), OTHER_MAX)}" }
        }) ?: name
    }

    /**
     * 展开详情：把一步调用的「参数 / 返回 / 错误」拆成三段，各自截断到 [DETAIL_MAX] 字（含省略号）。
     *
     * - 参数：JSON 美化后截断；非法 JSON 沿用 [prettyOrRaw] 的原文本兜底（不能因为解析不了就丢掉信息）。
     * - 返回：trim 后为空 → 该段为 null；`ok == false` 时返回文本进 error 段（报错），否则进 result 段。
     * - [labels] 不参与计算：段标题由界面取资源键渲染，保留该参数是为了与本文件其它推导函数同一签名口径。
     */
    fun detailOf(argsJson: String, resultText: String, ok: Boolean, labels: StepLabels): StepDetail {
        val params = prettyOrRaw(argsJson)?.let { truncate(it, DETAIL_MAX) }
        // 不可信围栏是给模型看的防御性文本（1.23.44），用户只需要工具真正返回的内容。
        val body = ToolTrustFence.strip(resultText).trim().takeIf { it.isNotEmpty() }
            ?.let { truncate(it, DETAIL_MAX) }
        return StepDetail(
            params = params,
            result = if (ok) body else null,
            error = if (!ok) body else null
        )
    }

    /**
     * 失败步骤的「一行错误摘要」：折叠换行取首个非空行，超 [ERROR_HEAD_MAX] 字截断；全空白返回 null。
     * 用于失败步骤行未展开时，在标题下方直接显示一行错在哪，不必展开也能看出问题。
     */
    fun errorHeadline(resultText: String): String? =
        ToolTrustFence.strip(resultText).lineSequence()
            .map { oneLine(it) }
            .firstOrNull { it.isNotEmpty() }
            ?.let { truncate(it, ERROR_HEAD_MAX) }

    private fun argsObject(argsJson: String): JsonObject? =
        runCatching { json.parseToJsonElement(argsJson).jsonObject }.getOrNull()

    private fun stringArg(obj: JsonObject?, key: String): String? {
        val value = obj?.get(key) as? JsonPrimitive ?: return null
        if (!value.isString) return null
        return value.content.takeIf { it.isNotBlank() }
    }

    private fun firstStringValue(obj: JsonObject?): String? {
        obj ?: return null
        for ((_, value) in obj) {
            val primitive = value as? JsonPrimitive ?: continue
            if (primitive.isString && primitive.content.isNotBlank()) return primitive.content
        }
        return null
    }

    /** 参数 JSON 美化；非法 JSON 原样返回；空白串返回 null。 */
    private fun prettyOrRaw(argsJson: String): String? {
        val raw = argsJson.trim()
        if (raw.isEmpty()) return null
        return runCatching {
            prettyJson.encodeToString(JsonElement.serializer(), json.parseToJsonElement(raw))
        }.getOrDefault(raw)
    }

    /** url 取 host + path（丢掉 query），如 `api.github.com/repos/x`；解析不出 host 时原样返回。 */
    private fun hostPath(url: String): String {
        val raw = url.trim()
        return runCatching {
            val uri = URI(raw)
            val host = uri.host
            if (host.isNullOrBlank()) raw else host + uri.path.orEmpty()
        }.getOrDefault(raw)
    }

    private fun oneLine(text: String): String =
        text.trim().replace('\n', ' ').replace('\r', ' ')

    /** 超长时截到 [max] 个字符（末位是省略号）。 */
    private fun truncate(text: String, max: Int): String =
        if (text.length <= max) text else text.take(max - 1) + "…"
}
