package com.mobileagent.net

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

class CancellableJobHookTest {

    @Test
    fun `cancellation hook fires before a child finishes its non cancellable cleanup`() = runBlocking {
        val parent = Job()
        val scope = CoroutineScope(parent + Dispatchers.Default)
        val releaseCleanup = CompletableDeferred<Unit>()
        val childStarted = CompletableDeferred<Unit>()
        val child = scope.launch {
            childStarted.complete(Unit)
            withContext(NonCancellable) {
                releaseCleanup.await()
            }
        }
        childStarted.await()

        val observedCause = AtomicReference<Throwable?>(null)
        parent.invokeOnCancellation { observedCause.set(it) }

        parent.cancel()

        // The parent is still waiting for the child's NonCancellable cleanup.
        // The on-cancelling hook must nevertheless have run already.
        assertNotNull(observedCause.get())
        assertFalse(parent.isCompleted)

        releaseCleanup.complete(Unit)
        child.join()
        assertTrue(parent.isCompleted)
    }
}
