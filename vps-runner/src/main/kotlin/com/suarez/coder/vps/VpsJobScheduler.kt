package com.suarez.coder.vps

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
        var reacquire: CompletableDeferred<Unit>? = null
        var ready: (() -> Boolean)? = null
    }

    private val lock = Any()
    private val queue = ArrayDeque<Entry>()
    private val running = LinkedHashMap<String, Entry>()
    private val suspended = HashMap<String, Entry>()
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
     * [needsSlot] false ise (sohbet mesajı) slot beklemeden başlar; iş, okumaktan fazlasını yapmadan önce [takeSlot] ile slot alır.
     * Dönen değer: hemen başladıysa coroutine, kuyruktaysa null.
     */
    fun submit(
        id: String,
        onQueued: (Int) -> Unit = {},
        onPositionChanged: (Int) -> Unit = {},
        needsSlot: Boolean = true,
        block: suspend () -> Unit,
    ): Job? {
        val entry = Entry(id, onQueued, onPositionChanged, block)
        var queuedPos: Int? = null
        var started: Job? = null
        var queueChanged = false
        synchronized(lock) {
            if (!needsSlot) {
                suspended[id] = entry
                started = launchLocked(entry)
            } else if (activeCountInternal < maxConcurrentJobs && queue.isEmpty()) {
                started = startLocked(entry)
            } else {
                queue.addLast(entry)
                queueChanged = startNextLocked()
                if (running[id] === entry) started = entry.coroutine else queuedPos = queuePositionLocked(id)
            }
        }
        queuedPos?.let { runCatching { entry.onQueued(it) } }
        if (queueChanged) notifyPositions()
        return started
    }

    /** Kuyruktaki işi kaldırır (hiç başlamaz); çalışıyorsa coroutine'i iptal eder. */
    fun cancel(id: String): Boolean {
        var runningEntry: Entry? = null
        var removed = false
        val updates = mutableListOf<Pair<(Int) -> Unit, Int>>()
        synchronized(lock) {
            val idx = queue.indexOfFirst { it.id == id }
            if (idx >= 0) {
                val entry = queue.removeAt(idx)
                entry.cancelled = true
                runningEntry = entry.takeIf { it.coroutine != null }
                removed = true
                queue.forEachIndexed { i, e -> updates += e.onPositionChanged to (i + 1) }
            } else {
                runningEntry = (running[id] ?: suspended[id])?.also { it.cancelled = true }
            }
        }
        updates.forEach { (cb, pos) -> runCatching { cb(pos) } }
        runningEntry?.coroutine?.cancel(CancellationException("İş iptal edildi ($id)"))
        return removed || runningEntry != null || synchronized(lock) { running.containsKey(id) }
    }

    /** Yalnızca kuyruktaki işi iptal eder; çalışıyorsa false döner. */
    fun cancelQueued(id: String): Boolean {
        var removed = false
        var coroutine: Job? = null
        val updates = mutableListOf<Pair<(Int) -> Unit, Int>>()
        synchronized(lock) {
            val idx = queue.indexOfFirst { it.id == id }
            if (idx >= 0) {
                val entry = queue.removeAt(idx)
                entry.cancelled = true
                coroutine = entry.coroutine
                removed = true
                queue.forEachIndexed { i, e -> updates += e.onPositionChanged to (i + 1) }
            }
        }
        updates.forEach { (cb, pos) -> runCatching { cb(pos) } }
        coroutine?.cancel(CancellationException("İş iptal edildi ($id)"))
        return removed
    }

    private fun startLocked(entry: Entry): Job {
        activeCountInternal++
        running[entry.id] = entry
        val waiting = entry.reacquire
        if (waiting != null) {
            entry.reacquire = null
            entry.ready = null
            suspended.remove(entry.id)
            waiting.complete(Unit)
            return checkNotNull(entry.coroutine)
        }
        return launchLocked(entry)
    }

    private fun launchLocked(entry: Entry): Job {
        val job =
            scope.launch {
                try {
                    entry.block()
                } catch (ce: CancellationException) {
                    if (!entry.cancelled) throw ce
                } finally {
                    releaseAndStartNext(entry)
                }
            }
        entry.coroutine = job
        return job
    }

    internal fun releasePaused(id: String): Boolean {
        synchronized(lock) {
            val entry = running.remove(id) ?: return false
            suspended[id] = entry
            activeCountInternal--
            startNextLocked()
            return true
        }
    }

    /** Returns once the job has a slot. */
    internal suspend fun takeSlot(id: String) {
        if (!takeFreeSlot(id)) reacquire(id) { true }
    }

    /** Gives the job a slot if one is free and nobody waits for it. */
    internal fun takeFreeSlot(id: String): Boolean =
        synchronized(lock) {
            if (running.containsKey(id)) return true
            if (activeCountInternal >= maxConcurrentJobs || queue.isNotEmpty()) return false
            running[id] = suspended.remove(id) ?: return false
            activeCountInternal++
            true
        }

    internal suspend fun reacquire(id: String, ready: () -> Boolean) {
        val waiting = CompletableDeferred<Unit>()
        synchronized(lock) {
            val entry = suspended[id] ?: throw CancellationException("İş iptal edildi ($id)")
            entry.reacquire = waiting
            entry.ready = ready
            queue.addLast(entry)
            startNextLocked()
        }
        notifyPositions()
        waiting.await()
    }

    internal fun wake() {
        if (synchronized(lock) { startNextLocked() }) notifyPositions()
    }

    internal fun notifyPositions() {
        val updates = synchronized(lock) {
            queue.mapIndexed { i, entry -> entry.onPositionChanged to (i + 1) }
        }
        updates.forEach { (cb, pos) -> runCatching { cb(pos) } }
    }

    private fun startNextLocked(): Boolean {
        var changed = false
        while (activeCountInternal < maxConcurrentJobs) {
            val index = queue.indexOfFirst { !it.cancelled && (it.ready?.invoke() != false) }
            if (index < 0) break
            startLocked(queue.removeAt(index))
            changed = true
        }
        return changed
    }

    private fun releaseAndStartNext(entry: Entry) {
        val updates = mutableListOf<Pair<(Int) -> Unit, Int>>()
        synchronized(lock) {
            if (running.remove(entry.id, entry)) activeCountInternal--
            suspended.remove(entry.id, entry)
            queue.remove(entry)
            startNextLocked()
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
