package com.suarez.coder.ui

import com.suarez.coder.cost.Ledger
import com.suarez.coder.cost.LedgerEntry
import com.suarez.coder.data.SessionMeta
import com.suarez.coder.data.SessionStore
import com.suarez.coder.llm.ChatMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Coalesced chat saving: a long chat is megabytes of JSON and the agent updates many times per step, so writes are
 * gathered (at most one per [debounceMs]); [save] with now=true writes at once (end of a run, chat switch). New cost
 * records go to the permanent ledger exactly once, also when the queue worker appended its own meanwhile.
 */
class SessionSaver(
    private val scope: CoroutineScope,
    private val store: SessionStore,
    private val ledger: Ledger,
    private val ledgerFile: File,
    private val loggedKeys: MutableSet<String>,
    private val entryFor: (session: String, repo: String, ChatMessage.UsageRecord) -> LedgerEntry,
    private val sessionCost: (List<ChatMessage>) -> Double,
    private val repoNow: () -> String,
    private val onSessions: suspend (List<SessionMeta>) -> Unit,
    private val debounceMs: Long = 1_200L,
    private val targetFor: ((String) -> ChatSessionTarget)? = null,
) {
    private class Pending(val messages: List<ChatMessage>, val target: ChatSessionTarget)
    private val pending = LinkedHashMap<String, Pending>()
    private var job: Job? = null
    private val lock = Mutex()
    private val teardownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var ledgerLen = -1L

    fun save(sid: String, work: List<ChatMessage>, now: Boolean = false, target: ChatSessionTarget? = null) {
        val snapshot = work.toList()
        val capturedTarget = target?.copy() ?: targetFor?.invoke(sid)?.copy() ?: ChatSessionTarget(repoNow(), "", "")
        synchronized(pending) { pending[sid] = Pending(snapshot, capturedTarget) }
        if (now) { job?.cancel(); job = scope.launch(Dispatchers.IO) { writePending() }; return }
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) {
            delay(debounceMs)
            writePending()
        }
    }

    /** Writes the latest snapshot of every chat with unsaved changes, and their new cost records to the ledger. */
    suspend fun writePending(refreshList: Boolean = true) = lock.withLock {
        val sessionsList = withContext(Dispatchers.IO) {
            val batch = synchronized(pending) { LinkedHashMap(pending).also { pending.clear() } }
            if (batch.isEmpty()) return@withContext null
            // The queue worker appends to the ledger too: pick up its keys so nothing is counted twice.
            if (ledgerFile.length() != ledgerLen) runCatching { synchronized(loggedKeys) { loggedKeys.addAll(ledger.keys()) } }
            for ((id, p) in batch) {
                val cost = sessionCost(p.messages)
                runCatching { store.save(id, p.messages, p.target.repo, cost, p.target.branch, p.target.projectId) }
                val fresh = p.messages.filterIsInstance<ChatMessage.UsageRecord>().filter { r ->
                    synchronized(loggedKeys) { loggedKeys.add(Ledger.key(id, r.at, r.role, r.model)) }
                }
                runCatching { ledger.append(fresh.map { entryFor(id, p.target.repo, it) }) }
            }
            ledgerLen = ledgerFile.length()
            if (refreshList) store.list() else null
        }
        if (refreshList && sessionsList != null) {
            onSessions(sessionsList)
        }
    }

    fun flush() { scope.launch(Dispatchers.IO) { writePending() } }

    suspend fun flushAsync(refreshList: Boolean = false) {
        withContext(Dispatchers.IO) { runCatching { writePending(refreshList = refreshList) } }
    }

    /** On teardown, dispatches asynchronously on an independent IO scope so the main thread never ANRs. */
    fun flushOnTeardown(): Job = teardownScope.launch { runCatching { writePending(refreshList = false) } }

    /** Preserved alias that flushes asynchronously on IO to avoid main-thread ANR on teardown. */
    fun flushBlocking() {
        flushOnTeardown()
    }
}
