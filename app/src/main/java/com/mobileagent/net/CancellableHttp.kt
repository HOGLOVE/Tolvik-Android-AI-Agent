package com.mobileagent.net

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Execute and fully map an OkHttp response without blocking a coroutine thread.
 *
 * Cancelling the caller cancels the underlying Call immediately. The response is
 * consumed and closed on OkHttp's callback thread, so a slow/non-streaming body
 * read cannot keep a chat run's RunController slot occupied after Stop is pressed.
 */
internal suspend fun <T : Any> OkHttpClient.executeMappedCancellable(
    request: Request,
    transform: (Response) -> T
): T = suspendCancellableCoroutine { continuation ->
    val call = newCall(request)
    continuation.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, error: IOException) {
            if (continuation.isActive) runCatching { continuation.resumeWithException(error) }
        }

        override fun onResponse(call: Call, response: Response) {
            val result = try {
                response.use(transform)
            } catch (error: Throwable) {
                if (continuation.isActive) runCatching { continuation.resumeWithException(error) }
                if (error is VirtualMachineError) throw error
                return
            }
            // Cancellation can race the isActive check; do not let a late callback crash OkHttp's dispatcher.
            if (continuation.isActive) runCatching { continuation.resume(result) }
        }
    })
}
