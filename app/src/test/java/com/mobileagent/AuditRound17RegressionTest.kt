package com.mobileagent

import com.mobileagent.data.export.ExportOptions
import com.mobileagent.data.export.exportConversationJson
import com.mobileagent.data.export.exportConversationMarkdown
import com.mobileagent.data.workspace.InternalWorkspace
import com.mobileagent.data.workspace.RestoreOutcome
import com.mobileagent.data.workspace.WorkspaceSnapshots
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.SessionEntity
import com.mobileagent.util.LogLevel
import com.mobileagent.util.LogPaths
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDate

class AuditRound17RegressionTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun conversationExportExcludesToolRoleMessagesWhenIncludeToolOutputIsFalse() {
        val session = SessionEntity(id = 1L, title = "demo", createdAt = 1000L, updatedAt = 2000L)
        val messages = listOf(
            MessageEntity(1L, 1L, ROLE_USER, "hello", null, null, null, null, "done", 1000L),
            MessageEntity(2L, 1L, ROLE_TOOL, "SECRET_TOOL_RESULT_BODY", null, "call_1", "read_file", null, "done", 1500L),
            MessageEntity(3L, 1L, ROLE_ASSISTANT, "world", null, null, null, "gpt-4o", "done", 2000L)
        )
        val md = exportConversationMarkdown(session, messages, ExportOptions(includeToolOutput = false))
        assertFalse("Markdown export must omit ROLE_TOOL body when includeToolOutput=false", md.contains("SECRET_TOOL_RESULT_BODY"))
        assertTrue(md.contains("_2 messages_"))

        val json = exportConversationJson(session, messages, ExportOptions(includeToolOutput = false))
        assertFalse("JSON export must omit ROLE_TOOL body when includeToolOutput=false", json.contains("SECRET_TOOL_RESULT_BODY"))
        assertTrue(json.contains("\"messageCount\":2"))
    }

    @Test
    fun workspaceSnapshotsRejectSameDisplayNameDifferentWorkspaceKey() = runBlocking {
        val storeDir = tmp.newFolder("snaps")
        val wsDirA = tmp.newFolder("a_src")
        val wsDirB = tmp.newFolder("b_src")
        val wsA = InternalWorkspace(wsDirA, displayName = "src")
        val wsB = InternalWorkspace(wsDirB, displayName = "src")
        wsA.write("note.txt", "afterA").getOrThrow()
        wsB.write("note.txt", "keepB").getOrThrow()

        val snapshots = WorkspaceSnapshots(storeDir)
        val entry = snapshots.record(
            workspaceName = wsA.displayName,
            path = "note.txt",
            before = "beforeA",
            after = "afterA",
            toolName = "write_file",
            workspaceKey = wsA.workspaceKey
        )!!

        val outcome = snapshots.restore(wsB, entry.id)
        assertTrue("Expected WorkspaceMismatch, got $outcome", outcome is RestoreOutcome.WorkspaceMismatch)
        assertEquals("keepB", wsB.read("note.txt").getOrThrow())
    }

    @Test
    fun logPathsPruneDropsTraceBeforeErrorOnSameDay() {
        val logRoot = tmp.newFolder("logs")
        val today = LocalDate.of(2026, 12, 25)
        val errFile = File(logRoot, "error/agent-2026-12-25.log").apply {
            parentFile?.mkdirs()
            writeText("E".repeat(1024))
        }
        val traceFile = File(logRoot, "trace/trace-2026-12-25.log").apply {
            parentFile?.mkdirs()
            writeText("T".repeat(1024))
        }
        LogPaths.prune(logRoot, today = today, budgetBytes = 1200L)
        assertTrue("Same-day ERROR log should be preserved over TRACE log", errFile.exists())
        assertFalse("Same-day TRACE log should be dropped first under budget", traceFile.exists())
    }
}
