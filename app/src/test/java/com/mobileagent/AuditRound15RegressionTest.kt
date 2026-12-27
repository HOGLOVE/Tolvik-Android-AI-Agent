package com.mobileagent

import com.mobileagent.agent.tools.QueryMatcher
import com.mobileagent.data.linux.readTerminalLineBounded
import com.mobileagent.data.workspace.InternalWorkspace
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.File
import java.io.StringReader

/**
 * 第 12 轮深度审计回归测试（覆盖终端行截断代理对安全、正则 ReDoS 超时保护、
 * 工作区带上限二进制读取、以及 ProGuard 插件契约保留规则）。
 */
class AuditRound15RegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun terminalLineTruncationPreservesSurrogatePairs() {
        val emoji = "\uD83D\uDE80"
        val line = "a${emoji}bcdef\n"
        // maxChars = 2 会落在高代理处，截断前必须回退掉孤立高代理
        val result = readTerminalLineBounded(BufferedReader(StringReader(line)), maxChars = 2)
        assertNotNull(result)
        val text = result!!
        assertTrue(text.endsWith("…(行过长已截断)"))
        for (i in text.indices) {
            if (Character.isHighSurrogate(text[i])) {
                assertTrue(i + 1 < text.length && Character.isLowSurrogate(text[i + 1]))
            }
            if (Character.isLowSurrogate(text[i])) {
                assertTrue(i > 0 && Character.isHighSurrogate(text[i - 1]))
            }
        }
    }

    @Test
    fun queryMatcherRegexDoesNotHangOnCatastrophicBacktracking() {
        val matcher = QueryMatcher(query = "(a+)+b", regex = true)
        val evil = "a".repeat(32) + "c"
        val startMs = System.currentTimeMillis()
        val matched = matcher.matches(evil)
        val elapsedMs = System.currentTimeMillis() - startMs
        assertFalse(matched)
        assertTrue("正则匹配应在超时保护内迅速返回，实际耗时 ${elapsedMs}ms", elapsedMs < 2_000L)
    }

    @Test
    fun internalWorkspaceReadBytesCappedRejectsOversizedFile() {
        val ws = InternalWorkspace(tempFolder.root)
        File(tempFolder.root, "big.bin").writeBytes(ByteArray(2048) { 1 })
        val over = ws.readBytesCapped("big.bin", 1024L)
        assertTrue(over.isFailure)
        val ok = ws.readBytesCapped("big.bin", 2048L)
        assertTrue(ok.isSuccess)
    }
}
