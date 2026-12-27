package com.mobileagent.util

import kotlinx.coroutines.CancellationException

/**
 * 与标准库 [runCatching] 等价，但显式透传 [CancellationException]，
 * 防止协程取消信号被静默吞掉而破坏结构化并发。
 */
internal inline fun <T> runCatchingCancellable(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (cancel: CancellationException) {
    throw cancel
} catch (error: Throwable) {
    Result.failure(error)
}
