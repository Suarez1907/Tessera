package com.suarez.coder.util

import kotlin.coroutines.cancellation.CancellationException

/**
 * runCatching that never swallows coroutine cancellation: a stopped task must stop, not fall through to the next
 * (often paid) step. Use it around suspend calls instead of runCatching.
 */
inline fun <T> runCatchingCancellable(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }
