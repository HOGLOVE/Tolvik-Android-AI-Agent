package com.mobileagent.agent.tools

import com.mobileagent.agent.AskUserResponse
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AskUserToolTest {

    @Test
    fun parseAskUserRequestValidatesBounds() {
        val okArgs = buildJsonObject {
            put("question", "要修改哪个文件？")
            put("options", buildJsonArray {
                add(kotlinx.serialization.json.JsonPrimitive("A.kt"))
                add(kotlinx.serialization.json.JsonPrimitive("B.kt"))
            })
        }
        val parsed = parseAskUserRequest(okArgs)
        assertTrue(parsed.isSuccess)
        assertEquals(listOf("A.kt", "B.kt"), parsed.getOrThrow().options)

        val tooFew = buildJsonObject {
            put("question", "只有一个选项")
            put("options", buildJsonArray {
                add(kotlinx.serialization.json.JsonPrimitive("A"))
            })
        }
        assertTrue(parseAskUserRequest(tooFew).isFailure)
    }

    @Test
    fun askUserToolReturnsErrorWithoutHandler() = runBlocking {
        val tool = AskUserTool(fallbackHandler = null)
        val args = buildJsonObject {
            put("question", "请选择")
            put("options", buildJsonArray {
                add(kotlinx.serialization.json.JsonPrimitive("甲"))
                add(kotlinx.serialization.json.JsonPrimitive("乙"))
            })
        }
        val res = tool.invoke(args)
        assertTrue(res.isError)
        assertTrue(res.text.contains("未接入交互式选择卡片"))
    }

    @Test
    fun askUserToolReturnsStructuredSelectionWithHandler() = runBlocking {
        val tool = AskUserTool(
            fallbackHandler = {
                AskUserResponse(selectedOptions = listOf("乙"), freeText = "优先处理")
            }
        )
        val args = buildJsonObject {
            put("question", "请选择")
            put("options", buildJsonArray {
                add(kotlinx.serialization.json.JsonPrimitive("甲"))
                add(kotlinx.serialization.json.JsonPrimitive("乙"))
            })
        }
        val res = tool.invoke(args)
        assertFalse(res.isError)
        assertTrue(res.text.contains("已选：乙"))
        assertTrue(res.text.contains("补充：优先处理"))
    }
}
