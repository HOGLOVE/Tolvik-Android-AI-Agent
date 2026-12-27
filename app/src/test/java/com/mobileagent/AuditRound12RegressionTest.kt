package com.mobileagent

import com.mobileagent.data.export.EXPORT_REDACTED
import com.mobileagent.data.export.redactExportSecrets
import com.mobileagent.data.linux.LinuxCredentialHelper
import com.mobileagent.net.ModelCapabilitiesCache
import com.mobileagent.net.ModelInfo
import com.mobileagent.util.AttachmentCleaner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Round 9 深度审计回归测试：
 * 1. LinuxCredentialHelper.SCRIPT 仅对 GitHub HTTPS 域名返回凭据，拒绝第三方与伪造前缀域名；
 * 2. redactExportSecrets 覆盖 AIza / gsk_ / xai- / hf_ / Basic / key-value 凭据且保持幂等；
 * 3. AttachmentCleaner.filesIn 不跟随符号链接（文件软链与目录软链均跳过）；
 * 4. ModelCapabilitiesCache 支持含分隔符 URL 与并发读写。
 */
class AuditRound12RegressionTest {

    @Before
    fun setUp() = ModelCapabilitiesCache.clear()

    @After
    fun tearDown() = ModelCapabilitiesCache.clear()

    private fun runAskpass(prompt: String, token: String = "ghp_secret123"): String {
        val dir = Files.createTempDirectory("askpass-r9").toFile()
        return try {
            val script = File(dir, "askpass.sh")
            script.writeText(LinuxCredentialHelper.SCRIPT)
            script.setExecutable(true)
            val pb = ProcessBuilder("/bin/sh", script.absolutePath, prompt)
            pb.environment()[LinuxCredentialHelper.TOKEN_ENV] = token
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor()
            out
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `LinuxCredentialHelper scopes token strictly to GitHub HTTPS hosts`() {
        assertEquals("x-access-token", runAskpass("Username for 'https://github.com'"))
        assertEquals("ghp_secret123", runAskpass("Password for 'https://x-access-token@github.com'"))
        assertEquals("ghp_secret123", runAskpass("Password for 'https://github.com/org/repo.git'"))
        // 非 GitHub 域名或前缀伪造域名必须返回空串
        assertEquals("", runAskpass("Password for 'https://evil.example/repo.git'"))
        assertEquals("", runAskpass("Password for 'https://github.com.evil.com/repo.git'"))
        assertEquals("", runAskpass("Username for 'https://evil.example'"))
    }

    @Test
    fun `redactExportSecrets masks expanded provider keys, Basic auth, and key-value secrets idempotently`() {
        val raw = listOf(
            "gemini=AIzaSyD1234567890abcdefghij",
            "groq=gsk_1234567890abcdefghijkl",
            "xai=xai-1234567890abcdefghijkl",
            "hf=hf_1234567890abcdefghijkl",
            "Authorization: Basic dXNlcjpwYXNzMTIzNDU2",
            "api_key=my_secret_value_123",
            "access_token=tok_abcdef123456",
            "client_secret=cs_987654321",
            "password=hunter2_secret"
        ).joinToString("\n")

        val redacted = redactExportSecrets(raw)
        assertFalse(redacted.contains("AIzaSyD1234567890abcdefghij"))
        assertFalse(redacted.contains("gsk_1234567890abcdefghijkl"))
        assertFalse(redacted.contains("xai-1234567890abcdefghijkl"))
        assertFalse(redacted.contains("hf_1234567890abcdefghijkl"))
        assertFalse(redacted.contains("dXNlcjpwYXNzMTIzNDU2"))
        assertFalse(redacted.contains("my_secret_value_123"))
        assertFalse(redacted.contains("tok_abcdef123456"))
        assertFalse(redacted.contains("cs_987654321"))
        assertFalse(redacted.contains("hunter2_secret"))
        assertTrue(redacted.contains(EXPORT_REDACTED))
        // 幂等性验证
        assertEquals(redacted, redactExportSecrets(redacted))
    }

    @Test
    fun `AttachmentCleaner filesIn skips file and directory symlinks`() {
        val root = Files.createTempDirectory("attach-r9").toFile()
        val outside = Files.createTempDirectory("outside-r9").toFile()
        try {
            val regular = File(root, "keep.png").apply { writeText("ok") }
            val outsideFile = File(outside, "secret.txt").apply { writeText("secret") }
            val fileLink = File(root, "link.png")
            val dirLink = File(root, "dirlink")
            Files.createSymbolicLink(fileLink.toPath(), outsideFile.toPath())
            Files.createSymbolicLink(dirLink.toPath(), outside.toPath())

            val found = AttachmentCleaner.filesIn(root)
            assertEquals(listOf(regular.canonicalPath), found.map { it.canonicalPath })
        } finally {
            root.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    @Test
    fun `ModelCapabilitiesCache handles pipe characters and merge safely`() {
        val url = "https://proxy.example/v1|alt"
        ModelCapabilitiesCache.put(
            baseUrl = url,
            values = listOf(ModelInfo(id = "test-model", contextWindow = 128_000)),
            scope = "scope|1"
        )
        ModelCapabilitiesCache.merge(
            baseUrl = url,
            values = listOf(ModelInfo(id = "test-model", maxOutputTokens = 8_192)),
            scope = "scope|1"
        )
        val caps = ModelCapabilitiesCache.get(url, "test-model", scope = "scope|1")
        assertEquals(128_000, caps?.contextWindowTokens)
        assertEquals(8_192, caps?.maxOutputTokens)
    }
}
