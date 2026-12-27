package com.mobileagent.net

import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job

/**
 * Register a callback for the moment a Job starts cancelling, rather than only
 * after it has fully completed.
 *
 * A normal `Job.invokeOnCompletion { ... }` callback may be delayed while a
 * child is blocked in a long-running operation. For streaming HTTP calls that
 * can deadlock cancellation: the coroutine waits for the socket read to end,
 * while the socket is only cancelled by the completion callback.
 */
@OptIn(InternalCoroutinesApi::class)
internal fun Job.invokeOnCancellation(handler: (Throwable) -> Unit): DisposableHandle =
    invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
        if (cause != null) handler(cause)
    }
