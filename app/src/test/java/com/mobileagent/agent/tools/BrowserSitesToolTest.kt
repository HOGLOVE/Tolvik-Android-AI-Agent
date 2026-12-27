package com.mobileagent.agent.tools

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserSitesToolTest {

    private class FakeBackend(initial: List<String> = emptyList()) : BrowserSiteAllowlistBackend {
        val hosts = initial.toMutableList()
        override fun list(): List<String> = hosts.toList()
        override fun revoke(host: String): Boolean = hosts.removeIf { it.equals(host, ignoreCase = true) }
        override fun clear(): Int {
            val n = hosts.size
            hosts.clear()
            return n
        }
    }

    @Test
    fun listRevokeClearAndRejectAllow() = runTest {
        val backend = FakeBackend(listOf("example.com", "docs.test"))
        val tool = BrowserSitesTool(backend)

        val listRes = tool.invoke(buildJsonObject { put("action", "list") })
        assertFalse(listRes.isError)
        assertTrue(listRes.text.contains("example.com"))
        assertTrue(listRes.text.contains("docs.test"))

        val allowRes = tool.invoke(buildJsonObject {
            put("action", "allow")
            put("host", "evil.example")
        })
        assertTrue(allowRes.isError)
        assertEquals(2, backend.hosts.size)

        val revokeRes = tool.invoke(buildJsonObject {
            put("action", "revoke")
            put("host", "example.com")
        })
        assertFalse(revokeRes.isError)
        assertEquals(listOf("docs.test"), backend.hosts)

        val clearRes = tool.invoke(buildJsonObject { put("action", "clear") })
        assertFalse(clearRes.isError)
        assertTrue(backend.hosts.isEmpty())
    }
}
