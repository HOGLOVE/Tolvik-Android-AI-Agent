package com.mobileagent.device

/**
 * 设备通道自检的结果整理：纯逻辑，便于单测。
 *
 * 文案不走硬编码：标签由调用方（Compose 侧）从字符串资源取好后经 [Labels] 注入，
 * 这样纯函数保持可单测，同时中英文都能正确显示。
 */
object DeviceSelfCheck {

    /** 控件树文本里可读控件的数量（成功时每行一个控件，行内含 bounds=）。 */
    fun countNodes(uiTree: String): Int = uiTree.lineSequence().count { it.contains("bounds=") }

    /** 报告文案模板：全部字段由调用方按当前语言提供。 */
    data class Labels(
        val channel: (String) -> String,
        val failed: (String) -> String,
        val capabilities: (String) -> String,
        val capabilitiesNone: String,
        val nodesUnread: String,
        val nodesZero: String,
        val nodesCount: (Int) -> String,
        val screenshotFailed: String,
        val screenshotUnknownSize: (String) -> String,
        val screenshotSaved: (String, Int) -> String
    )

    fun formatReport(
        channel: String,
        capabilities: List<String>,
        nodeCount: Int?,
        screenshotName: String?,
        screenshotBytes: Long?,
        error: String?,
        labels: Labels = Labels(
            channel = { "通道：$it" },
            failed = { "结果：失败 —— $it" },
            capabilities = { "能力：$it" },
            capabilitiesNone = "无",
            nodesUnread = "控件树：未读取",
            nodesZero = "控件树：读到 0 个控件（读屏可能被系统限制）",
            nodesCount = { "控件树：读到 $it 个控件" },
            screenshotFailed = "截屏：失败",
            screenshotUnknownSize = { "截屏：已保存 $it（大小未知）" },
            screenshotSaved = { name, kb -> "截屏：已保存 $name（$kb KB）" }
        )
    ): String = buildString {
        if (error != null) {
            append(labels.channel(channel)).append('\n')
            append(labels.failed(error))
            return@buildString
        }
        append(labels.channel(channel)).append('\n')
        append(
            labels.capabilities(
                capabilities.joinToString("、").ifEmpty { labels.capabilitiesNone }
            )
        ).append('\n')
        append(
            when {
                nodeCount == null -> labels.nodesUnread
                nodeCount == 0 -> labels.nodesZero
                else -> labels.nodesCount(nodeCount)
            }
        ).append('\n')
        append(
            when {
                screenshotName == null -> labels.screenshotFailed
                screenshotBytes == null -> labels.screenshotUnknownSize(screenshotName)
                else -> labels.screenshotSaved(screenshotName, (screenshotBytes / 1024).toInt())
            }
        )
    }
}
