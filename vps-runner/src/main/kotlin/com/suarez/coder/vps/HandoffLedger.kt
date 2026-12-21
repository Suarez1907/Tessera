package com.suarez.coder.vps

import com.suarez.coder.handoff.ModelHandoffPacket
import com.suarez.coder.handoff.OpenFailure
import com.suarez.coder.handoff.TouchedFile
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Accumulates cross-model handoff state across worker turns so that every downstream model
 * (Worker, Architect, Adversarial Critic, repair Worker) receives one structured
 * [ModelHandoffPacket] instead of re-discovering decisions from a raw transcript.
 *
 * Edits made in a turn whose verification failed are **blacklisted**: they are listed as locked
 * constraints in every later packet and [isBlacklistedEdit] lets the runner refuse a byte-identical
 * retry before it touches the worktree.
 *
 * Thread-safe; all collections keep deterministic (insertion / sorted) order.
 */
class HandoffLedger(
    private val goal: String,
    private val lockedConstraints: List<String> = emptyList(),
) {

    data class FailedEdit(val signature: String, val path: String, val description: String)

    private val lock = Any()
    private val touched = LinkedHashMap<String, String>()
    private val facts = LinkedHashSet<String>()
    private val decisions = LinkedHashSet<String>()
    private val failures = LinkedHashMap<String, OpenFailure>()
    private val pendingEdits = LinkedHashMap<String, FailedEdit>()
    private val failedEdits = LinkedHashMap<String, FailedEdit>()

    fun recordTouchedFile(path: String, summary: String) {
        val p = path.trim()
        if (p.isEmpty()) return
        synchronized(lock) { touched[p] = summary.trim() }
    }

    fun recordVerifiedFact(fact: String) {
        val f = fact.trim()
        if (f.isEmpty()) return
        synchronized(lock) { facts += f }
    }

    /** A decision that downstream models must treat as locked (e.g. an Architect's chosen approach). */
    fun recordLockedDecision(decision: String) {
        val d = decision.trim()
        if (d.isEmpty()) return
        synchronized(lock) { decisions += d }
    }

    fun recordFailure(source: String, exactLine: String) {
        val line = exactLine.trimEnd()
        if (line.isBlank()) return
        val src = source.trim().ifEmpty { "unknown" }
        synchronized(lock) { failures["$src\u0000$line"] = OpenFailure(src, line) }
    }

    fun recordFailures(source: String, exactLines: Collection<String>) = exactLines.forEach { recordFailure(source, it) }

    /** Clears open failures of [source], or all when null (e.g. after a green verification). */
    fun clearFailures(source: String? = null) {
        synchronized(lock) {
            if (source == null) failures.clear() else failures.values.removeAll { it.source == source.trim() }
        }
    }

    /** Records an edit attempted in the current turn; it is blacklisted if the turn's verification fails. */
    fun recordEditAttempt(tool: String, path: String, normalizedArgs: String) {
        val sig = editSignature(tool, normalizedArgs)
        synchronized(lock) {
            pendingEdits[sig] = FailedEdit(sig, path.trim(), "${tool.trim()} ${path.trim()} #$sig")
        }
    }

    /** Verification failed: every pending edit becomes a blacklisted, never-repeat edit. */
    fun blacklistPendingEdits(): List<FailedEdit> = synchronized(lock) {
        val moved = pendingEdits.values.toList()
        moved.forEach { failedEdits[it.signature] = it }
        pendingEdits.clear()
        moved
    }

    /** Verification passed: pending edits are accepted, nothing is blacklisted. */
    fun acceptPendingEdits() {
        synchronized(lock) { pendingEdits.clear() }
    }

    fun recordFailedEdit(path: String, description: String) {
        val sig = editSignature("manual", "$path|$description")
        synchronized(lock) { failedEdits[sig] = FailedEdit(sig, path.trim(), description.trim()) }
    }

    fun isBlacklistedEdit(tool: String, normalizedArgs: String): Boolean =
        synchronized(lock) { failedEdits.containsKey(editSignature(tool, normalizedArgs)) }

    fun failedEdits(): List<FailedEdit> = synchronized(lock) { failedEdits.values.toList() }

    fun openFailures(): List<OpenFailure> = synchronized(lock) { failures.values.toList() }

    fun packet(nextAction: String, sensitiveValues: Collection<String> = emptyList()): ModelHandoffPacket {
        val snapshot = synchronized(lock) {
            Snapshot(
                constraints = lockedConstraints + decisions.toList() +
                    failedEdits.values.map { "DO NOT REPEAT failed edit: ${it.description}" },
                touched = touched.map { (p, s) -> TouchedFile(p, s) },
                facts = facts.toList(),
                failures = failures.values.toList(),
            )
        }
        return ModelHandoffPacket.create(
            goal = goal,
            lockedConstraints = snapshot.constraints,
            touchedFiles = snapshot.touched,
            verifiedFacts = snapshot.facts,
            openFailures = snapshot.failures,
            nextAction = nextAction,
            sensitiveValues = sensitiveValues,
        )
    }

    private data class Snapshot(
        val constraints: List<String>,
        val touched: List<TouchedFile>,
        val facts: List<String>,
        val failures: List<OpenFailure>,
    )

    companion object {
        const val SSE_EVENT = "handoff"

        fun editSignature(tool: String, normalizedArgs: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("${tool.trim()}\u0000$normalizedArgs".toByteArray(Charsets.UTF_8))
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }

        /** Redacted SSE payload for a handoff edge (the packet JSON is already redacted and capped). */
        fun eventPayload(from: String, to: String, packet: ModelHandoffPacket): JSONObject {
            val json = packet.toJson()
            return JSONObject()
                .put("from", from)
                .put("to", to)
                .put("chars", json.length)
                .put("packet", JSONObject(json))
                .put("message", "Handoff · $from → $to (${json.length} krk)")
        }
    }
}
