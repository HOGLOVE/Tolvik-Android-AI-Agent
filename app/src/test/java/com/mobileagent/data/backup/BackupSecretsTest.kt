package com.mobileagent.data.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 备份脱敏：Key 不能以明文落进备份文件，且恢复时不能把占位符写成真实值。
 */
class BackupSecretsTest {

    private val mask = BackupSecrets.MASK

    @Test
    fun `api_key 与 github_token 被抹成占位符`() {
        val out = BackupSecrets.redactPreferences(
            mapOf("api_key" to "s:sk-secret", "github_token" to "s:ghp_xxx", "model" to "s:gpt-4o")
        )
        assertEquals("s:$mask", out["api_key"])
        assertEquals("s:$mask", out["github_token"])
        assertEquals("s:gpt-4o", out["model"])
    }

    @Test
    fun `空密钥保持原样不留占位符`() {
        val out = BackupSecrets.redactPreferences(mapOf("api_key" to "s:"))
        assertEquals("s:", out["api_key"])
    }

    @Test
    fun `provider_configs 只抹 apiKey 字段并保留结构`() {
        val raw = """[{"providerId":"custom:1","apiKey":"sk-1","baseUrl":"https://a","model":"m"}]"""
        val out = BackupSecrets.redactPreferences(mapOf("provider_configs" to raw))["provider_configs"]!!
        assertFalse(out.contains("sk-1"))
        assertTrue(out.contains("custom:1"))
        assertTrue(out.contains("https://a"))
        assertTrue(out.contains("m"))
        assertTrue(out.contains(mask))

        val back = BackupSecrets.unredactPreferences(mapOf("provider_configs" to out))["provider_configs"]!!
        assertFalse(back.contains(mask))
        assertTrue(back.contains("\"apiKey\":\"\""))
        assertTrue(back.contains("custom:1"))
    }

    @Test
    fun `api_key_pools 只抹每条 secret 并在恢复时清空`() {
        val raw = """s:[{"providerId":"openai","strategy":"ROUND_ROBIN","entries":[{"id":"a","label":"主 Key","secret":"enc:secret-a","enabled":true},{"id":"b","label":"备用","secret":"enc:secret-b"}]}]"""
        val redacted = BackupSecrets.redactPreferences(mapOf("api_key_pools" to raw))["api_key_pools"]!!
        assertFalse(redacted.contains("secret-a"))
        assertFalse(redacted.contains("secret-b"))
        assertTrue(redacted.contains("ROUND_ROBIN"))
        assertTrue(redacted.contains("主 Key"))
        assertTrue(redacted.contains(mask))

        val restored = BackupSecrets.unredactPreferences(mapOf("api_key_pools" to redacted))["api_key_pools"]!!
        assertFalse(restored.contains(mask))
        assertTrue(restored.contains("\"secret\":\"\""))
    }

    @Test
    fun `provider_configs 带 s 前缀的真实形态也被脱敏并可恢复`() {
        // 真实备份里字符串偏好都带 `s:` 前缀（PrefCodec.encodePrefValue）。
        // 1.23.13 之前这里解析必败再 fail-open，脱敏对真实数据从未生效，而旧用例只覆盖了不带前缀的形态。
        val raw = """s:[{"providerId":"custom:1","apiKey":"enc:cipher-1","baseUrl":"https://a","model":"m"}]"""
        val out = BackupSecrets.redactPreferences(mapOf("provider_configs" to raw))["provider_configs"]!!
        assertTrue(out.startsWith("s:"))
        assertFalse(out.contains("cipher-1"))
        assertTrue(out.contains(mask))
        assertTrue(out.contains("custom:1"))
        assertTrue(out.contains("https://a"))

        val back = BackupSecrets.unredactPreferences(mapOf("provider_configs" to out))["provider_configs"]!!
        assertTrue(back.startsWith("s:"))
        assertFalse(back.contains(mask))
        assertTrue(back.contains("\"apiKey\":\"\""))
        assertTrue(back.contains("custom:1"))
    }

    @Test
    fun `含密钥的偏好解析失败时不进备份而不是原样返回`() {
        val out = BackupSecrets.redactPreferences(
            mapOf(
                "provider_configs" to "not json",
                "api_key_pools" to "s:{broken",
                "model" to "s:gpt-4o"
            )
        )
        // fail-closed：坏数据整键省略，既不抛，也不把可能含密钥的原文写进备份
        assertFalse(out.containsKey("provider_configs"))
        assertFalse(out.containsKey("api_key_pools"))
        // 无关键不受影响
        assertEquals("s:gpt-4o", out["model"])
    }

    @Test
    fun `含密钥的偏好不是数组时也不进备份`() {
        val out = BackupSecrets.redactPreferences(
            mapOf("provider_configs" to """s:{"apiKey":"enc:x"}""")
        )
        assertFalse(out.containsKey("provider_configs"))
    }

    @Test
    fun `空的 provider_configs 没有密钥可抹原样保留`() {
        val out = BackupSecrets.redactPreferences(mapOf("provider_configs" to "s:"))
        assertEquals("s:", out["provider_configs"])
    }

    @Test
    fun `扩展快照解析失败时丢键且不影响其他键`() {
        val out = BackupSecrets.redactExtensions(
            mapOf("mcp_servers" to "{oops", "plugins" to "[]", "skills" to "[]")
        )
        assertFalse(out.containsKey("mcp_servers"))
        assertEquals("[]", out["plugins"])
        assertEquals("[]", out["skills"])
    }

    @Test
    fun `扩展快照抹掉 mcp 与插件鉴权头`() {
        val mcp = """[{"id":"m1","name":"MCP","url":"https://x","headers":"Authorization: Bearer abc"}]"""
        val plugins = """[{"manifest":{"id":"p1","name":"P"},"dir":"/d","headers":"Token: t"}]"""
        val out = BackupSecrets.redactExtensions(mapOf("mcp_servers" to mcp, "plugins" to plugins, "skills" to "[]"))
        assertFalse(out["mcp_servers"]!!.contains("Bearer abc"))
        assertFalse(out["plugins"]!!.contains("Token: t"))
        assertEquals("[]", out["skills"])

        val back = BackupSecrets.unredactExtensions(out)
        assertFalse(back["mcp_servers"]!!.contains(mask))
        assertTrue(back["mcp_servers"]!!.contains("m1"))
    }

    @Test
    fun `恢复时占位符落成空值而不是字面量`() {
        val out = BackupSecrets.unredactPreferences(mapOf("api_key" to "s:$mask", "model" to "s:gpt-4o"))
        assertEquals("s:", out["api_key"])
        assertEquals("s:gpt-4o", out["model"])
    }

    @Test
    fun `未脱敏的真实密钥恢复时原样保留`() {
        // 老备份（脱敏之前导出的）里就是明文，不能被误清空
        val out = BackupSecrets.unredactPreferences(mapOf("api_key" to "s:sk-old"))
        assertEquals("s:sk-old", out["api_key"])
    }

    @Test
    fun `导出后的 payload 不含任何明文密钥`() {
        val payload = BackupPayload(
            preferences = BackupSecrets.redactPreferences(
                mapOf("api_key" to "s:sk-plain", "github_token" to "s:ghp_plain")
            )
        )
        val encoded = BackupCodec.encode(payload)
        assertFalse(encoded.contains("sk-plain"))
        assertFalse(encoded.contains("ghp_plain"))
    }
}
