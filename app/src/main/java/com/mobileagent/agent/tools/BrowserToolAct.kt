package com.mobileagent.agent.tools

import android.content.Context
import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.ToolTrust
import com.mobileagent.agent.stringArg
import com.mobileagent.browser.BrowserActOutcome
import com.mobileagent.browser.BrowserEngine
import com.mobileagent.data.prefs.*
import com.mobileagent.model.ToolResult
import com.mobileagent.util.runCatchingCancellable
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * 内置浏览器的写操作工具（1.21.25）。
 *
 * 与 [BrowserToolRead] 的分工：读（导航/取快照）走 browser_read，写（点按/输入/滚动/历史）走这里。
 * `isReadOnly = false`，所以每次调用都会先过确认浮层；[preview] 给浮层一句人话描述。
 *
 * 失败不抛异常，而是回带 code 的结构化文本（obstructed / out_of_viewport / not_found /
 * disabled / no_history / no_page / value_mismatch），模型据此决定是滚动、重新取快照还是换元素。
 */
class BrowserToolAct(
    private val context: Context,
    private val settingsStoreProvider: (() -> SettingsStore)? = null
) : AgentTool {

    override val name: String = "browser_act"

    override val description: String =
        "内置浏览器写操作（会先请用户确认）。action=click 用 ref 点按元素；type 往 ref 输入文本" +
            "（submit=true 时按回车/提交表单）；fill 批量填表（fields=[{ref,value}]，会派发 input/change，" +
            "能驱动 React/Vue 受控组件）；select 选下拉项（ref+value，按 value 或可见文本匹配）；" +
            "press 派发按键（ref 可空=当前焦点；key=Enter/Tab/Esc，只派发事件、不代提交表单）；" +
            "wait_for 轮询等条件出现（text|ref|selector 至少给一个，" +
            "timeout_ms 默认 15000、上限 30000）；scroll 滚动页面（direction=down/up/top/bottom，可给 pixels）；" +
            "back/forward/reload 走浏览器历史。ref 必须来自最近一次 browser_read 快照；" +
            "返回里的 code 说明失败原因（obstructed=被遮挡、out_of_viewport=视口外、not_found=页面已变化需重新取快照）。"

    override val isReadOnly: Boolean = false

    /** 回读的是页面自身状态（外部网页内容），按不可信处理（1.23.44）。 */
    override val trust: ToolTrust = ToolTrust.UNTRUSTED

    override val timeoutMs: Long = 55_000L

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("action") {
            put("type", "string")
            putJsonArray("enum") {
                listOf(
                    "click", "type", "fill", "select", "press", "wait_for",
                    "scroll", "back", "forward", "reload",
                    "tab_new", "tab_switch", "tab_close", "tab_list", "eval"
                ).forEach { add(JsonPrimitive(it)) }
            }
            put("description", "要执行的动作")
        }
        putJsonObject("ref") {
            put("type", "string")
            put("description", "browser_read 快照里的元素编号（click/type/select 必填；press 可空=当前焦点）")
        }
        putJsonObject("text") {
            put("type", "string")
            put("description", "要输入的文本（type 必填）；wait_for 时是要等待出现的页面文本")
        }
        putJsonObject("fields") {
            put("type", "array")
            put("description", "fill 用：字段列表，形如 [{\"ref\":\"e3\",\"value\":\"张三\"}]")
            putJsonObject("items") {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("ref") { put("type", "string") }
                    putJsonObject("value") { put("type", "string") }
                }
                putJsonArray("required") {
                    add(JsonPrimitive("ref"))
                    add(JsonPrimitive("value"))
                }
            }
        }
        putJsonObject("key") {
            put("type", "string")
            putJsonArray("enum") {
                listOf("Enter", "Tab", "Esc", "Escape")
                    .forEach { add(JsonPrimitive(it)) }
            }
            put("description", "press 用：要派发的按键")
        }
        putJsonObject("value") {
            put("type", "string")
            put("description", "select 用：要选中的选项 value 或可见文本")
        }
        putJsonObject("selector") {
            put("type", "string")
            put("description", "wait_for 用：等待命中的 CSS 选择器")
        }
        putJsonObject("timeout_ms") {
            put("type", "integer")
            put("description", "wait_for 用：最长等待毫秒数，默认 15000，上限 30000")
        }
        putJsonObject("submit") {
            put("type", "boolean")
            put("description", "type 时是否按回车/提交表单，默认 false")
        }
        putJsonObject("direction") {
            put("type", "string")
            putJsonArray("enum") {
                listOf("down", "up", "top", "bottom").forEach { add(JsonPrimitive(it)) }
            }
            put("description", "滚动方向，默认 down")
        }
        putJsonObject("pixels") {
            put("type", "integer")
            put("description", "滚动步长（像素）；不填按一屏的 85% 滚动")
        }
        putJsonObject("tab_id") {
            put("type", "integer")
            put("description", "tab_switch / tab_close 用：标签编号，来自 tab_list 或 browser_read 快照头")
        }
        putJsonObject("url") {
            put("type", "string")
            put("description", "tab_new 用：新标签要打开的 http(s) 地址；留空则只开空白标签")
        }
        putJsonObject("code") {
            put("type", "string")
            put("description", "eval 用：要在页面里执行的 JS 表达式或语句，结果会 JSON 化返回")
        }
    }

    override suspend fun preview(args: JsonObject): String? {
        val action = args.stringArg("action").trim().lowercase()
        return when (action) {
            "click" -> "点按页面元素 ref=${args.stringArg("ref").ifEmpty { "?" }}"
            "type" -> {
                val ref = args.stringArg("ref").ifEmpty { "?" }
                val text = args.stringArg("text")
                "在 ref=$ref 输入「$text」" + if (args.boolArg("submit")) "并提交" else ""
            }
            "scroll" -> "滚动页面：" + args.stringArg("direction", "down")
            "fill" -> "填写 " + args.fieldsArg().size + " 个字段"
            "select" -> "在下拉框 ref=${args.stringArg("ref").ifEmpty { "?" }} 选择「${args.stringArg("value")}」"
            "press" -> "按 " + args.stringArg("key", "Enter") +
                (args.stringArg("ref").takeIf { it.isNotEmpty() }?.let { "（ref=$it）" } ?: "（当前焦点）")
            "wait_for" -> "等待条件出现（最多 " + (args.stringArg("timeout_ms").toLongOrNull() ?: 15_000L) + "ms）"
            "back" -> "浏览器后退"
            "forward" -> "浏览器前进"
            "reload" -> "刷新当前页"
            "tab_new" -> "新建标签" + args.stringArg("url").let { if (it.isEmpty()) "（空白页）" else "并打开 $it" }
            "tab_switch" -> "切到标签 " + args.stringArg("tab_id").ifEmpty { "?" }
            "tab_close" -> "关闭标签 " + args.stringArg("tab_id").ifEmpty { "?" }
            "tab_list" -> "列出所有标签"
            "eval" -> "执行 JS：" + args.stringArg("code").take(40)
            else -> null
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult {
        val action = args.stringArg("action").trim().lowercase()
        val outcome: BrowserActOutcome = when (action) {
            "click" -> {
                val ref = args.stringArg("ref").trim()
                if (ref.isEmpty()) return ToolResult.error("click 需要 ref（来自 browser_read 快照的元素编号）")
                BrowserEngine.click(ref)
            }
            "type" -> {
                val ref = args.stringArg("ref").trim()
                if (ref.isEmpty()) return ToolResult.error("type 需要 ref（来自 browser_read 快照的元素编号）")
                val text = args.stringArg("text")
                if (text.isEmpty()) return ToolResult.error("type 需要 text")
                BrowserEngine.typeInto(ref, text, args.boolArg("submit"))
            }
            "fill" -> {
                val fields = args.fieldsArg()
                if (fields.isEmpty()) {
                    return ToolResult.error(
                        "fill 需要 fields，形如 [{\"ref\":\"e3\",\"value\":\"张三\"}]（ref 来自 browser_read 快照）"
                    )
                }
                BrowserEngine.fillFields(fields)
            }
            "select" -> {
                val ref = args.stringArg("ref").trim()
                if (ref.isEmpty()) return ToolResult.error("select 需要 ref（下拉框的元素编号）")
                val value = args.stringArg("value")
                if (value.isEmpty()) return ToolResult.error("select 需要 value（选项 value 或可见文本）")
                BrowserEngine.selectOption(ref, value)
            }
            "press" -> {
                val key = args.stringArg("key").trim()
                val allowed = setOf("Enter", "Tab", "Esc", "Escape")
                if (key !in allowed) {
                    return ToolResult.error("press 需要 key，可用：Enter / Tab / Esc")
                }
                BrowserEngine.pressKey(args.stringArg("ref").trim(), key)
            }
            "wait_for" -> {
                val text = args.stringArg("text")
                val ref = args.stringArg("ref").trim()
                val selector = args.stringArg("selector").trim()
                if (text.isEmpty() && ref.isEmpty() && selector.isEmpty()) {
                    return ToolResult.error("wait_for 需要 text、ref、selector 至少给一个")
                }
                val budget = args.stringArg("timeout_ms").toLongOrNull() ?: 15_000L
                BrowserEngine.waitFor(text, ref, selector, budget)
            }
            "scroll" -> {
                val direction = args.stringArg("direction", "down").trim().lowercase()
                if (direction !in SCROLL_DIRECTIONS) {
                    return ToolResult.error("不支持的 direction=$direction，可用：down/up/top/bottom")
                }
                BrowserEngine.scrollPage(direction, args.stringArg("pixels").toIntOrNull() ?: 0)
            }
            "back" -> BrowserEngine.goBack()
            "forward" -> BrowserEngine.goForward()
            "reload" -> BrowserEngine.reloadAct()
            "tab_new" -> BrowserEngine.newTab(context, args.stringArg("url").trim())
            "tab_switch" -> {
                val id = args.stringArg("tab_id").trim().toIntOrNull()
                    ?: return ToolResult.error("tab_switch 需要整数 tab_id（先用 tab_list 看编号）")
                BrowserEngine.switchTab(id)
            }
            "tab_close" -> {
                val id = args.stringArg("tab_id").trim().toIntOrNull()
                    ?: return ToolResult.error("tab_close 需要整数 tab_id（先用 tab_list 看编号）")
                BrowserEngine.closeTab(id)
            }
            "tab_list" -> {
                val tabs = BrowserEngine.listTabs()
                BrowserActOutcome(
                    ok = true,
                    code = "tab_list",
                    message = if (tabs.isEmpty()) "当前没有打开的标签" else tabs.joinToString("\n") { t ->
                        "#" + t.id + (if (t.active) "（当前）" else "") +
                            " " + t.title.ifEmpty { "(无标题)" } + " — " + t.url
                    }
                )
            }
            "eval" -> {
                val code = args.stringArg("code")
                if (code.isEmpty()) return ToolResult.error("eval 需要 code（要执行的 JS）")
                if (!evalEnabled()) {
                    return ToolResult.error(
                        "eval 已关闭：JS 能读写页面与登录态，默认不开。" +
                            "确认要用时，在 设置 → 高级 → 浏览器执行 JS 里打开后再调。"
                    )
                }
                BrowserEngine.evalScript(code)
            }
            else -> return ToolResult.error(
                "未知 action=${action.ifEmpty { "(空)" }}，可用：click/type/fill/select/press/wait_for/scroll/back/forward/reload" +
                    "/tab_new/tab_switch/tab_close/tab_list/eval"
            )
        }

        val text = outcome.summary() + pageFooter()
        // 业务失败（遮挡、找不到、没有历史）不是系统错误，但要让模型看到 error 级别的结果去纠正
        return if (outcome.ok) ToolResult.ok(text) else ToolResult.error(text)
    }

    /** eval 开关（1.21.28）：默认关，读不到设置也按关处理，宁可拒绝也不放开；取消异常原样上抛。 */
    private suspend fun evalEnabled(): Boolean = runCatchingCancellable {
        (settingsStoreProvider?.invoke() ?: SettingsStore(context)).settings.first().browserEvalEnabled
    }.getOrDefault(false)

    private fun pageFooter(): String {
        val page = BrowserEngine.current
        return buildString {
            append('\n').append("当前页：").append(page.url.ifEmpty { "(无)" })
            if (page.title.isNotEmpty()) append(" | 标题：").append(page.title)
            if (page.canGoBack) append(" | 可后退")
            if (page.canGoForward) append(" | 可前进")
            if (page.error.isNotEmpty()) append(" | 页面错误：").append(page.error)
        }
    }

    private fun JsonObject.boolArg(key: String): Boolean =
        runCatching { this[key]?.jsonPrimitive?.booleanOrNull }.getOrNull() == true

    private fun JsonObject.fieldsArg(): List<Pair<String, String>> {
        val array = this["fields"] as? JsonArray ?: return emptyList()
        return array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val ref = obj.stringArg("ref").trim()
            if (ref.isEmpty()) return@mapNotNull null
            ref to obj.stringArg("value")
        }
    }

    private companion object {
        val SCROLL_DIRECTIONS = setOf("down", "up", "top", "bottom")
    }
}
