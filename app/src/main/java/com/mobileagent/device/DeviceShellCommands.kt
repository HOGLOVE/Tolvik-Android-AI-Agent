package com.mobileagent.device

/** 设备 shell 命令构造与结果解析（Shizuku / Root 通道共用；纯函数，便于单测）。 */
object DeviceShellCommands {

    fun tap(x: Int, y: Int): String = "input tap $x $y"

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): String =
        "input swipe $x1 $y1 $x2 $y2 $durationMs"

    /** 长按用同点 swipe 实现。 */
    fun longPress(x: Int, y: Int, durationMs: Int): String = swipe(x, y, x, y, durationMs)

    fun inputText(text: String): String = "input text \"${escape(text)}\""

    fun keyEvent(key: String): String? = when (key.lowercase()) {
        "back" -> "input keyevent KEYCODE_BACK"
        "home" -> "input keyevent KEYCODE_HOME"
        "recents", "recent" -> "input keyevent KEYCODE_APP_SWITCH"
        "notifications" -> "input keyevent KEYCODE_NOTIFICATION"
        else -> null
    }

    /** `monkey -p` 前必须校验包名，否则 ``; rm -rf`` 之类会直接被拼进 shell。 */
    fun launchApp(packageName: String): String? {
        if (!PACKAGE_NAME.matches(packageName)) return null
        return "monkey -p $packageName -c android.intent.category.LAUNCHER 1"
    }

    /** uiautomator dump 到指定路径后直接输出并立即删除临时文件，避免共享存储长期残留屏幕内容。 */
    fun dumpUi(path: String): String {
        val q = singleQuote(path)
        return "uiautomator dump $q >/dev/null 2>&1; cat $q; rm -f $q"
    }

    fun screenshot(path: String): String = "screencap -p ${singleQuote(path)}"

    private fun singleQuote(raw: String): String = "'${raw.replace("'", "'\\''")}'"

    /**
     * input text 的转义：命令最终经 `sh -c` 执行，文本包在双引号里，
     * 所以除引号/反斜杠外还必须转义 `$` 与反引号（否则会被命令替换），并去掉换行。
     */
    fun escape(text: String): String = text
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("$", "\\$")
        .replace("`", "\\`")
        .replace("\n", " ")
        .replace("\r", " ")
        .replace(" ", "%s")

    private val PACKAGE_NAME = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")
    private val NODE_REGEX = Regex("<node[^>]*>")
    private val ATTR_TEXT_REGEX = Regex("text=\"([^\"]*)\"")
    private val ATTR_DESC_REGEX = Regex("content-desc=\"([^\"]*)\"")
    private val ATTR_BOUNDS_REGEX = Regex("bounds=\"([^\"]*)\"")

    /** 把 uiautomator 的 XML 压成易读的控件行（text/desc/bounds/clickable）。 */
    fun compactUiXml(xml: String, maxNodes: Int = 400): String {
        val builder = StringBuilder()
        var count = 0
        NODE_REGEX.findAll(xml).forEach { match ->
            if (count >= maxNodes) return@forEach
            val node = match.value
            val text = ATTR_TEXT_REGEX.find(node)?.groupValues?.get(1)
            val desc = ATTR_DESC_REGEX.find(node)?.groupValues?.get(1)
            val bounds = ATTR_BOUNDS_REGEX.find(node)?.groupValues?.get(1)
            val clickable = node.contains("clickable=\"true\"")
            val editable = node.contains("class=\"android.widget.EditText\"")
            if (text.isNullOrBlank() && desc.isNullOrBlank() && !clickable && !editable) return@forEach
            count++
            if (!text.isNullOrBlank()) builder.append("text=\"").append(text).append("\" ")
            if (!desc.isNullOrBlank()) builder.append("desc=\"").append(desc).append("\" ")
            if (bounds != null) builder.append("bounds=").append(bounds).append(" ")
            if (clickable) builder.append("clickable ")
            if (editable) builder.append("editable ")
            builder.append('\n')
        }
        return if (builder.isEmpty()) "（当前界面没有可读控件）" else builder.toString()
    }

}
