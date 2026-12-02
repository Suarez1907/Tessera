package com.suarez.coder.agent

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * Aynı model turundaki salt-okunur araç çağrılarını (`github_read_file`, arama, listeleme vb.)
 * `coroutineScope { map { async { ... } }.awaitAll() }` ile paralel yürütür ve sonuçları
 * orijinal çağrı sırasını birebir koruyarak döndürür.
 */
object ParallelToolExecutor {

    suspend fun <C, R> executeOrdered(
        calls: List<C>,
        isParallelSafe: (C) -> Boolean,
        executeOne: suspend (C) -> R,
    ): List<R> {
        if (calls.isEmpty()) return emptyList()
        if (calls.size == 1) return listOf(executeOne(calls[0]))

        val results = ArrayList<R>(calls.size)
        var idx = 0
        while (idx < calls.size) {
            if (!isParallelSafe(calls[idx])) {
                results += executeOne(calls[idx])
                idx++
                continue
            }
            val start = idx
            while (idx < calls.size && isParallelSafe(calls[idx])) {
                idx++
            }
            val batch = calls.subList(start, idx)
            if (batch.size == 1) {
                results += executeOne(batch[0])
            } else {
                val batchResults = coroutineScope {
                    batch.map { call -> async { executeOne(call) } }.awaitAll()
                }
                results.addAll(batchResults)
            }
        }
        return results
    }
}
