package com.mobileagent.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolContextPolicyTest {

    private fun args(vararg pairs: Pair<String, String>): JsonObject =
        JsonObject(pairs.associate { (k, v) -> k to JsonPrimitive(v) })

    private fun argsOf(vararg pairs: Pair<String, Any?>): JsonObject =
        JsonObject(pairs.filter { it.second != null }.associate { (k, v) ->
            k to when (v) {
                is Number -> JsonPrimitive(v)
                is Boolean -> JsonPrimitive(v)
                else -> JsonPrimitive(v.toString())
            }
        })

    // ---------- OutputClipping ----------

    @Test
    fun `短输出原样返回`() {
        val text = "ok"
        assertEquals(text, OutputClipping.clip(text, head = 100, tail = 100))
    }

    @Test
    fun `超长输出中间的错行会被保留`() {
        val filler = (1..500).joinToString("\n") { "noise line $it" }
        val text = "HEAD-HEAD\n" + filler + "\ncannot find symbol: Foo\n" + filler + "\nTAIL-TAIL"
        val clipped = OutputClipping.clip(text, head = 100, tail = 100)
        assertTrue(clipped.length < text.length)
        assertTrue(clipped.contains("cannot find symbol: Foo"))
        assertTrue(clipped.startsWith("HEAD-HEAD"))
        assertTrue(clipped.endsWith("TAIL-TAIL"))
    }

    @Test
    fun `无错行时退化为头尾截断`() {
        val text = "a".repeat(1000)
        val clipped = OutputClipping.clip(text, head = 100, tail = 100)
        assertTrue(clipped.contains("已省略"))
        assertFalse(clipped.contains("错误行"))
    }

    @Test
    fun `错误行预算用尽后停止搬运`() {
        val lines = (1..200).joinToString("\n") { "error: item $it padded-padded-padded-padded" }
        val text = "head\n" + lines + "\ntail"
        val clipped = OutputClipping.clip(text, head = 10, tail = 10, errorLineBudget = 100)
        // 预算 100 字符只装得下前几行，不能把 200 行全搬进来
        assertTrue(clipped.length < text.length)
    }

    @Test
    fun `错误信号识别`() {
        assertTrue(OutputClipping.looksLikeFailure("BUILD FAILED in 3s"))
        assertTrue(OutputClipping.looksLikeFailure("java.lang.IllegalStateException: boom"))
        assertTrue(OutputClipping.looksLikeFailure("bash: foo: command not found"))
        assertFalse(OutputClipping.looksLikeFailure("all good\n3 tests passed"))
        assertFalse(OutputClipping.looksLikeFailure(""))
    }

    // ---------- clipToolOutputForModel ----------

    @Test
    fun `失败输出放宽上限并保留错因`() {
        val body = (1..3000).joinToString("\n") { "log line $it" }
        val text = body + "\nAssertionError: expected 1 but was 2\n" + body
        val clipped = clipToolOutputForModel(text, isError = true)
        assertTrue(clipped.contains("AssertionError: expected 1 but was 2"))
    }

    @Test
    fun `普通超长输出仍按保守口径截断`() {
        val text = "x".repeat(20_000)
        val clipped = clipToolOutputForModel(text, isError = false)
        assertTrue(clipped.length < 4000)
    }

    @Test
    fun `文件类输出按工具声明的策略保留连续片段`() {
        val text = "x".repeat(30_000)
        val policy = ToolOutputPolicy(
            maxInlineChars = 18_000,
            clipMode = ToolOutputClipMode.PREFIX,
            continuationHint = "startLine/endLine 续读"
        )
        val clipped = clipToolOutputForModel(text, isError = false, policy = policy)
        assertTrue(clipped.startsWith("x".repeat(18_000)))
        assertTrue(clipped.contains("已省略 12000 字符"))
        assertTrue(clipped.contains("startLine/endLine 续读"))
    }

    @Test
    fun `失败输出未超上限时原样返回`() {
        val text = "error: small"
        assertEquals(text, clipToolOutputForModel(text, isError = true))
    }

    // ---------- CommandChain ----------

    @Test
    fun `单行命令可串联`() {
        assertTrue(CommandChain.chainable("ls -la"))
        assertFalse(CommandChain.chainable("for f in *; do\n echo \$f\ndone"))
        assertFalse(CommandChain.chainable("# just a comment"))
        assertFalse(CommandChain.chainable("   "))
    }

    @Test
    fun `chain 保留多行脚本原样`() {
        val chained = CommandChain.chain(listOf("cd app", "for f in *; do\n  echo \$f\ndone"))
        assertTrue(chained.startsWith("cd app"))
        assertTrue(chained.contains("for f in *"))
    }

    @Test
    fun `isChained 识别已有管道`() {
        assertTrue(CommandChain.isChained("ls | wc -l"))
        assertTrue(CommandChain.isChained("a && b"))
        assertFalse(CommandChain.isChained("ls -la"))
    }

    // ---------- 执行策略注入 ----------

    @Test
    fun `策略文本按开关拼接`() {
        assertEquals("", appendExecStrategy("", enabled = false))
        val injected = appendExecStrategy("人设", enabled = true)
        assertTrue(injected.startsWith("人设"))
        assertTrue(injected.contains(ExecStrategyTexts.CHAIN_COMMANDS))
        assertEquals(ExecStrategyTexts.CHAIN_COMMANDS, appendExecStrategy("", enabled = true))
        assertFalse(appendExecStrategy("", enabled = true, readFileEnabled = false).contains("read_file"))
        assertTrue(appendExecStrategy("", enabled = true, readFileEnabled = true).contains(EXEC_STRATEGY_READ_FILE_RULE))
    }

    @Test
    fun `策略文本含 exit 完成口径与耗时数字反轮询指引`() {
        val text = ExecStrategyTexts.CHAIN_COMMANDS
        assertTrue("缺 exit= 完成口径", text.contains("exit="))
        assertTrue("缺耗时数字反轮询指引", text.contains("91s") && text.contains("102s"))
        assertTrue("缺反空转口径", text.contains("空转"))
    }

    // ---------- 读缓存键 ----------

    @Test
    fun `只有只读工具产生缓存键`() {
        val sep = READ_CACHE_KEY_SEP
        assertEquals(
            "read_file${sep}a/b.kt${sep}*-*",
            readCacheKey("read_file", args("path" to "a/b.kt"))
        )
        // 段位：[0]=工具名 [1]=路径 [2]=query [3]=regex [4]=limit [5]=glob(空) [6]=大小写敏感(默认 1) [7]=上下文行数(默认 0)
        assertEquals(
            "search${sep}src${sep}foo${sep}0${sep}50${sep}${sep}1${sep}0",
            readCacheKey("search", argsOf("path" to "src", "query" to "foo"))
        )
        assertNull(readCacheKey("write_file", args("path" to "a/b.kt")))
        assertNull(readCacheKey("read_file", args("other" to "x")))
        assertNull(readCacheKey("read_file", args("path" to "  ")))
    }

    @Test
    fun `同一路径不同行段的读缓存键不同`() {
        val whole = readCacheKey("read_file", args("path" to "a.kt"))
        val head = readCacheKey("read_file", argsOf("path" to "a.kt", "startLine" to 1, "endLine" to 100))
        val tail = readCacheKey("read_file", argsOf("path" to "a.kt", "startLine" to 101, "endLine" to 200))
        val fromOnly = readCacheKey("read_file", argsOf("path" to "a.kt", "startLine" to 101))
        assertNotEquals(whole, head)
        assertNotEquals(head, tail)
        // 「一次带 endLine、一次不带」也不能算同一次读
        assertNotEquals(head, fromOnly)
        // 完全相同的行段才复用
        assertEquals(head, readCacheKey("read_file", argsOf("path" to "a.kt", "startLine" to 1, "endLine" to 100)))
    }

    @Test
    fun `行段读不会吃掉整读的缓存键`() {
        val cache = ReadCache()
        val whole = args("path" to "a.kt")
        cache.markDelivered("read_file", whole)
        assertTrue(cache.alreadyDelivered("read_file", whole))
        // 关键：整读已缓存后，紧接着读第 101–200 行必须照常下发
        val slice = argsOf("path" to "a.kt", "startLine" to 101, "endLine" to 200)
        assertFalse(cache.alreadyDelivered("read_file", slice))
    }

    @Test
    fun `同 query 不同 path 不共用缓存键`() {
        val a = readCacheKey("search", argsOf("path" to "src", "query" to "foo"))
        val b = readCacheKey("search", argsOf("path" to "test", "query" to "foo"))
        val c = readCacheKey("search", argsOf("query" to "foo"))
        assertNotEquals(a, b)
        assertNotEquals(a, c)
        // 段位 [5]=glob 为空、[6]=大小写敏感默认 1、[7]=上下文行数默认 0
        assertEquals(
            "search${READ_CACHE_KEY_SEP}*${READ_CACHE_KEY_SEP}foo${READ_CACHE_KEY_SEP}0${READ_CACHE_KEY_SEP}50" +
                "${READ_CACHE_KEY_SEP}${READ_CACHE_KEY_SEP}1${READ_CACHE_KEY_SEP}0",
            c
        )
    }

    @Test
    fun `search 的 regex 开关进缓存键`() {
        val plain = readCacheKey("search", argsOf("path" to "src", "query" to "foo"))
        val regex = readCacheKey("search", argsOf("path" to "src", "query" to "foo", "regex" to true))
        assertNotEquals("regex 开关不同却共用缓存键：$plain", plain, regex)
        // 显式 false 与省略等价（SearchTool 的默认值），键必须一致
        assertEquals(plain, readCacheKey("search", argsOf("path" to "src", "query" to "foo", "regex" to false)))
    }

    @Test
    fun `search 的 max_results 进缓存键`() {
        val base = argsOf("path" to "src", "query" to "foo")
        val small = readCacheKey("search", base)
        val large = readCacheKey("search", argsOf("path" to "src", "query" to "foo", "max_results" to 200))
        assertNotEquals("max_results 不同却共用缓存键：$small", small, large)
        // 省略与显式 50 等价（DEFAULT_RESULTS）
        assertEquals(small, readCacheKey("search", argsOf("path" to "src", "query" to "foo", "max_results" to 50)))
    }

    @Test
    fun `search 的 max_results 越界按钳制后取值`() {
        val sep = READ_CACHE_KEY_SEP
        // 尾部三段固定为 [5]=glob(空) [6]=case_sensitive(默认 1) [7]=context_lines(默认 0)
        // > MAX_RESULTS(200) 钳到 200，与 200 同键
        assertEquals(
            "search${sep}src${sep}foo${sep}0${sep}200${sep}${sep}1${sep}0",
            readCacheKey("search", argsOf("path" to "src", "query" to "foo", "max_results" to 9999))
        )
        // < 1 钳到 1；非法字符串退回默认 50
        assertEquals(
            "search${sep}src${sep}foo${sep}0${sep}1${sep}${sep}1${sep}0",
            readCacheKey("search", argsOf("path" to "src", "query" to "foo", "max_results" to 0))
        )
        assertEquals(
            "search${sep}src${sep}foo${sep}0${sep}50${sep}${sep}1${sep}0",
            readCacheKey("search", argsOf("path" to "src", "query" to "foo", "max_results" to "abc"))
        )
    }

    @Test
    fun `先小批量后大批量搜索不会被缓存吃掉`() {
        val cache = ReadCache()
        val small = argsOf("path" to "src", "query" to "foo", "max_results" to 5)
        val large = argsOf("path" to "src", "query" to "foo", "max_results" to 200)
        cache.markDelivered("search", small)
        assertTrue(cache.alreadyDelivered("search", small))
        // 关键回归：同 query 同 path，只改条数上限，必须照常下发
        assertFalse(cache.alreadyDelivered("search", large))
    }

    @Test
    fun `先纯文本后正则搜索不会被缓存吃掉`() {
        val cache = ReadCache()
        val plain = argsOf("path" to "src", "query" to "foo")
        val regex = argsOf("path" to "src", "query" to "foo", "regex" to true)
        cache.markDelivered("search", plain)
        assertFalse(cache.alreadyDelivered("search", regex))
    }

    @Test
    fun `path 含冒号时写操作仍能精确作废`() {
        val cache = ReadCache()
        cache.markDelivered("read_file", args("path" to "ws/a:b.kt"))
        cache.markDelivered("read_file", args("path" to "ws/a.kt"))
        // 旧实现用 substringAfter(':') 取路径，冒号会把路径切坏 → 作废 0 个
        assertEquals(1, cache.invalidateByWrite("write_file", args("path" to "ws/a:b.kt")))
        assertFalse(cache.alreadyDelivered("read_file", args("path" to "ws/a:b.kt")))
        assertTrue(cache.alreadyDelivered("read_file", args("path" to "ws/a.kt")))
    }

    @Test
    fun `写文件不误伤同前缀的兄弟路径`() {
        val cache = ReadCache()
        cache.markDelivered("read_file", args("path" to "ws/a.kt"))
        cache.markDelivered("read_file", args("path" to "ws/a.kt.bak"))
        assertEquals(1, cache.invalidateByWrite("write_file", args("path" to "ws/a.kt")))
        assertTrue(cache.alreadyDelivered("read_file", args("path" to "ws/a.kt.bak")))
    }

    @Test
    fun `任意写操作都清空 search 缓存`() {
        val cache = ReadCache()
        cache.markDelivered("search", argsOf("path" to "src", "query" to "foo"))
        cache.markDelivered("search", argsOf("query" to "bar"))
        cache.markDelivered("read_file", args("path" to "other.kt"))
        // 2 个 search 键 + 同一文件的 read_file 键，一并作废
        assertEquals(3, cache.invalidateByWrite("write_file", args("path" to "other.kt")))
        assertFalse(cache.alreadyDelivered("search", argsOf("path" to "src", "query" to "foo")))
        assertFalse(cache.alreadyDelivered("search", argsOf("query" to "bar")))
        assertFalse(cache.alreadyDelivered("read_file", args("path" to "other.kt")))
    }

    @Test
    fun `写操作返回受影响路径`() {
        assertEquals("a/b.kt", invalidatedByWrite("write_file", args("path" to "a/b.kt")))
        assertEquals("src", invalidatedByWrite("delete_file", args("path" to "src")))
        assertNull(invalidatedByWrite("read_file", args("path" to "a/b.kt")))
    }

    // ---------- ReadCache ----------

    @Test
    fun `重复读同一路径被识别`() {
        val cache = ReadCache()
        val a = args("path" to "a.kt")
        assertFalse(cache.alreadyDelivered("read_file", a))
        cache.markDelivered("read_file", a)
        assertTrue(cache.alreadyDelivered("read_file", a))
        assertFalse(cache.alreadyDelivered("read_file", args("path" to "b.kt")))
    }

    @Test
    fun `写同一路径后缓存失效`() {
        val cache = ReadCache()
        val path = args("path" to "a.kt")
        cache.markDelivered("read_file", path)
        assertEquals(1, cache.invalidateByWrite("write_file", path))
        assertFalse(cache.alreadyDelivered("read_file", path))
        assertEquals(0, cache.size())
    }

    @Test
    fun `写目录会作废其下所有读`() {
        val cache = ReadCache()
        cache.markDelivered("read_file", args("path" to "src/a.kt"))
        cache.markDelivered("read_file", args("path" to "src/b.kt"))
        cache.markDelivered("read_file", args("path" to "other.kt"))
        val removed = cache.invalidateByWrite("delete_file", args("path" to "src"))
        assertEquals(2, removed)
        assertTrue(cache.alreadyDelivered("read_file", args("path" to "other.kt")))
    }

    @Test
    fun `重复读的占位文本说明了原因`() {
        val notice = repeatedReadNotice("read_file", "a.kt")
        assertTrue(notice.contains("a.kt"))
        assertTrue(notice.contains("未重复下发"))
    }

    // ---------- 代理对边界 ----------

    /** 孤立代理：高位后面必须跟低位，低位前面必须是高位。 */
    private fun hasLoneSurrogate(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= s.length || !Character.isLowSurrogate(s[i + 1])) return true
                i += 2
                continue
            }
            if (Character.isLowSurrogate(c)) return true
            i++
        }
        return false
    }

    @Test
    fun `前缀裁剪不切开代理对`() {
        // 第 100 个 UTF-16 单元正好是 emoji 的低位：直接 take(100) 会留下孤立高位。
        val content = "a".repeat(99) + "\uD83D\uDE00" + "b".repeat(100)
        val clipped = clipToolOutputForModel(
            content,
            isError = false,
            policy = ToolOutputPolicy(maxInlineChars = 100, clipMode = ToolOutputClipMode.PREFIX)
        )
        assertFalse("前缀裁剪切开了代理对", hasLoneSurrogate(clipped))
    }

    @Test
    fun `头尾裁剪不切开代理对`() {
        val content = "a".repeat(99) + "\uD83D\uDE00" + "b".repeat(200) + "\uD83D\uDE01" + "c".repeat(99)
        val clipped = OutputClipping.clip(content, head = 100, tail = 100)
        assertFalse("头尾裁剪切开了代理对", hasLoneSurrogate(clipped))
    }
}
