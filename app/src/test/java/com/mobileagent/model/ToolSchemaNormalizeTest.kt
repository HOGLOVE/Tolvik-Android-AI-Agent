package com.mobileagent.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 回归：插件未声明参数时，schema 必须是合法的 `type: "object"`，
 * 否则 OpenAI 兼容接口会整条请求 400（`got 'type: null'`）。
 */
class ToolSchemaNormalizeTest {

    @Test
    fun nullBecomesEmptyObjectSchema() {
        val out = normalizeToolSchema(null)
        assertEquals("object", out["type"]?.jsonPrimitive?.content)
        assertTrue(out["properties"] is JsonObject)
        assertEquals(0, (out["properties"] as JsonObject).size)
    }

    @Test
    fun emptyObjectBecomesTypedObject() {
        val out = normalizeToolSchema(Json.parseToJsonElement("{}") as JsonObject)
        assertEquals("object", out["type"]?.jsonPrimitive?.content)
        assertTrue(out["properties"] is JsonObject)
    }

    @Test
    fun nullTypeIsForcedToObject() {
        val out = normalizeToolSchema(Json.parseToJsonElement("{\"type\":null}") as JsonObject)
        assertEquals("object", out["type"]?.jsonPrimitive?.content)
    }

    @Test
    fun propertiesAndRequiredAreKept() {
        val raw = Json.parseToJsonElement(
            """{"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}"""
        ) as JsonObject
        val out = normalizeToolSchema(raw)
        assertEquals("object", out["type"]?.jsonPrimitive?.content)
        assertEquals(1, (out["properties"] as JsonObject).size)
        assertEquals(1, (out["required"] as kotlinx.serialization.json.JsonArray).size)
    }

    @Test
    fun nonObjectTypeIsForcedToObject() {
        val raw = Json.parseToJsonElement("""{"type":"string"}""") as JsonObject
        val out = normalizeToolSchema(raw)
        assertEquals("object", out["type"]?.jsonPrimitive?.content)
        assertTrue(out["properties"] is JsonObject)
    }

    @Test
    fun unknownFieldsArePreserved() {
        val raw = Json.parseToJsonElement("""{"description":"x","additionalProperties":false}""") as JsonObject
        val out = normalizeToolSchema(raw)
        assertEquals("object", out["type"]?.jsonPrimitive?.content)
        assertEquals("x", out["description"]?.jsonPrimitive?.content)
        assertEquals("false", out["additionalProperties"]?.jsonPrimitive?.content)
    }
}
