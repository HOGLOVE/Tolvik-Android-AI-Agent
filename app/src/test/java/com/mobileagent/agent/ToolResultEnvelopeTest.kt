package com.mobileagent.agent

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.23.33 通用工具输出信封（任务书 3.1/3.5/3.6）。
 * 覆盖测试清单：1 小型完整返回、2 大型自动策略、3 超长结构化摘要、4 摘要含引用、
 * 15 旧工具无元数据默认、16 工具异常可识别错误、17 预算不足自动调整、18 摘要不伪装完整。
 */
class ToolResultEnvelopeTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun metaOf(text: String): ToolResultMeta {
        val idx = text.lastIndexOf(TOOL_RESULT_META_TAG)
        assertTrue("缺少结构化摘要块", idx >= 0)
        return json.decodeFromString(ToolResultMeta.serializer(), text.substring(idx + TOOL_RESULT_META_TAG.length).trim())
    }

    /** 1. 小型工具结果完整返回，字节级不变、不附元数据。 */
    @Test
    fun `small result is returned in full byte-identical without meta`() {
        val text = "命令执行成功\nexit=0\n共 3 条记录"
        val out = renderToolResultEnvelope(text, isError = false, fullResultRef = "msg#1", windowTokens = 16_000)
        assertEquals(ToolOutputStrategy.FULL, out.strategy)
        assertEquals(text, out.text)
        assertNull(out.meta)
    }

    /** 2. 大型工具结果自动选择分页交付，而不是简单腰斩。 */
    @Test
    fun `large result auto selects paged delivery with reference`() {
        val text = "line\n".repeat(5_000)
        val out = renderToolResultEnvelope(text, isError = false, fullResultRef = "msg#9", windowTokens = 16_000)
        // 1.23.86：宿主落库后任何结果都能按 full_result_ref 续读（rereadableByRef 默认 true），
        // 因此 AUTO + 有引用 + 额度够一页 → PAGED，而不是只能给 head+tail 摘要。
        assertEquals(ToolOutputStrategy.PAGED, out.strategy)
        assertTrue(out.text.length < text.length)
        assertNotNull(out.meta)
    }

    /** 2b. 声明分页能力的工具自动走 PAGED。 */
    @Test
    fun `paging capable metadata selects PAGED`() {
        val out = renderToolResultEnvelope(
            "x".repeat(30_000), isError = false,
            metadata = ToolOutputMetadata(supportsOffset = true, supportsPaging = true),
            fullResultRef = "msg#3", windowTokens = 16_000
        )
        assertEquals(ToolOutputStrategy.PAGED, out.strategy)
        assertEquals("recall_history", out.meta!!.extensions["resume_tool"])
        assertNotNull(out.meta!!.extensions["resume_offset"])
    }

    /** 3. 超长结果生成结构化摘要，3.5 节字段齐全且计数精确。 */
    @Test
    fun `oversized result produces structured summary with all required fields`() {
        val text = "abcdefghij".repeat(4_000) // 40000 字符
        val out = renderToolResultEnvelope(text, isError = false, fullResultRef = "msg#7", windowTokens = 16_000)
        val meta = metaOf(out.text)
        assertEquals("text", meta.resultType)
        assertEquals(40_000, meta.totalCount)
        assertNotNull(meta.returnedCount)
        assertNotNull(meta.omittedCount)
        assertNotNull(meta.currentRange)
        assertNotNull(meta.fullResultRef)
        assertNotNull(meta.overview)
        assertEquals(meta.totalCount, meta.returnedCount!! + meta.omittedCount!!)
        // 16K 窗口下内联额度 = 16000 × 2.5 / 8 = 5000（1.23.111 系数校准），HEAD_TAIL 默认策略：保留 2000 头 + 3000 尾
        assertEquals(5_000, meta.returnedCount)
        assertEquals(35_000, meta.omittedCount)
    }

    /** 4. 摘要包含完整结果引用，且续读参数可用。 */
    @Test
    fun `summary carries stable full result reference and resume params`() {
        val out = renderToolResultEnvelope("y".repeat(20_000), isError = false, fullResultRef = "msg#42", windowTokens = 16_000)
        val meta = metaOf(out.text)
        assertEquals("msg#42", meta.fullResultRef)
        assertEquals("recall_history", meta.extensions["resume_tool"])
        assertEquals("2000", meta.extensions["resume_offset"]) // HEAD_TAIL 从被省略的中间段起点续读
    }

    /** 15. 旧工具没有元数据时走安全默认策略，行为与旧版一致。 */
    @Test
    fun `legacy tool without metadata falls back to safe defaults`() {
        val policy = ToolOutputPolicy.DEFAULT
        val metadata = ToolOutputMetadata.DEFAULT
        val small = renderToolResultEnvelope("短结果", false, policy, metadata, "msg#1", 16_000)
        assertEquals("短结果", small.text)
        val large = renderToolResultEnvelope("z".repeat(10_000), false, policy, metadata, "msg#1", 16_000)
        assertTrue(large.text.contains("已省略"))
        // 1.23.86：无任何声明的旧工具也留了恢复通道——宿主落库后可按 full_result_ref 续读
        // （rereadableByRef 默认 true），所以是 PAGED，而不是只能看 head+tail 摘要。
        assertEquals(ToolOutputStrategy.PAGED, large.strategy)
        assertEquals("recall_history", large.meta!!.extensions["resume_tool"])
        assertTrue(large.meta!!.hasMore)
    }

    /** 16. 工具执行异常时返回可识别错误：meta.errors 非空、错误行保留。 */
    @Test
    fun `error result keeps error lines and exposes identifiable errors`() {
        val text = "exit=1\n" + "noise\n".repeat(3_000) + "error: 编译失败 Foo.kt:12\n" + "tail\n".repeat(2_000)
        val out = renderToolResultEnvelope(text, isError = true, fullResultRef = "msg#5", windowTokens = 16_000)
        val meta = metaOf(out.text)
        assertTrue(meta.errors.isNotEmpty())
        assertTrue(out.text.contains("error: 编译失败"))
        assertTrue(meta.hasMore)
    }

    /** 17. 上下文预算不足时自动降级为仅摘要 + 引用，不静默丢弃。 */
    @Test
    fun `tiny context budget downgrades to summary instead of silent drop`() {
        val text = "data\n".repeat(10_000)
        val out = renderToolResultEnvelope(text, isError = false, fullResultRef = "msg#8", windowTokens = 1_000)
        assertEquals(ToolOutputStrategy.SUMMARY, out.strategy)
        val meta = metaOf(out.text)
        assertEquals("msg#8", meta.fullResultRef)
        assertTrue(meta.hasMore)
        assertEquals(0, meta.returnedCount)
        assertEquals(text.length, meta.omittedCount)
    }

    /** 17b. 出错结果即使预算极小也不降级为仅摘要——错因必须可见。 */
    @Test
    fun `error result never downgrades to summary-only under tiny budget`() {
        val out = renderToolResultEnvelope("exit=1\nerror: boom\n" + "x".repeat(30_000), isError = true, fullResultRef = "msg#6", windowTokens = 1_000)
        assertTrue(out.strategy != ToolOutputStrategy.SUMMARY)
        assertTrue(out.text.contains("error: boom"))
    }

    /** 18. 摘要不会被误认为完整结果：has_more 与 omitted_count 明确标示。 */
    @Test
    fun `summary never pretends to be complete`() {
        val out = renderToolResultEnvelope("q".repeat(50_000), isError = false, fullResultRef = "msg#2", windowTokens = 16_000)
        val meta = metaOf(out.text)
        assertTrue(meta.hasMore)
        assertTrue(meta.omittedCount!! > 0)
        assertTrue(meta.returnedCount!! < meta.totalCount!!)
    }

    /** 显式 FULL 超预算时降级并告警；无引用时兜底 TRUNCATE 并告警。 */
    @Test
    fun `explicit FULL downgrades with warning and missing ref falls back to TRUNCATE`() {
        val full = renderToolResultEnvelope(
            "w".repeat(30_000), false,
            policy = ToolOutputPolicy(strategy = ToolOutputStrategy.FULL),
            fullResultRef = "msg#1", windowTokens = 16_000
        )
        assertTrue(full.strategy != ToolOutputStrategy.FULL)
        assertTrue(metaOf(full.text).warnings.any { it.contains("降级") })

        val noRef = renderToolResultEnvelope("w".repeat(30_000), false, fullResultRef = null, windowTokens = 16_000)
        assertEquals(ToolOutputStrategy.TRUNCATE, noRef.strategy)
        assertTrue(metaOf(noRef.text).warnings.any { it.contains("引用不可用") })
        assertNull(metaOf(noRef.text).fullResultRef)
    }

    /** PREFIX 模式：保留连续前缀，续读偏移 = 已保留长度。 */
    @Test
    fun `prefix mode keeps contiguous prefix and resume offset equals retained`() {
        val policy = ToolOutputPolicy(maxInlineChars = 3_000, clipMode = ToolOutputClipMode.PREFIX)
        val text = "p".repeat(20_000)
        val out = renderToolResultEnvelope(text, false, policy, fullResultRef = "msg#4", windowTokens = 16_000)
        val meta = metaOf(out.text)
        assertEquals(3_000, meta.returnedCount)
        assertEquals("0–3000", meta.currentRange)
        assertEquals("3000", meta.extensions["resume_offset"])
        assertTrue(out.text.startsWith("p".repeat(3_000)))
    }

    /** 前缀缓存确定性：同输入两次渲染字节级一致。 */
    @Test
    fun `rendering is deterministic for identical inputs`() {
        val args = arrayOf("k".repeat(12_345), "exit=2\nerror: x\n" + "n".repeat(9_000))
        for (text in args) {
            val a = renderToolResultEnvelope(text, isError = text.startsWith("exit=2"), fullResultRef = "msg#11", windowTokens = 8_000)
            val b = renderToolResultEnvelope(text, isError = text.startsWith("exit=2"), fullResultRef = "msg#11", windowTokens = 8_000)
            assertEquals(a.text, b.text)
        }
    }

    /** 统计变体与原裁剪函数字节级一致（旧断言不回退的护栏）。 */
    @Test
    fun `detailed clip text is byte-identical to legacy clip`() {
        val cases = listOf(
            "short" to false,
            "a".repeat(9_000) to false,
            "exit=1\nerror: boom\n" + "m".repeat(30_000) to true,
            ("line\n".repeat(6_000)) to false
        )
        for ((text, err) in cases) {
            for (mode in ToolOutputClipMode.entries) {
                val policy = ToolOutputPolicy(clipMode = mode)
                assertEquals(
                    clipToolOutputForModel(text, err, policy),
                    clipToolOutputForModelDetailed(text, err, policy).text
                )
            }
        }
    }

    /** 3.6 预算口径：未知窗口保守回落；小窗口收紧；永不超过工具自声明上限。 */
    @Test
    fun `inline budget respects window and never exceeds policy cap`() {
        val policy = ToolOutputPolicy.DEFAULT
        // 默认内联上限 24_000；窗口未知时回落到它，16K 窗口按 1/8 份额（2.5 字符/token）收紧到 5000
        assertEquals(24_000, ToolOutputPolicy.DEFAULT_DELIVERY_INLINE_CHARS)
        assertEquals(24_000, ToolInlineBudget.inlineCapChars(policy, false, 0))
        assertEquals(5_000, ToolInlineBudget.inlineCapChars(policy, false, 16_000))
        // 1K token 窗口的 1/8 份额（312 字符）低于地板 → 只收到 MIN_INLINE_CHARS，envelope 据此降级为 SUMMARY
        assertEquals(ToolInlineBudget.MIN_INLINE_CHARS, ToolInlineBudget.inlineCapChars(policy, false, 1_000))
        assertTrue(ToolInlineBudget.inlineCapChars(policy, false, 1_000) >= ToolInlineBudget.MIN_INLINE_CHARS)
        val tiny = ToolOutputPolicy(maxInlineChars = 100)
        assertEquals(100, ToolInlineBudget.inlineCapChars(tiny, false, 1_000_000))
        // 出错地板高于普通地板
        assertTrue(ToolInlineBudget.inlineCapChars(policy, true, 1_000) >= ToolInlineBudget.MIN_ERROR_INLINE_CHARS)
    }

    /** 引用解析：稳定 msg#id；非法格式一律拒绝。 */
    @Test
    fun `ref parsing accepts stable ids and rejects malformed input`() {
        assertEquals(42L, ToolResultRefs.parse("msg#42"))
        assertEquals(42L, ToolResultRefs.of(42L).let { ToolResultRefs.parse(it) })
        for (bad in listOf("", "msg#", "msg#0", "msg#-1", "msg#abc", "42", "msg#1.5", "../etc/passwd", "msg#1 extra")) {
            assertNull("应拒绝：$bad", ToolResultRefs.parse(bad))
        }
    }

    /** 游标：编解码往返、绑定校验、非法输入拒绝。 */
    @Test
    fun `cursor roundtrip binds to message and rejects tampering`() {
        // 1.23.33 二次完善（Batch 2）：游标绑定 消息 id + 会话 id + 全文 SHA-256 内容版本。
        val fp = ToolResultCursor.contentHash("abcdef")
        val cursor = ToolResultCursor.encode(7L, 6_000, sessionId = 3L, contentHash = fp)
        assertEquals(6_000, ToolResultCursor.decode(cursor, 7L, 3L, fp))
        assertNull("跨消息串用必须拒绝", ToolResultCursor.decode(cursor, 8L, 3L, fp))
        assertNull("跨会话串用必须拒绝", ToolResultCursor.decode(cursor, 7L, 4L, fp))
        assertNull(
            "同长度内容替换（abcdef→uvwxyz）后旧游标必须失效",
            ToolResultCursor.decode(cursor, 7L, 3L, ToolResultCursor.contentHash("uvwxyz"))
        )
        assertNull(
            "不同长度内容替换同样失效",
            ToolResultCursor.decode(cursor, 7L, 3L, ToolResultCursor.contentHash("abcdefg"))
        )
        assertEquals("内容未变时哈希稳定", fp, ToolResultCursor.contentHash("abcdef"))
        for (bad in listOf(
            "", "not-base64!!", "dHJjMXw3fA", "####",
            ToolResultCursor.encode(999L, 1, 3L, fp),
            // 旧版 trc1/trc2 游标（指纹强度不足）不得被接受
            java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("trc1|7|6000".toByteArray()),
            java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("trc2|7|3|9000:9000|6000".toByteArray())
        )) {
            assertNull("应拒绝：$bad", ToolResultCursor.decode(bad, 7L, 3L, fp))
        }
        // 负偏移编码直接拒绝
        var threw = false
        try { ToolResultCursor.encode(7L, -1, 3L, fp) } catch (e: IllegalArgumentException) { threw = true }
        assertTrue(threw)
        // 非法会话 id / 非法哈希同样在编码期拒绝
        for (bad in listOf({ ToolResultCursor.encode(7L, 0, 0L, fp) }, { ToolResultCursor.encode(7L, 0, 3L, "abc") })) {
            var rejected = false
            try { bad() } catch (e: IllegalArgumentException) { rejected = true }
            assertTrue(rejected)
        }
    }
}
