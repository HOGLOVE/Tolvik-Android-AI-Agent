package com.mobileagent.agent

import com.mobileagent.data.workspace.InternalWorkspace
import com.mobileagent.data.workspace.Workspace
import com.mobileagent.ui.chat.QueuedMessage
import com.mobileagent.ui.chat.buildSendPayload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RunScopeWorkspaceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `run scope freezes workspace across global switches and IO dispatches`() = runBlocking {
        val wsA: Workspace = InternalWorkspace(tempFolder.newFolder("ws_a"), "A")
        val wsB: Workspace = InternalWorkspace(tempFolder.newFolder("ws_b"), "B")
        var globalCurrent: Workspace = wsA

        val scope = RunScope(sessionId = 1L, workspace = wsA)
        withContext(RunScopeElement(scope)) {
            // 模拟任务执行期间在设置页切换了全局工作区
            globalCurrent = wsB

            assertSame(wsA, currentRunWorkspace())
            assertSame(wsA, currentRunWorkspaceOr { globalCurrent })
            assertSame(wsA, currentRunWorkspaceOnThreadOr { globalCurrent })

            // 切到 IO 线程后 ThreadContextElement 仍保持当前 run 的工作区快照
            withContext(Dispatchers.IO) {
                assertSame(wsA, currentRunWorkspaceOr { globalCurrent })
                assertSame(wsA, currentRunWorkspaceOnThreadOr { globalCurrent })
            }
        }

        // 退出 RunScope 后恢复回退到全局工作区
        assertNull(currentRunWorkspace())
        assertNull(currentRunScopeOnThread())
        assertSame(wsB, currentRunWorkspaceOr { globalCurrent })
        assertSame(wsB, currentRunWorkspaceOnThreadOr { globalCurrent })
    }

    @Test
    fun `explicit updateWorkspace changes workspace for current run only`() = runBlocking {
        val wsA: Workspace = InternalWorkspace(tempFolder.newFolder("ws_a2"), "A")
        val wsB: Workspace = InternalWorkspace(tempFolder.newFolder("ws_b2"), "B")
        val scope = RunScope(sessionId = 2L, workspace = wsA)

        withContext(RunScopeElement(scope)) {
            assertSame(wsA, currentRunWorkspaceOr { wsB })
            scope.updateWorkspace(wsB)
            assertSame(wsB, currentRunWorkspaceOr { wsA })
            assertSame(wsB, currentRunWorkspaceOnThreadOr { wsA })
        }
    }

    @Test
    fun `queued message preserves frozen workspace snapshot in SendPayload`() {
        val wsA: Workspace = InternalWorkspace(tempFolder.newFolder("ws_q_a"), "A")
        val item = QueuedMessage(
            sessionId = 9L,
            text = "hello",
            workspace = wsA,
            workspaceName = "A"
        )
        val payload = buildSendPayload(
            sessionId = item.sessionId,
            typedText = item.text,
            attachments = item.attachments,
            quoted = item.quoted,
            override = item.override,
            personaId = item.personaId,
            workspace = item.workspace,
            workspaceName = item.workspaceName
        )
        assertSame(wsA, payload.workspace)
        org.junit.Assert.assertEquals("A", payload.workspaceName)
    }
}
