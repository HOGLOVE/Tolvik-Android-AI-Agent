package com.mobileagent.agent

import com.mobileagent.agent.tools.ReadUrlTool
import com.mobileagent.agent.tools.RecallHistoryTool
import com.mobileagent.agent.web.WebAccessAdapter
import com.mobileagent.agent.web.WebAccessRegistry
import com.mobileagent.agent.web.WebReadResponse
import com.mobileagent.agent.web.WebUrlSafety
import com.mobileagent.model.AppSettings
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.ToolPermission
import com.mobileagent.model.WebCapabilities
import com.mobileagent.net.WireFunctionCall
import com.mobileagent.net.WireToolCall
import java.net.InetAddress
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val LONG_TOTAL = 12_000
private val LONG_PAGE: String = "网页正文内容。".repeat((LONG_TOTAL / 7) + 1).take(LONG_TOTAL)

/**
 * 1.23.35 任务书 3.3.4 / 四.19–20 / 四.27–29：
 * 走真实 ToolExecutionEngine 链路验证「超长网页 → 结构化摘要 + 完整结果引用 + 分页续读」，
 * 同时确认动态上下文预算生效、全文不丢失。
 */
class WebToolOutputIntegrationV35Test {

    private companion object {
        /** 固定公网地址：公共安全入口会做解析阶段校验，单测不得依赖真实 DNS。 */
        val PUBLIC_ADDRESS: InetAddress = InetAddress.getByName("93.184.216.34")
    }

    private val json = Json { ignoreUnknownKeys = true }

    private class LongPageAdapter : WebAccessAdapter {
        override val id = "fake:long-page"
        override val displayName = "长网页测试"
        override val capabilities = WebCapabilities(
            supportsReadUrl = true,
            supportsPagination = true,
            supportsResultReference = true,
            supportedContentTypes = setOf("text/plain"),
            maxResultSize = LONG_TOTAL
        )

        override suspend fun readUrl(url: String, offset: Int, maxChars: Int): WebReadResponse =
            WebReadResponse(
                requestedUrl = url,
                finalUrl = url,
                title = "长文标题",
                contentType = "text/plain",
                content = WebUrlSafety.slice(LONG_PAGE, offset, maxChars),
                offset = offset,
                totalChars = LONG_PAGE.length,
                provider = displayName
            )
    }

    private fun engine(store: InMemoryChatStore, tool: ReadUrlTool) = ToolExecutionEngine(
        toolRegistry = ToolRegistry { listOf(BuiltinToolSource(listOf(tool))) },
        toolCallDao = store.toolCallDao,
        messageDao = store.messageDao,
        clock = { 1_000L },
        browserSiteAllowed = { false },
        parallelGate = Semaphore(4),
        database = null
    )

    private fun runEngine(
        store: InMemoryChatStore,
        tool: ReadUrlTool,
        window: Int
    ): MutableList<HistoryItem> {
        val settings = AppSettings(
            enabledTools = setOf(tool.name),
            toolPermission = ToolPermission.ALLOW,
            contextWindowTokens = window,
            streamEnabled = true
        )
        val call = WireToolCall(
            id = "call_web",
            function = WireFunctionCall(
                name = tool.name,
                arguments = buildJsonObject {
                    put("url", "https://example.com/long")
                    put("max_chars", 12_000)
                }.toString()
            )
        )
        val history = mutableListOf<HistoryItem>()
        runBlocking {
            engine(store, tool).executeToolCalls(
                settings = settings,
                outcome = RoundOutcome(content = "", toolCalls = listOf(call)),
                assistantMessageId = 1L,
                sessionId = 7L,
                runScope = RunScope(7L),
                wireHistory = history,
                sessionApproved = mutableSetOf(),
                autoDenyConfirmation = false,
                readCache = ReadCache(),
                emit = {}
            )
        }
        return history
    }

    @Test
    fun `超长网页触发摘要与引用且全文落库可续读`() {
        val tool = ReadUrlTool(
            WebAccessRegistry(listOf(LongPageAdapter())),
            hostResolver = { listOf(PUBLIC_ADDRESS) }
        )
        val store = InMemoryChatStore()
        val history = runEngine(store, tool, window = 2_000)
        assertEquals(1, history.size)
        val inline = (history[0].wire.content as JsonPrimitive).content
        assertTrue("必须生成结构化摘要", inline.contains(TOOL_RESULT_META_TAG))
        assertTrue("网页长内容必须被裁剪", inline.length < 12_000)

        val metaIndex = inline.lastIndexOf(TOOL_RESULT_META_TAG)
        val meta = json.decodeFromString(
            ToolResultMeta.serializer(),
            inline.substring(metaIndex + TOOL_RESULT_META_TAG.length).trim()
        )
        assertTrue("必须明确还有更多内容", meta.hasMore)
        assertNotNull("必须给出完整结果引用", meta.fullResultRef)
        assertTrue(meta.extensions["strategy"] == "PAGED" || meta.extensions["strategy"] == "SUMMARY_WITH_REFERENCE")

        // 全文（含来源/不可信标记/正文）必须完整落库，不因预算不足静默丢弃。
        val persisted = store.recordedMessages.single { it.role == ROLE_TOOL }
        assertTrue(persisted.content.contains(ReadUrlTool.UNTRUSTED_NOTICE))
        assertTrue(persisted.content.contains("来源: https://example.com/long"))
        assertTrue(persisted.content.length >= LONG_PAGE.length)
        assertEquals(ToolResultRefs.of(persisted.id), meta.fullResultRef)

        // 凭引用分页读回，拼起来与落库全文一致。
        val recall = RecallHistoryTool(store.messageDao, sessionIdProvider = { 7L })
        val assembled = StringBuilder()
        var offset = 0
        var guard = 0
        while (guard++ < 20) {
            val page = runBlocking {
                recall.invoke(buildJsonObject {
                    put("full_result_ref", meta.fullResultRef!!)
                    put("offset", offset)
                    put("max_chars", 12_000)
                })
            }
            assertFalse(page.isError)
            val pm = json.decodeFromString(
                ToolResultMeta.serializer(),
                page.text.substring(page.text.lastIndexOf(TOOL_RESULT_META_TAG) + TOOL_RESULT_META_TAG.length).trim()
            )
            val range = pm.currentRange!!
            val start = range.substringBefore('–').toInt()
            val end = range.substringAfter('–').toInt()
            assembled.append(persisted.content, start, end)
            if (!pm.hasMore) break
            offset = pm.extensions["next_offset"]!!.toInt()
        }
        assertEquals(persisted.content, assembled.toString())
    }

    @Test
    fun `小网页完整返回不附加摘要块`() {
        val adapter = object : WebAccessAdapter {
            override val id = "fake:short"
            override val displayName = "短网页"
            override val capabilities = WebCapabilities(supportsReadUrl = true)
            override suspend fun readUrl(url: String, offset: Int, maxChars: Int) = WebReadResponse(
                requestedUrl = url,
                finalUrl = url,
                title = "短",
                contentType = "text/plain",
                content = "短正文",
                offset = 0,
                totalChars = 3,
                provider = displayName
            )
        }
        val tool = ReadUrlTool(
            WebAccessRegistry(listOf(adapter)),
            hostResolver = { listOf(PUBLIC_ADDRESS) }
        )
        val store = InMemoryChatStore()
        val history = runEngine(store, tool, window = 128_000)
        val inline = (history[0].wire.content as JsonPrimitive).content
        assertFalse(inline.contains(TOOL_RESULT_META_TAG))
        assertTrue(inline.contains("短正文"))
        assertTrue(inline.contains(ReadUrlTool.UNTRUSTED_NOTICE))
    }
}
