package com.mobileagent.browser

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 插件授权回传暂存区的契约测试。
 *
 * 这些用例保护的是「跨插件隔离」与「桥回传解析」两条安全关键路径：
 * 一旦 A 插件能读到 B 插件的授权结果，就等于把 token 泄漏给了任意插件。
 */
class AuthBridgeResultsTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @After
    fun tearDown() {
        AuthBridgeResults.clear()
    }

    private fun parse(raw: String): JsonObject = json.parseToJsonElement(raw).jsonObject

    @Test
    fun `pending when no result has been posted`() {
        val out = parse(AuthBridgeResults.take("https://example.test/auth?state=abc", """["Alias"]"""))
        assertEquals("pending", out["status"]!!.jsonPrimitive.content)
        assertEquals("", out["bridge"]!!.jsonPrimitive.content)
        assertEquals(0, out["ageMs"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun `ok result is readable by the declaring plugin`() {
        AuthBridgeResults.put(
            "Alias",
            "state1",
            """{"type":"success","state":"state1","accessToken":"tk","refreshToken":"rt","expiresIn":3600}"""
        )
        val out = parse(AuthBridgeResults.take("https://example.test/auth?state=state1", """["Alias"]"""))
        assertEquals("ok", out["status"]!!.jsonPrimitive.content)
        assertEquals("Alias", out["bridge"]!!.jsonPrimitive.content)
        val payload = out["payload"]!!.jsonObject
        assertEquals("tk", payload["accessToken"]!!.jsonPrimitive.content)
        assertEquals("rt", payload["refreshToken"]!!.jsonPrimitive.content)
        assertEquals("3600", payload["expiresIn"]!!.jsonPrimitive.content)
    }

    @Test
    fun `result is consumed once and not returned twice`() {
        AuthBridgeResults.put("Alias", "s", """{"type":"success","accessToken":"tk"}""")
        val first = parse(AuthBridgeResults.take("https://example.test/a?state=s", """["Alias"]"""))
        assertEquals("ok", first["status"]!!.jsonPrimitive.content)
        val second = parse(AuthBridgeResults.take("https://example.test/a?state=s", """["Alias"]"""))
        assertEquals("pending", second["status"]!!.jsonPrimitive.content)
    }

    /** 安全关键：别的插件即使猜到 state，也不能取走结果。 */
    @Test
    fun `another plugin cannot read a result it did not declare`() {
        AuthBridgeResults.put("AliasA", "shared", """{"type":"success","accessToken":"secret"}""")
        val out = parse(AuthBridgeResults.take("https://example.test/a?state=shared", """["AliasB"]"""))
        assertEquals("pending", out["status"]!!.jsonPrimitive.content)
        assertFalse(out.toString().contains("secret"))
    }

    /** 未声明任何别名时一律 pending，防止空数组被当成通配。 */
    @Test
    fun `empty or malformed alias list yields pending`() {
        AuthBridgeResults.put("Alias", "s", """{"type":"success","accessToken":"tk"}""")
        assertEquals(
            "pending",
            parse(AuthBridgeResults.take("https://example.test/a?state=s", "[]"))["status"]!!.jsonPrimitive.content
        )
        assertEquals(
            "pending",
            parse(AuthBridgeResults.take("https://example.test/a?state=s", "not-json"))["status"]!!.jsonPrimitive.content
        )
        assertEquals(
            "pending",
            parse(AuthBridgeResults.take("https://example.test/a?state=s", ""))["status"]!!.jsonPrimitive.content
        )
    }

    @Test
    fun `failed type maps to failed status`() {
        AuthBridgeResults.put("Alias", "s", """{"type":"failed","msg":"user denied"}""")
        val out = parse(AuthBridgeResults.take("https://example.test/a?state=s", """["Alias"]"""))
        assertEquals("failed", out["status"]!!.jsonPrimitive.content)
        assertEquals("user denied", out["payload"]!!.jsonObject["msg"]!!.jsonPrimitive.content)
    }

    @Test
    fun `authUrl without state yields pending`() {
        AuthBridgeResults.put("Alias", "s", """{"type":"success"}""")
        assertEquals(
            "pending",
            parse(AuthBridgeResults.take("https://example.test/a", """["Alias"]"""))["status"]!!.jsonPrimitive.content
        )
    }

    @Test
    fun `state is read from the query string and url-decoded`() {
        AuthBridgeResults.put("Alias", "a b&c", """{"type":"success","accessToken":"tk"}""")
        val out = parse(AuthBridgeResults.take("https://example.test/a?x=1&state=a%20b%26c", """["Alias"]"""))
        assertEquals("ok", out["status"]!!.jsonPrimitive.content)
    }

    @Test
    fun `non json payload still reports ok and keeps raw string`() {
        AuthBridgeResults.put("Alias", "s", "not-a-json")
        val out = parse(AuthBridgeResults.take("https://example.test/a?state=s", """["Alias"]"""))
        assertEquals("ok", out["status"]!!.jsonPrimitive.content)
        assertTrue(out.toString().contains("not-a-json"))
    }

    @Test
    fun `host mismatch still resolves via wildcard host entry`() {
        AuthBridgeResults.put("Alias", "s", """{"type":"success","accessToken":"tk"}""")
        val out = parse(AuthBridgeResults.take("https://other.test/a?state=s", """["Alias"]"""))
        assertEquals("ok", out["status"]!!.jsonPrimitive.content)
    }

    /**
     * 安全关键：兜底分支（既不是精确 host 也不是通配 key）必须同时校验 host，
     * 否则另一个 host 的插件只要声明同名别名、state 撞上，就能取走别人的结果。
     */
    @Test
    fun `fallback does not resolve across hosts even with same alias and state`() {
        AuthBridgeResults.put(
            "Alias",
            "shared",
            """{"type":"success","host":"other.example.com","state":"shared","accessToken":"secret"}"""
        )
        val out = parse(AuthBridgeResults.take("https://example.test/auth?state=shared", """["Alias"]"""))
        assertEquals("pending", out["status"]!!.jsonPrimitive.content)
        assertEquals("", out["bridge"]!!.jsonPrimitive.content)
        assertFalse(out.toString().contains("secret"))
    }

    /** 页面没回传 host 时写入的是通配条目，任何 host 都能按 state 取走。 */
    @Test
    fun `wildcard host entry is still resolved by state`() {
        AuthBridgeResults.put("Alias", "w1", """{"type":"success","state":"w1","accessToken":"tk"}""")
        val out = parse(AuthBridgeResults.take("https://example.test/auth?state=w1", """["Alias"]"""))
        assertEquals("ok", out["status"]!!.jsonPrimitive.content)
        assertEquals("Alias", out["bridge"]!!.jsonPrimitive.content)
        assertEquals("tk", out["payload"]!!.jsonObject["accessToken"]!!.jsonPrimitive.content)
    }

    @Test
    fun `isValidBridgeName accepts letters underscore and digits after first char`() {
        assertTrue(AuthBridgeResults.isValidBridgeName("Alias"))
        assertTrue(AuthBridgeResults.isValidBridgeName("_a1"))
        assertTrue(AuthBridgeResults.isValidBridgeName("a".repeat(64)))
    }

    @Test
    fun `isValidBridgeName rejects malformed names`() {
        assertFalse(AuthBridgeResults.isValidBridgeName(""))
        assertFalse(AuthBridgeResults.isValidBridgeName("bad name"))
        assertFalse(AuthBridgeResults.isValidBridgeName("bad-name"))
        assertFalse(AuthBridgeResults.isValidBridgeName("1abc"))
        assertFalse(AuthBridgeResults.isValidBridgeName("a".repeat(65)))
    }

    @Test
    fun `bridge source must match the expected host or be its subdomain`() {
        assertTrue(AuthBridgeResults.isBridgeSourceAllowed("workbuddy.ai", "workbuddy.ai"))
        assertTrue(AuthBridgeResults.isBridgeSourceAllowed("workbuddy.ai", "login.workbuddy.ai"))
        // 大小写与空白都要宽容：host 来自 WebView，可能带首尾空白
        assertTrue(AuthBridgeResults.isBridgeSourceAllowed("WorkBuddy.AI", " login.workbuddy.ai "))
        // 后缀伪装必须拒绝
        assertFalse(AuthBridgeResults.isBridgeSourceAllowed("workbuddy.ai", "evilworkbuddy.ai"))
        assertFalse(AuthBridgeResults.isBridgeSourceAllowed("workbuddy.ai", "workbuddy.ai.evil.com"))
        assertFalse(AuthBridgeResults.isBridgeSourceAllowed("workbuddy.ai", "other.example.com"))
        // 缺失任一 host 一律拒绝：宁可丢回传，也不接受来源不明的凭据
        assertFalse(AuthBridgeResults.isBridgeSourceAllowed("workbuddy.ai", null))
        assertFalse(AuthBridgeResults.isBridgeSourceAllowed("workbuddy.ai", ""))
        assertFalse(AuthBridgeResults.isBridgeSourceAllowed(null, "workbuddy.ai"))
        assertFalse(AuthBridgeResults.isBridgeSourceAllowed("", "workbuddy.ai"))
    }

    @Test
    fun `clear wipes every entry`() {
        AuthBridgeResults.put("Alias", "s", """{"type":"success"}""")
        AuthBridgeResults.clear()
        assertEquals(
            "pending",
            parse(AuthBridgeResults.take("https://example.test/a?state=s", """["Alias"]"""))["status"]!!.jsonPrimitive.content
        )
    }

    @Test
    fun `only the oldest entries are evicted beyond capacity`() {
        repeat(12) { i -> AuthBridgeResults.put("Alias", "s$i", """{"type":"success","n":$i}""") }
        // 最近的 8 条仍在
        assertEquals(
            "ok",
            parse(AuthBridgeResults.take("https://example.test/a?state=s11", """["Alias"]"""))["status"]!!.jsonPrimitive.content
        )
        // 最早的已被淘汰
        assertEquals(
            "pending",
            parse(AuthBridgeResults.take("https://example.test/a?state=s0", """["Alias"]"""))["status"]!!.jsonPrimitive.content
        )
    }
}
