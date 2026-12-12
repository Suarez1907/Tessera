package com.suarez.coder.vps

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Ortak iş kuyruğu: aynı anda en fazla [maxConcurrent] iş çalışır.
 * Sınır doluyken işler FIFO sırada bekler; slot boşalınca sıradaki başlar.
 * Kuyruktayken iptal edilen iş çalıştırıcıya hiç gönderilmez.
 * Tüm durum tek kilit ([lock]) ile korunur; HTTP iş parçacığından da güvenle çağrılabilir.
 */
class VpsJobScheduler(
    private val maxConcurrent: Int = DEFAULT_MAX_CONCURRENT_JOBS,
    private val scope: CoroutineScope,
) {
    private class Entry(
        val id: String,
        val onQueued: (Int) -> Unit,
        val onPositionChanged: (Int) -> Unit,
        val block: suspend () -> Unit,
    ) {
        var coroutine: Job? = null
        var cancelled: Boolean = false
    }

    private val lock = Any()
    private val queue = ArrayDeque<Entry>()
    private val running = LinkedHashMap<String, Entry>()
    private var activeCountInternal = 0

    val maxConcurrentJobs: Int get() = maxConcurrent.coerceAtLeast(1)

    fun activeCount(): Int = synchronized(lock) { activeCountInternal }

    fun queuedIds(): List<String> = synchronized(lock) { queue.map { it.id } }

    fun queuePosition(id: String): Int? = synchronized(lock) { queuePositionLocked(id) }

    fun isQueued(id: String): Boolean = synchronized(lock) { queue.any { it.id == id } }

    fun isRunning(id: String): Boolean = synchronized(lock) { running.containsKey(id) }

    private fun queuePositionLocked(id: String): Int? {
        val idx = queue.indexOfFirst { it.id == id }
        return if (idx >= 0) idx + 1 else null
    }

    /**
     * İşi zamanlar. Slot varsa hemen başlar (queued callback çağrılmaz),
     * yoksa kuyruğa girer ve 1 tabanlı konum bildirilir.
     * Dönen değer: hemen başladıysa coroutine, kuyruktaysa null.
     */
    fun submit(
        id: String,
        onQueued: (Int) -> Unit = {},
        onPositionChanged: (Int) -> Unit = {},
        block: suspend () -> Unit,
    ): Job? {
        val entry = Entry(id, onQueued, onPositionChanged, block)
        var queuedPos: Int? = null
        var started: Job? = null
        synchronized(lock) {
            if (activeCountInternal < maxConcurrentJobs && queue.isEmpty()) {
                started = startLocked(entry)
            } else {
                queue.addLast(entry)
                queuedPos = queuePositionLocked(id)
            }
        }
        queuedPos?.let { runCatching { entry.onQueued(it) } }
        return started
    }

    /** Kuyruktaki işi kaldırır (hiç başlamaz); çalışıyorsa coroutine'i iptal eder. */
    fun cancel(id: String): Boolean {
        var runningEntry: Entry? = null
        val updates = mutableListOf<Pair<(Int) -> Unit, Int>>()
        synchronized(lock) {
            val idx = queue.indexOfFirst { it.id == id }
            if (idx >= 0) {
                queue.removeAt(idx).cancelled = true
                queue.forEachIndexed { i, e -> updates += e.onPositionChanged to (i + 1) }
            } else {
                runningEntry = running[id]?.also { it.cancelled = true }
            }
        }
        updates.forEach { (cb, pos) -> runCatching { cb(pos) } }
        runningEntry?.coroutine?.cancel(CancellationException("İş iptal edildi ($id)"))
        return updates.isNotEmpty() || runningEntry != null || synchronized(lock) { running.containsKey(id) }
    }

    /** Yalnızca kuyruktaki işi iptal eder; çalışıyorsa false döner. */
    fun cancelQueued(id: String): Boolean {
        var removed = false
        val updates = mutableListOf<Pair<(Int) -> Unit, Int>>()
        synchronized(lock) {
            val idx = queue.indexOfFirst { it.id == id }
            if (idx >= 0) {
                queue.removeAt(idx).cancelled = true
                removed = true
                queue.forEachIndexed { i, e -> updates += e.onPositionChanged to (i + 1) }
            }
        }
        updates.forEach { (cb, pos) -> runCatching { cb(pos) } }
        return removed
    }

    private fun startLocked(entry: Entry): Job {
        activeCountInternal++
        running[entry.id] = entry
        val job =
            scope.launch {
                try {
                    entry.block()
                } catch (ce: CancellationException) {
                    if (!entry.cancelled) throw ce
                } finally {
                    releaseAndStartNext(entry.id)
                }
            }
        entry.coroutine = job
        return job
    }

    private fun releaseAndStartNext(finishedId: String) {
        val updates = mutableListOf<Pair<(Int) -> Unit, Int>>()
        synchronized(lock) {
            running.remove(finishedId)
            activeCountInternal = (activeCountInternal - 1).coerceAtLeast(0)
            while (activeCountInternal < maxConcurrentJobs && queue.isNotEmpty()) {
                val next = queue.removeFirst()
                if (next.cancelled) continue
                startLocked(next)
            }
            queue.forEachIndexed { i, e -> updates += e.onPositionChanged to (i + 1) }
        }
        updates.forEach { (cb, pos) -> runCatching { cb(pos) } }
    }

    companion object {
        const val ENV_MAX_CONCURRENT_JOBS = "TESSERA_MAX_CONCURRENT_JOBS"
        const val DEFAULT_MAX_CONCURRENT_JOBS = 3

        fun resolveMaxConcurrentJobs(envProvider: (String) -> String?): Int =
            parsePositiveInt(envProvider(ENV_MAX_CONCURRENT_JOBS), DEFAULT_MAX_CONCURRENT_JOBS)

        fun parsePositiveInt(
            raw: String?,
            default: Int,
        ): Int {
            val v = raw?.trim()?.toIntOrNull() ?: return default
            return if (v > 0) v else default
        }
    }
}
