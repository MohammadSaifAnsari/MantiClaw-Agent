package com.manticlaw.app.core

import kotlinx.coroutines.CancellationException

/**
 * [runCatching] that re-throws [CancellationException] instead of swallowing it.
 *
 * Standard `runCatching { ... }` catches every [Throwable] including
 * [CancellationException], which breaks structured concurrency: a cancelled
 * coroutine (user-requested stop, session supersession, parent scope timeout)
 * gets converted into a `Result.failure` and the cancellation never propagates
 * to the parent scope. This helper restores the contract by re-throwing
 * CancellationException and only catching other throwables.
 *
 * Usage:
 * ```kotlin
 * val result = runCatchingCancellable { someSuspendOperation() }
 * result.onSuccess { ... }.onFailure { ... }
 * ```
 *
 * @param block the suspendable operation to execute
 * @return [Result.success] with the block's return value, or [Result.failure]
 *         with any non-cancellation exception
 * @throws CancellationException re-thrown immediately to preserve structured concurrency
 */
inline fun <T> runCatchingCancellable(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Throwable) {
    Result.failure(e)
}
