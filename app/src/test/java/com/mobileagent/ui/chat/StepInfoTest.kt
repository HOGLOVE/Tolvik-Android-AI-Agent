package com.mobileagent.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StepInfoTest {

    private val labels = StepLabels(
        write = "写入: %s",
        read = "读取: %s",
        edit = "编辑: %s",
        list = "列出: %s",
        delete = "删除: %s",
        create = "创建: %s",
        search = "搜索: %s",
        shell = "命令: %s",
        web = "请求: %s",
        params = "参数",
        result = "返回"
    )

    @Test
    fun fileToolTitles() {
        assertEquals(
            "写入: /workspace/test.txt",
            StepInfo.titleFor("write_file", """{"path":"/workspace/test.txt","content":"hi"}""", labels)
        )
        assertEquals(
            "读取: /workspace/test.txt",
            StepInfo.titleFor("read_file", """{"path":"/workspace/test.txt"}""", labels)
        )
        assertEquals(
            "编辑: /workspace/test.txt",
            StepInfo.titleFor("edit_file", """{"path":"/workspace/test.txt","old_string":"a","new_string":"b"}""", labels)
        )
        assertEquals(
            "列出: /workspace",
            StepInfo.titleFor("list_files", """{"path":"/workspace"}""", labels)
        )
        assertEquals(
            "删除: /workspace/test.txt",
            StepInfo.titleFor("delete_file", """{"path":"/workspace/test.txt"}""", labels)
        )
        assertEquals(
            "创建: /workspace/dir",
            StepInfo.titleFor("create_dir", """{"path":"/workspace/dir"}""", labels)
        )
    }

    @Test
    fun searchTitleUsesQuery() {
        assertEquals(
            "搜索: fun main",
            StepInfo.titleFor("search", """{"query":"fun main","path":""}""", labels)
        )
    }

    @Test
    fun shellTitleTruncatesToLimit() {
        assertEquals("命令: ls -la", StepInfo.titleFor("run_shell", """{"command":"ls -la"}""", labels))

        val long = "a".repeat(100)
        val title = StepInfo.titleFor("run_shell", """{"command":"$long"}""", labels)
        assertEquals("命令: ".length + 60, title.length)
        assertTrue(title.endsWith("…"))
    }

    @Test
    fun shellCommandCollapsesNewlines() {
        assertEquals(
            "命令: echo a echo b",
            StepInfo.titleFor("run_shell", """{"command":"echo a\necho b"}""", labels)
        )
    }

    @Test
    fun webTitleUsesHostAndPath() {
        assertEquals(
            "请求: api.github.com/repos/x",
            StepInfo.titleFor("http_fetch", """{"url":"https://api.github.com/repos/x?page=2"}""", labels)
        )
        assertEquals(
            "请求: example.com",
            StepInfo.titleFor("web_fetch", """{"url":"https://example.com"}""", labels)
        )
        // 解析不出 host 时原样展示
        assertEquals(
            "请求: not-a-url",
            StepInfo.titleFor("http_fetch", """{"url":"not-a-url"}""", labels)
        )
    }

    @Test
    fun missingOrBrokenArgsFallBackToToolName() {
        assertEquals("write_file", StepInfo.titleFor("write_file", "{}", labels))
        assertEquals("write_file", StepInfo.titleFor("write_file", "", labels))
        assertEquals("write_file", StepInfo.titleFor("write_file", "not json", labels))
        assertEquals("read_file", StepInfo.titleFor("read_file", """{"path":""}""", labels))
        assertEquals("search", StepInfo.titleFor("search", """{"query":1}""", labels))
    }

    @Test
    fun otherToolsUseNameAndFirstString() {
        assertEquals(
            "memory: add",
            StepInfo.titleFor("memory", """{"action":"add","content":"x"}""", labels)
        )
        // 跳过非字符串值，取第一个字符串
        assertEquals(
            "custom_tool: hello",
            StepInfo.titleFor("custom_tool", """{"n":1,"q":"hello","z":"world"}""", labels)
        )
        // 没有字符串值或整体非法 → 工具名
        assertEquals("todo", StepInfo.titleFor("todo", """{"count":3}""", labels))
        assertEquals("todo", StepInfo.titleFor("todo", "oops", labels))
    }

    @Test
    fun otherToolArgsTruncated() {
        val long = "x".repeat(100)
        val title = StepInfo.titleFor("custom_tool", """{"q":"$long"}""", labels)
        assertEquals("custom_tool: ".length + 60, title.length)
        assertTrue(title.endsWith("…"))
    }

    @Test
    fun detailPrettyPrintsArgsAndKeepsResult() {
        val detail = StepInfo.detailOf(
            """{"path":"/workspace/test.txt","content":"hi"}""",
            "OK",
            ok = true,
            labels = labels
        )
        val params = detail.params!!
        assertTrue(params.startsWith("{\n"))
        assertTrue(params.contains("\"path\""))
        assertTrue(params.contains("/workspace/test.txt"))
        assertEquals("OK", detail.result)
        assertNull(detail.error)
    }

    @Test
    fun detailFallsBackToRawArgs() {
        val detail = StepInfo.detailOf("raw text", "done", ok = true, labels = labels)
        assertEquals("raw text", detail.params)
        assertEquals("done", detail.result)
        assertNull(detail.error)
    }

    @Test
    fun detailTruncatesEachPart() {
        val long = "y".repeat(1000)
        val detail = StepInfo.detailOf("""{"q":"$long"}""", long, ok = true, labels = labels)
        // 参数与返回各自截到 400 字（含末位省略号），两段互不影响
        assertEquals(400, detail.params!!.length)
        assertEquals(400, detail.result!!.length)
        assertTrue(detail.params!!.endsWith("…"))
        assertTrue(detail.result!!.endsWith("…"))
    }

    @Test
    fun detailSkipsEmptySections() {
        assertEquals(StepDetail(params = "{}"), StepInfo.detailOf("{}", "", ok = true, labels = labels))
        assertEquals(
            StepDetail(result = "ok"),
            StepInfo.detailOf("", "ok", ok = true, labels = labels)
        )
        assertEquals(StepDetail(), StepInfo.detailOf("", "", ok = true, labels = labels))
    }

    @Test
    fun detailOfPutsFailureTextInErrorSection() {
        val detail = StepInfo.detailOf(
            """{"path":"/workspace/x.txt"}""",
            "Permission denied",
            ok = false,
            labels = labels
        )
        // 失败：报错文本只能进 error 段，不能混进 result 段
        assertEquals("Permission denied", detail.error)
        assertNull(detail.result)
        assertTrue(detail.params!!.contains("/workspace/x.txt"))
    }

    @Test
    fun detailOfPutsSuccessTextInResultSection() {
        val detail = StepInfo.detailOf("""{"path":"/workspace/x.txt"}""", "done", ok = true, labels = labels)
        assertEquals("done", detail.result)
        assertNull(detail.error)
    }

    @Test
    fun detailOfBlankResultLeavesNoBodySection() {
        val ok = StepInfo.detailOf("{}", "   \n\t ", ok = true, labels = labels)
        assertEquals(StepDetail(params = "{}"), ok)
        assertNull(ok.result)
        assertNull(ok.error)

        val failed = StepInfo.detailOf("", "\n\n", ok = false, labels = labels)
        assertEquals(StepDetail(), failed)
        assertNull(failed.error)
    }

    @Test
    fun detailOfKeepsRawTextWhenJsonIsInvalid() {
        val detail = StepInfo.detailOf("not json", "done", ok = true, labels = labels)
        assertEquals("not json", detail.params)
    }

    @Test
    fun detailOfTruncatesErrorSectionToo() {
        val long = "e".repeat(1000)
        val detail = StepInfo.detailOf("{}", long, ok = false, labels = labels)
        assertEquals(400, detail.error!!.length)
        assertTrue(detail.error!!.endsWith("…"))
        assertNull(detail.result)
    }

    @Test
    fun errorHeadlineTakesFirstNonBlankLine() {
        assertEquals(
            "Error: boom",
            StepInfo.errorHeadline("Error: boom\n  at line 2\n  at line 3")
        )
    }

    @Test
    fun errorHeadlineSkipsLeadingBlankLines() {
        assertEquals("real error", StepInfo.errorHeadline("\n   \n  real error  \nmore"))
    }

    @Test
    fun errorHeadlineReturnsNullOnBlankText() {
        assertNull(StepInfo.errorHeadline(""))
        assertNull(StepInfo.errorHeadline("   \n\t\n  "))
    }

    @Test
    fun errorHeadlineTruncatesPastLimit() {
        val headline = StepInfo.errorHeadline("e".repeat(300))
        assertEquals(120, headline!!.length)
        assertTrue(headline.endsWith("…"))
    }

    @Test
    fun errorHeadlineKeepsShortLineIntact() {
        assertEquals("boom", StepInfo.errorHeadline("   boom   "))
        assertEquals("boom", StepInfo.errorHeadline("boom"))
    }

    @Test
    fun iconKeys() {
        assertEquals("file", StepInfo.iconKeyFor("write_file"))
        assertEquals("read", StepInfo.iconKeyFor("read_file"))
        assertEquals("edit", StepInfo.iconKeyFor("edit_file"))
        assertEquals("list", StepInfo.iconKeyFor("list_files"))
        assertEquals("delete", StepInfo.iconKeyFor("delete_file"))
        assertEquals("create", StepInfo.iconKeyFor("create_dir"))
        assertEquals("search", StepInfo.iconKeyFor("search"))
        assertEquals("shell", StepInfo.iconKeyFor("run_shell"))
        assertEquals("web", StepInfo.iconKeyFor("http_fetch"))
        assertEquals("web", StepInfo.iconKeyFor("web_fetch"))
        assertEquals("other", StepInfo.iconKeyFor("generate_image"))
        assertEquals("other", StepInfo.iconKeyFor("mcp_abcd_foo"))
    }
}
