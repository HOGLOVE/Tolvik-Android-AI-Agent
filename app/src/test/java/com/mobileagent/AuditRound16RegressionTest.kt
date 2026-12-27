package com.mobileagent

import com.mobileagent.agent.ContextCompressor
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_USER
import com.mobileagent.net.AnthropicMessageMapper
import com.mobileagent.net.AnthropicStreamAccumulator
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.WireFunctionCall
import com.mobileagent.net.WireMessage
import com.mobileagent.net.WireToolCall
import com.mobileagent.util.redact
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AuditRound16RegressionTest {

    @Test
    fun anthropicMessageMapperNormalizesBlankToolArgumentsToEmptyObject() {
        val wire = WireMessage(
            role = "assistant",
            content = null,
            toolCalls = listOf(
                WireToolCall(
                    id = "call_1",
                    function = WireFunctionCall(name = "list_files", arguments = "   ")
                )
            )
        )
        val body = AnthropicMessageMapper.requestBody(
            request = ChatRequest(
                model = "claude-sonnet-4-5",
                messages = listOf(wire),
                maxTokens = 256
            ),
            stream = false
        )
        val content = body["messages"]!!.jsonArray.first().jsonObject["content"]!!.jsonArray
        val toolUse = content.first().jsonObject
        assertEquals(JsonObject(emptyMap()), toolUse["input"]!!.jsonObject)
    }

    @Test
    fun anthropicStreamAccumulatorRejectsOversizedToolInput() {
        val acc = AnthropicStreamAccumulator(Json { ignoreUnknownKeys = true })
        acc.accept(
            "content_block_start",
            buildJsonObject {
                put("type", "content_block_start")
                put("index", 0)
                put("content_block", buildJsonObject {
                    put("type", "tool_use")
                    put("id", "toolu_1")
                    put("name", "write_file")
                })
            }.toString()
        )
        val bigChunk = "a".repeat(600 * 1024)
        var threw = false
        try {
            repeat(5) {
                acc.accept(
                    "content_block_delta",
                    buildJsonObject {
                        put("type", "content_block_delta")
                        put("index", 0)
                        put("delta", buildJsonObject {
                            put("type", "input_json_delta")
                            put("partial_json", bigChunk)
                        })
                    }.toString()
                )
            }
        } catch (_: IOException) {
            threw = true
        }
        assertTrue("Expected IOException when cumulative tool input exceeds cap", threw)
    }

    @Test
    fun contextCompressorBuildPromptDoesNotSplitSurrogatePairs() {
        val emoji = "\uD83D\uDE00"
        val longText = "a" + emoji.repeat(500)
        val msg = MessageEntity(
            id = 1L,
            sessionId = 1L,
            role = ROLE_USER,
            content = longText,
            toolCallsJson = null,
            toolCallId = null,
            name = null,
            model = null,
            status = "done",
            createdAt = 1L
        )
        val prompt = ContextCompressor.buildPrompt(previousSummary = "", newMessages = listOf(msg))
        for (i in prompt.indices) {
            val c = prompt[i]
            if (Character.isHighSurrogate(c)) {
                assertTrue(
                    "Found lone high surrogate at index $i",
                    i + 1 < prompt.length && Character.isLowSurrogate(prompt[i + 1])
                )
            }
        }
    }

    @Test
    fun appLogRedactMasksGitHubFineGrainedPat() {
        val token = "github_pat_11ABCDEFG0123456789_xyz9876543210"
        val masked = redact("Auth failed for token $token in request")
        assertFalse("Fine-grained GitHub PAT should be masked", masked.contains(token))
        assertTrue(masked.contains("gh***"))
    }
}
