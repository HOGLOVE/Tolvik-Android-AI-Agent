package com.mobileagent.agent

/**
 * 单条附件文本最多注入 [MAX_ATTACHMENT_CHARS] 个字符。
 *
 * 提到文件级是为了让 [renderTextAttachment] 能作为纯函数单测（原来藏在
 * [AgentRunner] 的 private companion 里，测试无法构造口径一致的长文本）。
 */
internal const val MAX_ATTACHMENT_CHARS = 60_000

/**
 * 用户消息正文为空时，落库与回灌统一使用这条占位。
 *
 * 空正文有两个来源：附件-only 发送（队列层刻意放行），以及输入回写竞态导致 typedText
 * 为空。两者都会让 DB 里 content 为 ""，进而让 contentFor 返回 null —— 请求体里那条
 * user 消息会整个丢掉 content 字段（序列化器 explicitNulls = false），模型读到的就是
 * 「用户消息是空的」。补一层非空占位后，气泡不再显示省略号，模型侧也不会再丢这一轮。
 */
internal fun blankUserTextPlaceholder(attachmentCount: Int): String =
    if (attachmentCount > 0) "[用户只发送了 $attachmentCount 个附件，未输入正文]"
    else "[用户未输入正文就发送了这条消息]"

/**
 * 文本附件在工作区里的副本目录（相对当前工作区根）。
 *
 * 发送时由 `ChatViewModel` 复制一份进来，目的只是让模型能用 `read_file`
 * 读到被截断的原文——filesDir 里的副本不在工作区，read_file 够不到。
 */
internal const val ATTACHMENT_WORKSPACE_DIR = ".attachments"

/** 附件文本的读取结果：[content] 最多 [MAX_ATTACHMENT_CHARS] 字符，[totalChars] 是原文总长。 */
internal data class AttachmentText(val content: String, val totalChars: Int)

/**
 * 把一条文本附件渲染成注入给模型的正文块。
 *
 * 抽成纯函数以便单测四种情形：整读、读取失败、截断、空文件。
 * 工作区副本路径必须一并给出，模型才能在截断后用 read_file 分段读全原文。
 */
internal fun renderTextAttachment(
    name: String,
    content: String?,
    totalChars: Int,
    workspacePath: String? = null,
    limit: Int = MAX_ATTACHMENT_CHARS
): String {
    val copyHint = workspacePath?.takeIf { it.isNotBlank() }
    val header = if (copyHint == null) {
        "[附件文件 $name]"
    } else {
        "[附件文件 $name（工作区副本：$copyHint，read_file 可读）]"
    }
    if (content == null) {
        val reason = if (copyHint == null) {
            "（读取失败：文件不存在或不可读）"
        } else {
            "（读取失败：文件不存在或不可读；工作区副本：$copyHint）"
        }
        return "$header$reason"
    }
    return buildString {
        append(header).append('\n')
        if (content.isEmpty()) {
            append("(空文件)")
        } else {
            append("```\n").append(content).append("\n```")
            if (totalChars > content.length) {
                append("\n(已截断至 ").append(limit).append(" 字符，原文共 ")
                    .append(totalChars).append(" 字符；完整原文在工作区副本，可用 read_file 分段读全)")
            }
        }
    }
}
