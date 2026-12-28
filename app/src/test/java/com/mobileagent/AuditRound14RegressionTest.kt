package com.mobileagent

import com.mobileagent.agent.HistoryItem
import com.mobileagent.agent.InMemoryChatStore
import com.mobileagent.agent.SPILL_HEAD_CHARS
import com.mobileagent.agent.SPILL_TAIL_CHARS
import com.mobileagent.agent.repairToolPairing
import com.mobileagent.agent.spilledToolContent
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.ToolCallEntity
import com.mobileagent.net.WireFunctionCall
import com.mobileagent.net.WireMessage
import com.mobileagent.net.WireToolCall
import com.mobileagent.net.resolveVideoPollPath
import com.mobileagent.ui.common.MarkdownBlockCache
import com.mobileagent.ui.common.parseBlocks
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

/**
 * 第 11 轮深度审计回归测试（覆盖视频轮询路径校验、代理对安全压缩、
 * 重复 toolCallId 去重、字符偏移版 MarkdownBlockCache、以及 InMemoryChatStore 并发安全）。
 */
class AuditRound14RegressionTest {

    @Test
    fun videoPollPathRejectsTraversalAndDelimiters() {
        assertEquals("/v1/videos/vid_123-abc", resolveVideoPollPath("/v1/videos", "", "vid_123-abc"))
        assertEquals("/v1/tasks/vid_123/status", resolveVideoPollPath("/v1/videos", "/v1/tasks/{id}/status", "vid_123"))
        assertEquals("/api/v1/tasks/vid_123", resolveVideoPollPath("/api/v1/services/aigc/video-generation/video-synthesis", "/api/v1/tasks/{task_id}", "vid_123"))
        assertEquals("/api/v1/tasks/vid_123", resolveVideoPollPath("/api/v1/services/aigc/video-generation/video-synthesis", "/api/v1/tasks/{taskId}", "vid_123"))

        listOf("", " ", ".", "..", "../admin", "a/b", "a\\b", "id?x=1", "id#frag", "id\nnext").forEach { bad ->
            try {
                resolveVideoPollPath("/v1/videos", "", bad)
                fail("应拒绝非法 taskId: $bad")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun spilledToolContentPreservesSurrogatePairsAtBoundaries() {
        val emoji = "\uD83D\uDE80" // 2 UTF-16 code units
        val headPart = "a".repeat(SPILL_HEAD_CHARS - 1) + emoji
        val middle = "m".repeat(500)
        val tailPart = emoji + "z".repeat(SPILL_TAIL_CHARS - 1)
        val spilled = spilledToolContent(headPart + middle + tailPart)
        assertNotNull(spilled)
        val s = spilled!!
        for (i in s.indices) {
            if (Character.isHighSurrogate(s[i])) {
                assertTrue("高代理后缺少低代理", i + 1 < s.length && Character.isLowSurrogate(s[i + 1]))
            }
            if (Character.isLowSurrogate(s[i])) {
                assertTrue("低代理前缺少高代理", i > 0 && Character.isHighSurrogate(s[i - 1]))
            }
        }
    }

    @Test
    fun repairToolPairingDeduplicatesRepeatedToolCallIds() {
        val assistant = HistoryItem(
            wire = WireMessage(
                role = ROLE_ASSISTANT,
                content = null,
                toolCalls = listOf(WireToolCall(id = "c1", function = WireFunctionCall("read_file", "{}")))
            )
        )
        val tool1 = HistoryItem(WireMessage(role = ROLE_TOOL, content = JsonPrimitive("first"), toolCallId = "c1"))
        val toolDup = HistoryItem(WireMessage(role = ROLE_TOOL, content = JsonPrimitive("dup"), toolCallId = "c1"))

        val repaired = repairToolPairing(listOf(assistant, tool1, toolDup))
        assertEquals(2, repaired.size)
        assertEquals("first", (repaired[1].wire.content as JsonPrimitive).content)
    }

    @Test
    fun markdownBlockCacheMatchesFullParseAcrossStreamingAppends() {
        val cache = MarkdownBlockCache()
        val fullDoc = "# 标题\r\n\r\n第一段文字。\n\n```kotlin\nval x = 1\n\nval y = 2\n```\n\n第二段结束。"
        for (i in 1..fullDoc.length step 7) {
            val prefix = fullDoc.substring(0, i)
            assertEquals(parseBlocks(prefix), cache.blocks(prefix))
        }
        assertEquals(parseBlocks(fullDoc), cache.blocks(fullDoc))
    }

    @Test
    fun inMemoryChatStoreSupportsConcurrentWritesAndSnapshots() {
        val store = InMemoryChatStore()
        val error = AtomicReference<Throwable?>(null)
        val latch = CountDownLatch(2)

        val writer = Thread {
            try {
                runBlocking {
                    repeat(200) { i ->
                        store.toolCallDao.insert(
                            ToolCallEntity(
                                messageId = 1L,
                                name = "t$i",
                                argsJson = "{}",
                                resultText = "ok",
                                ok = true,
                                elapsedMs = 1L,
                                createdAt = i.toLong()
                            )
                        )
                    }
                }
            } catch (t: Throwable) {
                error.compareAndSet(null, t)
            } finally {
                latch.countDown()
            }
        }

        val reader = Thread {
            try {
                repeat(200) {
                    val snap = store.recordedToolCallsNow()
                    assertTrue(snap.size <= 200)
                }
            } catch (t: Throwable) {
                error.compareAndSet(null, t)
            } finally {
                latch.countDown()
            }
        }

        writer.start()
        reader.start()
        latch.await()
        assertFalse("并发读写不应抛异常: ${error.get()}", error.get() != null)
        assertEquals(200, store.recordedToolCallsNow().size)
    }
}
