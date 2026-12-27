package com.mobileagent.agent.tools

import android.content.Context
import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.ToolTrust
import com.mobileagent.agent.stringArg
import com.mobileagent.browser.BrowserEngine
import com.mobileagent.browser.BrowserSnapshot
import com.mobileagent.model.Attachment
import com.mobileagent.model.ToolResult
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * 内置浏览器的只读工具（1.21.24）。
 *
 * 两个用途：带 `url` 时打开网页；不带时读当前页快照。写操作（点按/输入）留给 browser_act，
 * 所以这里 `isReadOnly = true`，可以并行、不需要确认浮层。
 */
class BrowserToolRead(private val context: Context) : AgentTool {

    override val name: String = "browser_read"

    override val description: String =
        "内置浏览器读取。带 url 时打开该网页（仅 http/https，拒绝本机与内网地址），" +
            "随后返回页面标题和可交互元素的语义树（YAML，元素带 ref 编号，供后续点按引用）；" +
            "不带 url 时只读当前页快照，不导航。页面需要先渲染出来的重脚本站点会自动等 load 完成。"

    override val isReadOnly: Boolean = true

    /** 页面语义树来自外部网页（且往往是用户已登录的页面），按不可信处理（1.23.44）。 */
    override val trust: ToolTrust = ToolTrust.UNTRUSTED

    override val timeoutMs: Long = 40_000L

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("url") {
            put("type", "string")
            put("description", "要打开的完整 http(s) 地址；留空＝只读当前页，不导航")
        }
        putJsonObject("view") {
            put("type", "string")
            put("description", "读取视图：snapshot（默认，页面语义树）/ console（控制台日志）/ network（网络请求）/ screenshot（当前页截图）")
        }
        putJsonObject("max_chars") {
            put("type", "integer")
            put("description", "快照最多字符数，默认 ${BrowserSnapshot.DEFAULT_BUDGET}，范围 $MIN_CHARS-$MAX_CHARS")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult {
        val url = args.stringArg("url").trim()
        val view = args.stringArg("view", "snapshot").trim().lowercase()
        if (view !in VIEWS) {
            return ToolResult.error("不支持的 view=$view，可用：snapshot / console / network / screenshot")
        }
        val maxChars = args.stringArg("max_chars").toIntOrNull()
            ?.coerceIn(MIN_CHARS, MAX_CHARS)
            ?: BrowserSnapshot.DEFAULT_BUDGET

        if (url.isNotEmpty()) {
            val opened = BrowserEngine.open(context, url)
            if (!opened.ok) {
                return ToolResult.error("打开失败：${opened.error}")
            }
        }

        return when (view) {
            "console" -> consoleResult(url)
            "network" -> networkResult(url)
            "screenshot" -> screenshotResult()
            else -> ToolResult.ok(pageHeader(url) + BrowserEngine.snapshot(context, maxChars))
        }
    }

    /** 「已打开/当前页 + 标题 + 页面错误」这一小段，四种 view 都带上，方便对上是哪个页面。 */
    private fun pageHeader(url: String): String {
        val current = BrowserEngine.current
        return buildString {
            if (url.isEmpty()) append("当前页：") else append("已打开：")
            append(current.url.ifEmpty { url.ifEmpty { "(无)" } })
            if (current.title.isNotEmpty()) {
                append('\n')
                append("标题：")
                append(current.title)
            }
            if (current.error.isNotEmpty()) {
                append('\n')
                append("页面错误：")
                append(current.error)
            }
            append('\n')
        }
    }

    private fun consoleResult(url: String): ToolResult {
        val lines = BrowserEngine.consoleLog()
        val header = pageHeader(url)
        if (lines.isEmpty()) {
            return ToolResult.ok(header + "控制台没有输出（页面未调用 console，或已被下一次导航清空）")
        }
        val body = lines.joinToString("\n") { line ->
            buildString {
                append('[').append(line.level).append("] ")
                append(line.message)
                if (line.source.isNotEmpty()) {
                    append("  (").append(line.source.substringAfterLast('/'))
                    if (line.line > 0) append(':').append(line.line)
                    append(')')
                }
            }
        }
        return ToolResult.ok(header + "控制台 " + lines.size + " 条：\n" + body)
    }

    private fun networkResult(url: String): ToolResult {
        val lines = BrowserEngine.networkLog()
        val header = pageHeader(url)
        if (lines.isEmpty()) {
            return ToolResult.ok(header + "没有记录到请求（页面可能是从缓存加载的，或还没发起资源请求）")
        }
        val body = lines.joinToString("\n") { line ->
            buildString {
                append('[').append(line.method).append("] ")
                append(line.url)
                if (line.mainFrame) append("  (主文档)")
            }
        }
        return ToolResult.ok(
            header + "请求 " + lines.size + " 条（只记请求侧，WebView 不暴露响应码）：\n" + body
        )
    }

    private suspend fun screenshotResult(): ToolResult {
        val shot = BrowserEngine.screenshot(context)
            ?: return ToolResult.error("截图失败：页面还没打开或宿主尺寸未知，先用 browser_read 打开网页再试")
        val attachment = Attachment(shot.path, shot.name, "image/png", Attachment.KIND_IMAGE)
        val kb = (shot.bytes + 1023) / 1024
        return ToolResult.ok(
            "截图已保存：${shot.name}（${shot.width}x${shot.height}，${kb}KB）\n${shot.path}",
            listOf(attachment)
        )
    }

    private companion object {
        const val MIN_CHARS = 2_000
        const val MAX_CHARS = 40_000
        val VIEWS = setOf("snapshot", "console", "network", "screenshot")
    }
}
