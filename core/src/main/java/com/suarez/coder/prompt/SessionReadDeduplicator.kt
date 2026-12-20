package com.suarez.coder.prompt


/**
 * OpenHuman-style In-Session Read Deduplicator:
 * tracks `(path, contentSha256, lineRange)` of reads already injected in the active session.
 *
 * When the agent re-reads an unchanged file (or an already-covered sub-range) within the same session,
 * a compact pointer stub (`[UNCHANGED since step N; sha256=...; N lines omitted — refer to prior read]`)
 * is returned instead of re-injecting the full file, cutting redundant input token bloat.
 * Entries are automatically invalidated when mutating tools touch that path.
 */
class SessionReadDeduplicator(
    private val minBytesToDeduplicate: Int = DEFAULT_MIN_BYTES_TO_DEDUPLICATE,
) {
    data class LineRange(
        val startLine: Int,
        val endLine: Int,
    )

    data class DedupeOutcome(
        val output: String,
        val deduplicated: Boolean,
        val priorStep: Int?,
        val sha256: String,
        val omittedLines: Int,
        val bytesSaved: Int,
        val estimatedTokensSaved: Int,
    )

    private data class PriorRead(
        val path: String,
        val sha256: String,
        val range: LineRange,
        val step: Int,
    )

    private val lock = Any()
    private val readsByPath = LinkedHashMap<String, MutableList<PriorRead>>()
    private var dedupeCount: Int = 0
    private var bytesSavedTotal: Long = 0L
    private var tokensSavedTotal: Long = 0L

    /**
     * Checks whether `(path, contentSha256, startLine..endLine)` is already covered by a prior read.
     * Returns either a compact pointer stub or records the new read and returns [renderedOutput].
     */
    fun recordOrDeduplicate(
        path: String,
        rawFileContent: String,
        renderedOutput: String,
        startLine: Int?,
        endLine: Int?,
        step: Int,
    ): DedupeOutcome {
        val normPath = normalizePath(path)
        val totalLines = if (rawFileContent.isEmpty()) 1 else rawFileContent.count { it == '\n' } + 1
        val from = (startLine ?: 1).coerceIn(1, totalLines)
        val to = (endLine ?: totalLines).coerceIn(from, totalLines)
        val requestedRange = LineRange(from, to)
        val sha = sha256Hex(rawFileContent)
        val renderedBytes = renderedOutput.toByteArray(Charsets.UTF_8).size

        synchronized(lock) {
            val existingList = readsByPath.getOrPut(normPath) { ArrayList() }
            if (existingList.any { it.sha256 != sha }) {
                existingList.clear()
            }
            val hit =
                existingList.firstOrNull { prior ->
                    prior.sha256 == sha &&
                        prior.range.startLine <= requestedRange.startLine &&
                        prior.range.endLine >= requestedRange.endLine
                }
            if (hit != null && renderedBytes >= minBytesToDeduplicate) {
                val omittedLines = (requestedRange.endLine - requestedRange.startLine + 1).coerceAtLeast(1)
                val stub = "[UNCHANGED since step ${hit.step}; sha256=${sha.take(
                    SHORT_HASH_LEN,
                )}; $omittedLines lines omitted — refer to prior read]"
                val stubBytes = stub.toByteArray(Charsets.UTF_8).size
                if (stubBytes < renderedBytes) {
                    val savedBytes = renderedBytes - stubBytes
                    val savedTokens = (savedBytes + 3) / 4
                    dedupeCount++
                    bytesSavedTotal += savedBytes
                    tokensSavedTotal += savedTokens
                    return DedupeOutcome(
                        output = stub,
                        deduplicated = true,
                        priorStep = hit.step,
                        sha256 = sha,
                        omittedLines = omittedLines,
                        bytesSaved = savedBytes,
                        estimatedTokensSaved = savedTokens,
                    )
                }
            }
            existingList +=
                PriorRead(
                    path = normPath,
                    sha256 = sha,
                    range = requestedRange,
                    step = step.coerceAtLeast(1),
                )
            return DedupeOutcome(
                output = renderedOutput,
                deduplicated = false,
                priorStep = null,
                sha256 = sha,
                omittedLines = 0,
                bytesSaved = 0,
                estimatedTokensSaved = 0,
            )
        }
    }

    /** Invalidates cached read records for a modified/deleted path. */
    fun invalidatePath(path: String) {
        val normPath = normalizePath(path)
        if (normPath.isBlank()) return
        synchronized(lock) {
            readsByPath.remove(normPath)
        }
    }

    /** Clears all cached read records (e.g., after a mutating shell command). */
    fun invalidateAll() {
        synchronized(lock) {
            readsByPath.clear()
        }
    }

    /**
     * Forgets every recorded read, for example after context compaction removed the content those reads
     * pointed to. The next read of any file returns full output. Telemetry totals are kept.
     */
    fun reset() = invalidateAll()

    /** Convenience hook to invalidate read cache on any successful mutation tool call. */
    fun onMutationTool(
        toolName: String,
        path: String = "",
        output: String = "",
    ) {
        if (output.startsWith("ARAÇ HATASI") || output.startsWith("ENGELLENDİ") || output.contains("\nENGELLENDİ")) {
            return
        }
        when (toolName.trim()) {
            "write_file", "patch_file", "delete_file" -> invalidatePath(path)
            "apply_patch" -> if (output.startsWith("apply_patch OK")) invalidatePath(path)
            "run_shell" -> invalidateAll()
        }
    }

    fun deduplicatedReads(): Int = synchronized(lock) { dedupeCount }

    fun totalBytesSaved(): Long = synchronized(lock) { bytesSavedTotal }

    fun totalEstimatedTokensSaved(): Long = synchronized(lock) { tokensSavedTotal }

    fun trackedPathCount(): Int = synchronized(lock) { readsByPath.size }

    private fun normalizePath(path: String): String = path.trim().replace('\\', '/').removePrefix("./")

    companion object {
        const val DEFAULT_MIN_BYTES_TO_DEDUPLICATE = 256
        private const val SHORT_HASH_LEN = 12

        fun sha256Hex(content: String): String {
            return com.suarez.coder.util.Sha256.hex(content)
        }
    }
}
