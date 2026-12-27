package com.mobileagent.agent.tools

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.stringArg
import com.mobileagent.browser.BrowserSiteAllowlist
import com.mobileagent.model.ToolResult
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * 浏览器会话站点放行表管理后端：解耦全局单例与纯 JVM 单元测试。
 */
interface BrowserSiteAllowlistBackend {
    fun list(): List<String>
    fun revoke(host: String): Boolean
    fun clear(): Int
}

object DefaultBrowserSiteAllowlistBackend : BrowserSiteAllowlistBackend {
    override fun list(): List<String> = BrowserSiteAllowlist.snapshot()
    override fun revoke(host: String): Boolean = BrowserSiteAllowlist.revoke(host)
    override fun clear(): Int = BrowserSiteAllowlist.clear()
}

/**
 * 管理当前进程会话内已放行的浏览器站点（`BrowserSiteAllowlist`）。
 *
 * 安全设计：仅开放查询与**收紧权限**操作（`list` / `revoke` / `clear`），
 * 不开放对话内静默 `allow` 新站点，避免提示注入借此免除浏览器确认弹窗。
 */
class BrowserSitesTool(
    private val backend: BrowserSiteAllowlistBackend = DefaultBrowserSiteAllowlistBackend
) : AgentTool {

    override val name = "browser_sites"
    override val description =
        "查看或撤销本会话已放行的浏览器站点：list 列出已放行 host、revoke 撤销指定站点、clear 清空全部放行。" +
            "安全限制：放行新站点必须由用户在浏览器确认卡片中手动点击允许。"

    override val requiredArgs = listOf("action")

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("action") {
            put("type", "string")
            put("description", "list / revoke / clear")
        }
        putJsonObject("host") {
            put("type", "string")
            put("description", "revoke 时必填：要撤销的域名或 URL")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult {
        return when (val action = args.stringArg("action", "list").trim().lowercase()) {
            "list" -> {
                val hosts = backend.list()
                if (hosts.isEmpty()) {
                    ToolResult.ok("（当前会话没有已放行的浏览器站点）")
                } else {
                    ToolResult.ok("当前会话已放行 ${hosts.size} 个站点：\n" + hosts.joinToString("\n") { "- $it" })
                }
            }
            "revoke" -> {
                val host = args.stringArg("host").trim()
                if (host.isEmpty()) return ToolResult.error("revoke 需要提供 host")
                if (backend.revoke(host)) {
                    ToolResult.ok("已撤销站点放行：$host")
                } else {
                    ToolResult.error("未在放行列表中找到站点：$host")
                }
            }
            "clear" -> {
                val n = backend.clear()
                ToolResult.ok(if (n == 0) "放行列表本就为空" else "已清空全部 $n 个已放行站点")
            }
            "allow", "add" -> ToolResult.error(
                "安全限制：不能通过对话静默放行新浏览器站点，请由用户在浏览器操作确认卡片上手动放行。"
            )
            else -> ToolResult.error("未知 action：$action（支持 list / revoke / clear）")
        }
    }
}
