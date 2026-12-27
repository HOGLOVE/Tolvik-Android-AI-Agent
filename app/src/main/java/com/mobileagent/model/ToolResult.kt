package com.mobileagent.model


data class ToolResult(
    val text: String,
    val isError: Boolean = false,
    /** 附带图片等附件：落在工具结果消息上，请求时可选地作为图片发给模型。 */
    val attachments: List<Attachment> = emptyList(),
    /**
     * 结果在宿主安全上限处被截断（二次完善 Batch 4）：text 不完整，后续内容已丢失。
     * 追加在末尾的带默认值字段：旧构造调用方不受影响。
     */
    val truncated: Boolean = false
) {
    companion object {
        fun ok(text: String, attachments: List<Attachment> = emptyList()) =
            ToolResult(text, isError = false, attachments = attachments)

        fun error(text: String) = ToolResult(text, isError = true)
    }
}
