package com.suarez.coder.wheel

import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.memory.Bm25Scorer
import com.suarez.coder.memory.HybridTokenizer
import com.suarez.coder.memory.CoreEmbeddingBackend
import com.suarez.coder.memory.EmbeddingRole
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.Locale
import java.util.TreeMap
import java.util.TreeSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

typealias WorkerId = String

/**
 * L1 / L2 Çift Merkezli Semantik Sanal Bellek Yönetim Birimi (`NpuVirtualMemoryMmu`).
 *
 * - **L1 (Deterministik Defter — `WheelStateLedger`):** Sıfır halüsinasyonla aktif değiştirilen dosyaları,
 *   sembol/arayüz sözleşmelerini, son Gradle çıkış kodunu + başarısız test adlarını, dosya kilit tablosunu
 *   (`fileLocks: Map<String, WorkerId>`) ve kalan token/maliyet bütçesini tutar.
 * - **L1 (Sıcak Tam Metin):** Son [DEFAULT_L1_RECENT_TURNS] (3) turun tüm araç çıktıları tam metin kalır.
 * - **L2 (NPU Sayfa Havuzu — `EmbeddingGemma 2` / ONNX + BM25):** Yalnızca anlamsal geri çağırma
 *   (benzer geçmiş hatalar, repo mimarisi, uzak düğüm bellek aktarımı) işine odaklanır; kesin L1 gerçekleri
 *   hiçbir zaman vektör tahminiyle ezilmez.
 */
class NpuVirtualMemoryMmu(
    private val embeddingManager: CoreEmbeddingBackend? = null,
    private val embedderOverride: (suspend (text: String, role: EmbeddingRole, title: String?) -> FloatArray?)? = null,
    private val targetDim: Int = CoreEmbeddingBackend.DEFAULT_TARGET_DIMS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    @Volatile var impactTelemetry: NpuImpactTelemetry? = null,
) {

    data class SymbolContractEntry(
        val symbol: String,
        val signature: String,
        val ownerFile: String = "",
    )

    data class LockAcquireDecision(
        val workerId: WorkerId,
        val requestedFiles: List<String>,
        val acquired: Boolean,
        val conflictingFiles: List<String>,
        val holderByFile: Map<String, WorkerId>,
    )

    data class WaveSchedule<T>(
        val waves: List<List<T>>,
        val serializedConflicts: List<String>,
    )

    data class LedgerSnapshot(
        val activeModifiedFiles: Set<String>,
        val symbolContracts: Map<String, SymbolContractEntry>,
        val lastGradleExitCode: Int?,
        val failedTestNames: List<String>,
        val fileLocks: Map<String, WorkerId>,
        val remainingTokenBudget: Long,
        val remainingCostUsd: Double,
        val lockConflictCount: Int,
    )

    data class AuthoritativeRecallResult(
        val l1Snapshot: LedgerSnapshot,
        val l1DeterministicSummary: String,
        val l2SemanticHits: List<PageSearchHit>,
    )

    /**
     * L1 Deterministik Durum Defteri (`WheelStateLedger`).
     *
     * Tüm kesin mühendislik gerçeklerini sıfır halüsinasyonla saklar ve paralel dış halka işçileri
     * arasında dosya sahipliği kilidi (`fileLocks`) hakemliği yaparak yarış durumlarını engeller.
     */
    class WheelStateLedger(
        defaultTokenBudget: Long = DEFAULT_TOKEN_BUDGET,
        defaultCostBudgetUsd: Double = DEFAULT_COST_BUDGET_USD,
    ) {
        private val lock = Any()
        private val modifiedFilesSet = TreeSet<String>()
        private val contractsMap = TreeMap<String, SymbolContractEntry>()
        private val failedTestsSet = TreeSet<String>()
        private val fileLocksMap = TreeMap<String, WorkerId>()
        private val waitQueue = ArrayDeque<CompletableDeferred<Unit>>()
        private val lockConflictCounter = AtomicInteger(0)

        private var gradleExitCodeState: Int? = null
        private var npuSemanticHintsSummary: String = ""
        private var maxTokenBudget: Long = defaultTokenBudget.coerceAtLeast(0L)
        private var spentTokens: Long = 0L
        private var maxCostBudgetUsd: Double = defaultCostBudgetUsd.coerceAtLeast(0.0)
        private var spentCostUsd: Double = 0.0

        val activeModifiedFiles: Set<String>
            get() = synchronized(lock) { LinkedHashSet(modifiedFilesSet) }

        val symbolContracts: Map<String, SymbolContractEntry>
            get() = synchronized(lock) { LinkedHashMap(contractsMap) }

        val lastGradleExitCode: Int?
            get() = synchronized(lock) { gradleExitCodeState }

        val failedTestNames: List<String>
            get() = synchronized(lock) { failedTestsSet.toList() }

        val fileLocks: Map<String, WorkerId>
            get() = synchronized(lock) { LinkedHashMap(fileLocksMap) }

        val remainingTokenBudget: Long
            get() = synchronized(lock) { (maxTokenBudget - spentTokens).coerceAtLeast(0L) }

        val remainingCostUsd: Double
            get() = synchronized(lock) { (maxCostBudgetUsd - spentCostUsd).coerceAtLeast(0.0) }

        val lockConflictCount: Int
            get() = lockConflictCounter.get()

        /**
         * NPU-Guided Hybrid Bridge: telefon NPU'sunun (EmbeddingGemma 2) önceden çıkardığı
         * semantik ipuçlarının deterministik özetini L1 defterine yazar. Boş özet kaydı temizler.
         */
        fun recordNpuSemanticHints(summary: String) {
            val clean = summary.trim().take(MAX_NPU_HINTS_CHARS)
            synchronized(lock) { npuSemanticHintsSummary = clean }
        }

        val npuSemanticHints: String
            get() = synchronized(lock) { npuSemanticHintsSummary }

        fun recordModifiedFiles(paths: Collection<String>) {
            synchronized(lock) {
                for (raw in paths) {
                    val norm = normalizeLedgerPath(raw)
                    if (norm.isNotBlank()) modifiedFilesSet += norm
                }
            }
        }

        fun markFileModified(path: String) {
            val norm = normalizeLedgerPath(path)
            if (norm.isBlank()) return
            synchronized(lock) { modifiedFilesSet += norm }
        }

        fun clearModifiedFile(path: String) {
            val norm = normalizeLedgerPath(path)
            if (norm.isBlank()) return
            synchronized(lock) { modifiedFilesSet.remove(norm) }
        }

        fun registerContract(symbol: String, signature: String, ownerFile: String = "") {
            val cleanSym = symbol.trim()
            val cleanSig = signature.trim().replace(Regex("\\s+"), " ")
            if (cleanSym.isBlank() || cleanSig.isBlank()) return
            val normOwner = normalizeLedgerPath(ownerFile)
            synchronized(lock) {
                contractsMap[cleanSym] = SymbolContractEntry(
                    symbol = cleanSym,
                    signature = cleanSig,
                    ownerFile = normOwner,
                )
            }
        }

        fun registerContractsFromSignatures(signatures: Collection<String>, ownerFile: String = "") {
            for (raw in signatures) {
                val clean = raw.trim()
                if (clean.isBlank()) continue
                val sym = CONTRACT_SYMBOL_REGEX.find(clean)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                    .ifBlank { clean.substringBefore('(').substringBefore(':').trim() }
                registerContract(sym, clean, ownerFile)
            }
        }

        fun recordGradleOutcome(
            exitCode: Int,
            failedTests: Collection<String> = emptyList(),
            rawOutput: String = "",
        ) {
            val parsedFromLog = if (rawOutput.isBlank()) emptyList() else parseFailedTests(rawOutput)
            val allFailed = (failedTests + parsedFromLog)
                .map { it.trim() }
                .filter { it.isNotBlank() }
            synchronized(lock) {
                gradleExitCodeState = exitCode
                if (exitCode == 0 && allFailed.isEmpty()) {
                    failedTestsSet.clear()
                } else {
                    failedTestsSet.clear()
                    failedTestsSet.addAll(allFailed)
                }
            }
        }

        fun configureBudget(maxTokens: Long, maxCostUsd: Double) {
            synchronized(lock) {
                maxTokenBudget = maxTokens.coerceAtLeast(0L)
                maxCostBudgetUsd = maxCostUsd.coerceAtLeast(0.0)
            }
        }

        fun recordSpend(tokens: Long = 0L, costUsd: Double = 0.0) {
            synchronized(lock) {
                if (tokens > 0L) spentTokens += tokens
                if (costUsd > 0.0) spentCostUsd += costUsd
            }
        }

        /**
         * Atomik olarak istenen tüm dosyalar için kilit edinmeyi dener (sıralı anahtar sırası ile AB-BA kilitlenmesini önler).
         * Çakışma varsa kısmi kilit almaz, çakışan dosyaları ve mevcut sahiplerini bildirir.
         */
        fun tryAcquireFileLocks(workerId: WorkerId, files: Collection<String>): LockAcquireDecision {
            val cleanWorker = workerId.trim().ifBlank { "worker" }
            val normalized = files.map(::normalizeLedgerPath).filter { it.isNotBlank() }.distinct().sorted()
            if (normalized.isEmpty()) {
                return LockAcquireDecision(cleanWorker, emptyList(), true, emptyList(), emptyMap())
            }
            synchronized(lock) {
                val conflicts = ArrayList<String>()
                val holders = LinkedHashMap<String, WorkerId>()
                for (path in normalized) {
                    val holder = fileLocksMap[path]
                    if (holder != null && holder != cleanWorker) {
                        conflicts += path
                        holders[path] = holder
                    }
                }
                if (conflicts.isNotEmpty()) {
                    lockConflictCounter.incrementAndGet()
                    return LockAcquireDecision(cleanWorker, normalized, false, conflicts, holders)
                }
                for (path in normalized) {
                    fileLocksMap[path] = cleanWorker
                }
                return LockAcquireDecision(cleanWorker, normalized, true, emptyList(), emptyMap())
            }
        }

        fun releaseFileLocks(workerId: WorkerId) {
            val cleanWorker = workerId.trim().ifBlank { "worker" }
            val waitersToWake: List<CompletableDeferred<Unit>>
            synchronized(lock) {
                val it = fileLocksMap.entries.iterator()
                var changed = false
                while (it.hasNext()) {
                    if (it.next().value == cleanWorker) {
                        it.remove()
                        changed = true
                    }
                }
                waitersToWake = if (changed && waitQueue.isNotEmpty()) {
                    waitQueue.toList().also { waitQueue.clear() }
                } else emptyList()
            }
            waitersToWake.forEach { it.complete(Unit) }
        }

        fun releaseFiles(workerId: WorkerId, files: Collection<String>) {
            val cleanWorker = workerId.trim().ifBlank { "worker" }
            val normalized = files.map(::normalizeLedgerPath).filter { it.isNotBlank() }.toSet()
            if (normalized.isEmpty()) return
            val waitersToWake: List<CompletableDeferred<Unit>>
            synchronized(lock) {
                var changed = false
                for (path in normalized) {
                    if (fileLocksMap[path] == cleanWorker) {
                        fileLocksMap.remove(path)
                        changed = true
                    }
                }
                waitersToWake = if (changed && waitQueue.isNotEmpty()) {
                    waitQueue.toList().also { waitQueue.clear() }
                } else emptyList()
            }
            waitersToWake.forEach { it.complete(Unit) }
        }

        /**
         * Dosya çakışması olmayan işçilerin paralel çalışmasına izin verirken aynı dosyaya yazmak isteyen
         * görevleri yarış durumuna yol açmadan otomatik olarak sıraya (serial) alır.
         */
        suspend fun <R> withFileLocks(
            workerId: WorkerId,
            files: Collection<String>,
            block: suspend () -> R,
        ): R {
            val cleanWorker = workerId.trim().ifBlank { "worker" }
            val normalized = files.map(::normalizeLedgerPath).filter { it.isNotBlank() }.distinct().sorted()
            if (normalized.isEmpty()) return block()

            var countedConflict = false
            while (true) {
                var waiter: CompletableDeferred<Unit>? = null
                synchronized(lock) {
                    val hasConflict = normalized.any { path ->
                        val holder = fileLocksMap[path]
                        holder != null && holder != cleanWorker
                    }
                    if (!hasConflict) {
                        for (path in normalized) {
                            fileLocksMap[path] = cleanWorker
                        }
                    } else {
                        if (!countedConflict) {
                            lockConflictCounter.incrementAndGet()
                            countedConflict = true
                        }
                        waiter = CompletableDeferred<Unit>().also { waitQueue.addLast(it) }
                    }
                }
                if (waiter == null) break
                try {
                    waiter!!.await()
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    synchronized(lock) { waitQueue.remove(waiter) }
                    throw ce
                } catch (t: Throwable) {
                    if (t is kotlinx.coroutines.CancellationException) throw t
                    synchronized(lock) { waitQueue.remove(waiter) }
                    throw t
                }
            }

            return try {
                block()
            } finally {
                releaseFiles(cleanWorker, normalized)
            }
        }

        /**
         * Alt görevleri `L1 fileLocks` tablosuna göre çakışmasız dalgalara böler.
         * Aynı dosyaya dokunan görevler otomatik olarak ardışık dalgalara (serial) ayrılır.
         */
        fun <T> scheduleWaves(
            tasks: List<T>,
            workerIdOf: (T) -> WorkerId,
            filesOf: (T) -> Collection<String>,
            maxParallel: Int = 3,
        ): WaveSchedule<T> {
            if (tasks.isEmpty()) return WaveSchedule(emptyList(), emptyList())
            val cap = maxParallel.coerceIn(1, 3)
            val remaining = tasks.toMutableList()
            val waves = ArrayList<List<T>>()
            val conflicts = LinkedHashSet<String>()

            val currentlyHeld: Map<String, WorkerId> = synchronized(lock) { LinkedHashMap(fileLocksMap) }

            while (remaining.isNotEmpty()) {
                val wave = ArrayList<T>()
                val claimedInWave = HashSet<String>()
                val iterator = remaining.iterator()
                while (iterator.hasNext() && wave.size < cap) {
                    val candidate = iterator.next()
                    val candidateWorker = workerIdOf(candidate).trim().ifBlank { "worker" }
                    val normFiles = filesOf(candidate).map(::normalizeLedgerPath).filter { it.isNotBlank() }.distinct()
                    val heldConflict = normFiles.filter { p ->
                        val h = currentlyHeld[p]
                        h != null && h != candidateWorker
                    }
                    val waveConflict = normFiles.filter { it in claimedInWave }
                    if (wave.isEmpty() && heldConflict.isEmpty()) {
                        wave += candidate
                        claimedInWave += normFiles
                        iterator.remove()
                    } else if (heldConflict.isEmpty() && waveConflict.isEmpty()) {
                        wave += candidate
                        claimedInWave += normFiles
                        iterator.remove()
                    } else {
                        conflicts += (heldConflict + waveConflict)
                    }
                }
                if (wave.isEmpty()) {
                    wave += remaining.removeAt(0)
                }
                waves += wave
            }
            return WaveSchedule(waves = waves, serializedConflicts = conflicts.toList())
        }

        suspend fun <T, R> executeLockGuardedTasks(
            tasks: List<T>,
            workerIdOf: (T) -> WorkerId,
            filesOf: (T) -> Collection<String>,
            maxParallel: Int = 3,
            runTask: suspend (T) -> R,
        ): List<R> {
            if (tasks.isEmpty()) return emptyList()
            if (tasks.size == 1 || maxParallel <= 1) {
                return tasks.map { task ->
                    withFileLocks(workerIdOf(task), filesOf(task)) {
                        runTask(task)
                    }
                }
            }
            val indexed = tasks.mapIndexed { idx, value -> idx to value }
            val schedule = scheduleWaves(
                tasks = indexed,
                workerIdOf = { workerIdOf(it.second) },
                filesOf = { filesOf(it.second) },
                maxParallel = maxParallel,
            )
            val results = arrayOfNulls<Any?>(tasks.size)
            for (wave in schedule.waves) {
                if (wave.size == 1) {
                    val (idx, task) = wave[0]
                    results[idx] = withFileLocks(workerIdOf(task), filesOf(task)) {
                        runTask(task)
                    }
                } else {
                    val waveOut = coroutineScope {
                        wave.map { (idx, task) ->
                            async {
                                val out = withFileLocks(workerIdOf(task), filesOf(task)) {
                                    runTask(task)
                                }
                                idx to out
                            }
                        }.awaitAll()
                    }
                    for ((idx, out) in waveOut) {
                        results[idx] = out
                    }
                }
            }
            @Suppress("UNCHECKED_CAST")
            return results.map { it as R }
        }

        fun snapshot(): LedgerSnapshot = synchronized(lock) {
            LedgerSnapshot(
                activeModifiedFiles = LinkedHashSet(modifiedFilesSet),
                symbolContracts = LinkedHashMap(contractsMap),
                lastGradleExitCode = gradleExitCodeState,
                failedTestNames = failedTestsSet.toList(),
                fileLocks = LinkedHashMap(fileLocksMap),
                remainingTokenBudget = (maxTokenBudget - spentTokens).coerceAtLeast(0L),
                remainingCostUsd = (maxCostBudgetUsd - spentCostUsd).coerceAtLeast(0.0),
                lockConflictCount = lockConflictCounter.get(),
            )
        }

        /**
         * KV-Cache / Hiperçark önek yayını için bayt seviyesinde deterministik L1 sözleşme özeti üretir.
         * Zaman damgası veya rastgele kimlik içermez.
         */
        fun renderDeterministicContractSummary(includeActiveLocks: Boolean = false): String {
            val snap = snapshot()
            return buildString {
                append("[L1 WHEEL STATE LEDGER — KESİN SÖZLEŞME ÖZETİ]\n")
                append("Aktif Değiştirilen Dosyalar: ")
                append(if (snap.activeModifiedFiles.isEmpty()) "(yok)" else snap.activeModifiedFiles.joinToString(", "))
                append('\n')
                append("Sembol/Arayüz Sözleşmeleri:")
                if (snap.symbolContracts.isEmpty()) {
                    append(" (yok)\n")
                } else {
                    append('\n')
                    for ((_, entry) in snap.symbolContracts) {
                        append("- ").append(entry.symbol).append(": ").append(entry.signature)
                        if (entry.ownerFile.isNotBlank()) {
                            append(" [").append(entry.ownerFile).append(']')
                        }
                        append('\n')
                    }
                }
                append("Son Gradle Çıkış Kodu: ")
                append(snap.lastGradleExitCode?.toString() ?: "çalışmadı")
                append(" | Başarısız Testler: ")
                append(if (snap.failedTestNames.isEmpty()) "(yok)" else snap.failedTestNames.joinToString(", "))
                append('\n')
                if (includeActiveLocks) {
                    append("Dosya Kilitleri: ")
                    append(
                        if (snap.fileLocks.isEmpty()) "(boş)"
                        else snap.fileLocks.entries.joinToString(", ") { "${it.key}=${it.value}" },
                    )
                    append('\n')
                }
                append("Kalan Bütçe: token=")
                append(snap.remainingTokenBudget)
                append(" · maliyetUsd=")
                append(String.format(Locale.US, "%.4f", snap.remainingCostUsd))
                val npuHints = synchronized(lock) { npuSemanticHintsSummary }
                if (npuHints.isNotBlank()) {
                    append('\n')
                    append("NPU Semantik İpuçları (EmbeddingGemma 2): ")
                    append(npuHints)
                }
            }
        }

        fun reset() {
            val waitersToWake: List<CompletableDeferred<Unit>>
            synchronized(lock) {
                modifiedFilesSet.clear()
                contractsMap.clear()
                failedTestsSet.clear()
                fileLocksMap.clear()
                gradleExitCodeState = null
                npuSemanticHintsSummary = ""
                maxTokenBudget = DEFAULT_TOKEN_BUDGET
                spentTokens = 0L
                maxCostBudgetUsd = DEFAULT_COST_BUDGET_USD
                spentCostUsd = 0.0
                lockConflictCounter.set(0)
                waitersToWake = if (waitQueue.isNotEmpty()) {
                    waitQueue.toList().also { waitQueue.clear() }
                } else emptyList()
            }
            waitersToWake.forEach { it.complete(Unit) }
        }
    }

    val ledger = WheelStateLedger()

    data class MemoryPage(
        val pageId: Int,
        val toolName: String,
        val sourceLabel: String,
        val fullContent: String,
        val lineCount: Int,
        val charCount: Int,
        val turnIndex: Int,
        val vector: FloatArray? = null,
        val createdAtMs: Long = System.currentTimeMillis(),
    ) {
        /** 1 satırlık L1 işaretçisi (< 140 karakter; `HistoryPruner.OLD_TOOL_RESULT_CHARS` altında). */
        fun pointerLine(): String =
            "[SAYFA #$pageId | $sourceLabel | $lineCount satır · read_memory_page($pageId) ile geri getir]"

        fun searchableText(): String = buildString {
            append(toolName).append(' ').append(sourceLabel).append(' ')
            append(fullContent.take(6_000))
        }
    }

    data class EvictionReport(
        val pagedCount: Int,
        val savedChars: Int,
        val pageIds: List<Int>,
    ) {
        val savedTokensEstimate: Int
            get() = savedChars / 4
    }

    data class PageSearchHit(
        val page: MemoryPage,
        val score: Double,
        val cosineScore: Double?,
        val snippet: String,
        val signals: List<String>,
    )

    data class MmuStats(
        val totalPages: Int,
        val totalSavedChars: Int,
        val recallHits: Int,
        val searchCalls: Int,
        val activeFileLocks: Int = 0,
        val lockConflicts: Int = 0,
        val trackedContracts: Int = 0,
        val modifiedFilesCount: Int = 0,
    )

    private val pages = ConcurrentHashMap<Int, MemoryPage>()
    private val nextPageId = AtomicInteger(1)
    private val savedCharsTotal = AtomicLong(0L)
    private val recallHitsCounter = AtomicInteger(0)
    private val searchCallsCounter = AtomicInteger(0)

    /**
     * Sıkıştırma sınırında uygun araç çıktılarını senkron olarak L2 havuzuna aktarır.
     * Son [keepRecentTurns] (3) turdaki veya `<= minChars` (`1.200` krk) çıktılar L1'de tam kalır.
     */
    fun evictEligibleToL2(
        history: MutableList<ChatMessage>,
        keepRecentTurns: Int = DEFAULT_L1_RECENT_TURNS,
        minChars: Int = DEFAULT_EVICT_MIN_CHARS,
        upToExclusive: Int = history.size,
    ): EvictionReport {
        if (history.isEmpty()) return EvictionReport(0, 0, emptyList())
        val limit = upToExclusive.coerceIn(0, history.size)
        if (limit == 0) return EvictionReport(0, 0, emptyList())

        val keep = keepRecentTurns.coerceAtLeast(1)
        val turns = assignTurns(history)
        val maxToolTurn = history.indices
            .filter { history[it] is ChatMessage.ToolResult }
            .maxOfOrNull { turns[it] } ?: 0
        if (maxToolTurn == 0) return EvictionReport(0, 0, emptyList())

        val minProtectedTurn = maxToolTurn - keep + 1
        var paged = 0
        var saved = 0
        val ids = ArrayList<Int>()

        for (i in 0 until limit) {
            val m = history[i] as? ChatMessage.ToolResult ?: continue
            if (turns[i] >= minProtectedTurn) continue
            val content = m.content
            if (content.length <= minChars) continue
            if (content.startsWith(POINTER_PREFIX)) continue

            val pageId = nextPageId.getAndIncrement()
            val lines = if (content.isEmpty()) 0 else content.count { it == '\n' } + 1
            val label = extractSourceLabel(m.name, content)
            val page = MemoryPage(
                pageId = pageId,
                toolName = m.name,
                sourceLabel = label,
                fullContent = content,
                lineCount = lines,
                charCount = content.length,
                turnIndex = turns[i],
                vector = null,
                createdAtMs = clockMs(),
            )
            val pointer = page.pointerLine()
            if (pointer.length >= content.length) continue

            pages[pageId] = page
            history[i] = m.copy(content = pointer)
            val delta = content.length - pointer.length
            saved += delta
            paged++
            ids += pageId
        }
        if (saved > 0) savedCharsTotal.addAndGet(saved.toLong())
        if (saved > 0) impactTelemetry?.recordL2Paging(saved)
        return EvictionReport(pagedCount = paged, savedChars = saved, pageIds = ids)
    }

    /** L2 havuzuna aktarılan sayfaları cihaz-içi `768-dim` vektörle de indeksler (asenkron). */
    suspend fun evictEligibleToL2Async(
        history: MutableList<ChatMessage>,
        keepRecentTurns: Int = DEFAULT_L1_RECENT_TURNS,
        minChars: Int = DEFAULT_EVICT_MIN_CHARS,
        upToExclusive: Int = history.size,
    ): EvictionReport {
        val report = evictEligibleToL2(history, keepRecentTurns, minChars, upToExclusive)
        for (pid in report.pageIds) {
            val page = pages[pid] ?: continue
            val vec = embedTextInternal(
                text = page.searchableText(),
                role = EmbeddingRole.DOCUMENT,
                title = page.sourceLabel,
            )
            if (vec != null) {
                pages[pid] = page.copy(vector = vec)
            }
        }
        return report
    }

    fun getPage(pageId: Int): MemoryPage? = pages[pageId]

    /** `read_memory_page(page_id)` aracı tarafından çağrılır; kayıpsız tam metni döndürür. */
    fun readMemoryPage(pageId: Int, startLine: Int? = null, endLine: Int? = null): String {
        val page = pages[pageId]
        if (page == null) {
            val available = pages.keys.sorted().take(20)
            return if (available.isEmpty()) {
                "SAYFA #$pageId bulunamadı (L2 sayfa havuzu boş)."
            } else {
                "SAYFA #$pageId bulunamadı. Mevcut sayfalar: ${available.joinToString(", ") { "#$it" }}"
            }
        }
        recallHitsCounter.incrementAndGet()
        if (startLine == null && endLine == null) {
            return "[SAYFA #${page.pageId} | ${page.sourceLabel} | ${page.lineCount} satır]\n${page.fullContent}"
        }
        val lines = page.fullContent.split('\n')
        val from = ((startLine ?: 1) - 1).coerceIn(0, (lines.size - 1).coerceAtLeast(0))
        val to = ((endLine ?: lines.size) - 1).coerceIn(from, (lines.size - 1).coerceAtLeast(0))
        val slice = lines.subList(from, to + 1).mapIndexed { idx, line -> "${from + idx + 1}: $line" }.joinToString("\n")
        return "[SAYFA #${page.pageId} | ${page.sourceLabel} | satır ${from + 1}-${to + 1}/${lines.size}]\n$slice"
    }

    /** `search_memory_pages(query, top_k)` — `768-dim` vektör + BM25 RRF ile L2 sayfalarını arar. */
    suspend fun searchMemoryPages(query: String, topK: Int = 3): List<PageSearchHit> {
        val t0 = System.nanoTime()
        searchCallsCounter.incrementAndGet()
        val snapshot = pages.values.sortedBy { it.pageId }
        if (snapshot.isEmpty() || topK <= 0) {
            impactTelemetry?.recordOperationLatency((System.nanoTime() - t0) / 1_000_000L)
            return emptyList()
        }

        val cleanQuery = query.trim()
        val qVec = if (cleanQuery.isNotBlank()) {
            embedTextInternal(cleanQuery, EmbeddingRole.QUERY, null)
        } else null

        if (qVec != null) {
            for (p in snapshot) {
                if (p.vector == null) {
                    val vec = embedTextInternal(p.searchableText(), EmbeddingRole.DOCUMENT, p.sourceLabel)
                    if (vec != null) {
                        pages[p.pageId] = p.copy(vector = vec)
                    }
                }
            }
        }

        val current = pages.values.sortedBy { it.pageId }
        val cosById = HashMap<Int, Double>()
        if (qVec != null && qVec.isNotEmpty()) {
            for (p in current) {
                val pv = p.vector ?: continue
                if (pv.size != qVec.size) continue
                val cos = CoreEmbeddingBackend.cosine(qVec, pv)
                if (cos > 0.0) cosById[p.pageId] = cos
            }
        }
        val vectorRanking = current
            .filter { (cosById[it.pageId] ?: 0.0) > 0.0 }
            .sortedByDescending { cosById[it.pageId] ?: 0.0 }
            .map { it.pageId }

        val qTokens = HybridTokenizer.tokens(cleanQuery)
        val lexicalRanking = if (qTokens.isEmpty()) {
            emptyList()
        } else {
            val scorer = Bm25Scorer(current.map { HybridTokenizer.tokens(it.searchableText()) })
            val scores = scorer.scores(qTokens)
            current.indices
                .filter { scores[it] > 0.0 }
                .sortedByDescending { scores[it] }
                .map { current[it].pageId }
        }

        val fused = LinkedHashMap<Int, Double>()
        val rankings = listOf(vectorRanking, lexicalRanking).filter { it.isNotEmpty() }
        if (rankings.isNotEmpty()) {
            for (rankList in rankings) {
                for ((idx, id) in rankList.withIndex()) {
                    fused[id] = (fused[id] ?: 0.0) + 1.0 / (RRF_K + idx + 1)
                }
            }
        } else {
            current.sortedByDescending { it.pageId }.forEachIndexed { idx, p ->
                fused[p.pageId] = 1.0 / (RRF_K + idx + 1)
            }
        }

        val byId = current.associateBy { it.pageId }
        return fused.entries
            .sortedByDescending { it.value }
            .take(topK)
            .mapNotNull { (id, score) ->
                val page = byId[id] ?: return@mapNotNull null
                val signals = buildList {
                    if (id in vectorRanking) add("vektor")
                    if (id in lexicalRanking) add("bm25")
                    if (isEmpty()) add("zaman")
                }
                PageSearchHit(
                    page = page,
                    score = score,
                    cosineScore = cosById[id],
                    snippet = buildSnippet(page.fullContent, qTokens),
                    signals = signals,
                )
            }.also {
                impactTelemetry?.recordOperationLatency((System.nanoTime() - t0) / 1_000_000L)
            }
    }

    suspend fun searchMemoryPagesFormatted(query: String, topK: Int = 3): String {
        val hits = searchMemoryPages(query, topK)
        if (hits.isEmpty()) return "L2 bellek havuzunda eşleşen sayfa bulunamadı."
        return buildString {
            appendLine("[L2 NPU BELLEK ARAMA SONUÇLARI (${hits.size})]")
            for (hit in hits) {
                val sigLabel = hit.signals.joinToString("+")
                appendLine(
                    "- ${hit.page.pointerLine()} (sinyal=$sigLabel, skor=${String.format(java.util.Locale.US, "%.3f", hit.score)})\n  Özet: ${hit.snippet}",
                )
            }
        }.trim()
    }

    /**
     * Mimari/sözleşme kök nedenini kayıpsız biçimde NPU `L2` sayfa havuzuna indeksler.
     * `L2` yalnızca anlamsal geri çağırma içindir; kesin L1 gerçeklerini asla ezmez.
     */
    suspend fun indexArchitecturalFailureToL2(
        sourceLabel: String,
        rootCauseContent: String,
        affectedFiles: List<String> = emptyList(),
        turnIndex: Int = 0,
    ): MemoryPage {
        val pageId = nextPageId.getAndIncrement()
        val cleanContent = rootCauseContent.trim()
        val labelHint = sourceLabel.trim().ifBlank { affectedFiles.firstOrNull().orEmpty().ifBlank { "failure_chord" } }
        val label = extractSourceLabel("failure_chord", "$labelHint ${affectedFiles.joinToString(" ")}")
        val lines = if (cleanContent.isEmpty()) 0 else cleanContent.count { it == '\n' } + 1
        val page = MemoryPage(
            pageId = pageId,
            toolName = "failure_chord",
            sourceLabel = label,
            fullContent = cleanContent,
            lineCount = lines,
            charCount = cleanContent.length,
            turnIndex = turnIndex,
            vector = null,
            createdAtMs = clockMs(),
        )
        val vec = embedTextInternal(
            text = buildString {
                append(page.searchableText())
                if (affectedFiles.isNotEmpty()) append(' ').append(affectedFiles.joinToString(" "))
            },
            role = EmbeddingRole.DOCUMENT,
            title = label,
        )
        val stored = if (vec != null) page.copy(vector = vec) else page
        pages[pageId] = stored
        return stored
    }

    /**
     * Çift Merkezli Geri Çağırma:
     * 1. L1 deterministik sözleşme/dosya/Gradle/kilit defterini kesin gerçek olarak okur.
     * 2. L2 NPU bellek havuzunda anlamsal benzerlik araması yapar; L1 ile çakışan dosya/sembollerde
     *    `l1_otorite_altinda` işaretini iliştirir — L2 vektör tahmini kesin L1 gerçeğini asla ezemez.
     */
    suspend fun recallDualHub(query: String, topK: Int = 3): AuthoritativeRecallResult {
        val l1 = ledger.snapshot()
        val l1Summary = ledger.renderDeterministicContractSummary(includeActiveLocks = true)
        val rawHits = searchMemoryPages(query, topK)
        val annotatedHits = rawHits.map { hit ->
            val touchesAuthoritativeL1 = l1.activeModifiedFiles.any { f ->
                val leaf = f.substringAfterLast('/')
                hit.page.sourceLabel.contains(leaf, ignoreCase = true) ||
                    hit.page.fullContent.contains(f, ignoreCase = true)
            } || l1.symbolContracts.keys.any { sym ->
                sym.isNotBlank() && hit.page.fullContent.contains(sym)
            }
            if (touchesAuthoritativeL1 && "l1_otorite_altinda" !in hit.signals) {
                hit.copy(signals = hit.signals + "l1_otorite_altinda")
            } else {
                hit
            }
        }
        return AuthoritativeRecallResult(
            l1Snapshot = l1,
            l1DeterministicSummary = l1Summary,
            l2SemanticHits = annotatedHits,
        )
    }

    fun stats(): MmuStats {
        val snap = ledger.snapshot()
        return MmuStats(
            totalPages = pages.size,
            totalSavedChars = savedCharsTotal.get().toInt().coerceAtLeast(0),
            recallHits = recallHitsCounter.get(),
            searchCalls = searchCallsCounter.get(),
            activeFileLocks = snap.fileLocks.size,
            lockConflicts = snap.lockConflictCount,
            trackedContracts = snap.symbolContracts.size,
            modifiedFilesCount = snap.activeModifiedFiles.size,
        )
    }

    fun clear() {
        pages.clear()
        nextPageId.set(1)
        savedCharsTotal.set(0L)
        recallHitsCounter.set(0)
        searchCallsCounter.set(0)
        ledger.reset()
    }

    private fun assignTurns(messages: List<ChatMessage>): IntArray {
        val turns = IntArray(messages.size)
        var turn = 0
        var turnSawToolResult = false
        for (i in messages.indices) {
            when (val m = messages[i]) {
                is ChatMessage.User -> {
                    turn++
                    turnSawToolResult = false
                }
                is ChatMessage.Assistant -> {
                    if (turn == 0 || (turnSawToolResult && m.toolCalls.isNotEmpty())) {
                        turn++
                        turnSawToolResult = false
                    }
                }
                is ChatMessage.ToolResult -> {
                    if (turn == 0) turn = 1
                    turnSawToolResult = true
                }
                else -> Unit
            }
            turns[i] = turn
        }
        return turns
    }

    private fun extractSourceLabel(toolName: String, content: String): String {
        val head = content.take(1_024)
        val path = FILE_PATH_REGEX.find(head)?.value?.trim()
        val raw = when {
            !path.isNullOrBlank() && path.contains('.') -> path
            else -> toolName.trim().ifBlank { "tool" }
        }
        return if (raw.length <= MAX_LABEL_CHARS) raw else "…" + raw.takeLast(MAX_LABEL_CHARS - 1)
    }

    private fun buildSnippet(content: String, qTokens: List<String>): String {
        val lines = content.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.toList()
        if (lines.isEmpty()) return ""
        val hit = if (qTokens.isNotEmpty()) {
            lines.firstOrNull { line ->
                val folded = HybridTokenizer.fold(line)
                qTokens.any { tok -> tok.length >= 2 && folded.contains(tok) }
            }
        } else null
        return (hit ?: lines.first()).take(180)
    }

    private suspend fun embedTextInternal(
        text: String,
        role: EmbeddingRole,
        title: String?,
    ): FloatArray? {
        val clean = text.trim()
        if (clean.isEmpty()) return null
        val overrideFn = embedderOverride
        val vec: FloatArray? = if (overrideFn != null) {
            runCatching { overrideFn(clean, role, title) }.getOrNull()?.takeIf { it.isNotEmpty() }
        } else {
            val mgr = embeddingManager
            if (mgr == null) {
                null
            } else {
                runCatching {
                    val res = mgr.embedCoreText(clean, role = role, documentTitle = title) ?: return@runCatching null
                    if (res.vector.size >= targetDim && targetDim > 0) {
                        CoreEmbeddingBackend.normalizeMatryoshka(res.vector, targetDim)
                    } else {
                        res.vector
                    }
                }.getOrNull()
            }
        }
        if (vec != null && vec.isNotEmpty()) impactTelemetry?.recordEmbeddings(1)
        return vec
    }

    companion object {
        const val DEFAULT_L1_RECENT_TURNS = 3
        const val DEFAULT_EVICT_MIN_CHARS = 1_200
        const val DEFAULT_TOKEN_BUDGET = 200_000L
        const val DEFAULT_COST_BUDGET_USD = 5.0
        const val MAX_NPU_HINTS_CHARS = 4_000
        const val POINTER_PREFIX = "[SAYFA #"
        private const val MAX_LABEL_CHARS = 44
        private const val RRF_K = 60
        private val FILE_PATH_REGEX = Regex("""[A-Za-z0-9_./-]+\.[A-Za-z0-9]{1,8}""")
        private val CONTRACT_SYMBOL_REGEX = Regex("""\b(?:fun|def|func|data\s+class|enum\s+class|class|interface|object)\s+([A-Za-z_][A-Za-z0-9_]*)""")
        private val GRADLE_TEST_FAIL_REGEX = Regex("""([A-Za-z0-9_.$]+)\s*>\s*([A-Za-z0-9_ .()#]+)\s+FAILED""")
        private val SHORT_FAIL_REGEX = Regex("""FAIL:\s*([^\s]+)""")

        fun normalizeLedgerPath(raw: String): String =
            raw.trim().replace('\\', '/').removePrefix("./").removePrefix("/")

        fun parseFailedTests(rawOutput: String): List<String> {
            val found = LinkedHashSet<String>()
            GRADLE_TEST_FAIL_REGEX.findAll(rawOutput).forEach { m ->
                found += "${m.groupValues[1].trim()} > ${m.groupValues[2].trim()}"
            }
            SHORT_FAIL_REGEX.findAll(rawOutput).forEach { m ->
                found += m.groupValues[1].trim()
            }
            return found.toList()
        }
    }
}
