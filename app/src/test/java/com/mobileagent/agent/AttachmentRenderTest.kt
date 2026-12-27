package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 文本附件注入块的渲染口径。
 *
 * 四种情形必须区分开：整读、读取失败、被截断、空文件。
 * 其中「被截断」这条最关键——模型只能靠这行提示知道原文在工作区副本里，
 * 提示丢了就等于 60000 字符之后的原文对它不存在。
 */
class AttachmentRenderTest {

    @Test
    fun `正常整读时正文放在代码块里且不提截断`() {
        val out = renderTextAttachment(
            name = "notes.md",
            content = "# 标题\n正文",
            totalChars = "# 标题\n正文".length,
            workspacePath = ".attachments/uuid_notes.md"
        )
        assertTrue(out.startsWith("[附件文件 notes.md（工作区副本：.attachments/uuid_notes.md，read_file 可读）]"))
        assertTrue(out.contains("# 标题\n正文"))
        assertFalse(out.contains("已截断"))
    }

    @Test
    fun `读取失败时写明原因与工作区副本路径`() {
        val out = renderTextAttachment(
            name = "gone.txt",
            content = null,
            totalChars = 0,
            workspacePath = ".attachments/uuid_gone.txt"
        )
        assertTrue(out.contains("[附件文件 gone.txt"))
        assertTrue(out.contains("读取失败：文件不存在或不可读"))
        assertTrue(out.contains(".attachments/uuid_gone.txt"))
        assertFalse(out.contains("```"))
    }

    @Test
    fun `截断时追加已截断说明并给出原文总长`() {
        val limit = 10
        val full = "0123456789ABCDEFGHIJ" // 20 字符
        val out = renderTextAttachment(
            name = "big.log",
            content = full.take(limit),
            totalChars = full.length,
            workspacePath = ".attachments/uuid_big.log",
            limit = limit
        )
        assertTrue(out.contains("0123456789"))
        assertFalse(out.contains("ABCDEF"))
        assertTrue(out.contains("(已截断至 10 字符，原文共 20 字符；完整原文在工作区副本，可用 read_file 分段读全)"))
    }

    @Test
    fun `空文件不渲染空代码块`() {
        val out = renderTextAttachment(
            name = "empty.txt",
            content = "",
            totalChars = 0,
            workspacePath = null
        )
        assertTrue(out.contains("[附件文件 empty.txt]"))
        assertTrue(out.contains("(空文件)"))
        assertFalse(out.contains("```"))
        assertFalse(out.contains("已截断"))
    }

    @Test
    fun `默认上限为 60000 字符`() {
        assertEquals(60_000, MAX_ATTACHMENT_CHARS)
    }
}
