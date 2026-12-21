package com.suarez.coder.agent

import com.suarez.coder.llm.GeminiClient
import com.suarez.coder.llm.LlmException
import com.suarez.coder.policy.HarnessThresholds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Canlı kronometre ve kalıcı süre özeti biçimleyicileri.
 * Saf, deterministik ve saat-agnostik işlevler içerir.
 */
object DurationFormatter {
    /** Canlı kronometre biçimi: `02:14` (60 dk+ için `1:02:14`). */
    fun formatLiveClock(elapsedMs: Long): String {
        val totalSec = (elapsedMs.coerceAtLeast(0L)) / 1000L
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }

    /** Kalıcı kısa Türkçe süre biçimi: `48 sn`, `1 dk 42 sn`, `1 sa 5 dk`. */
    fun formatDurationTr(elapsedMs: Long): String {
        val totalSec = (elapsedMs.coerceAtLeast(0L)) / 1000L
        if (totalSec < 60L) return "$totalSec sn"
        if (totalSec < 3600L) {
            val mins = totalSec / 60L
            val secs = totalSec % 60L
            return if (secs == 0L) "$mins dk" else "$mins dk $secs sn"
        }
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        return if (mins == 0L) "$hours sa" else "$hours sa $mins dk"
    }

    /** Göreli son ilerleme metni: `12 sn önce`, `2 dk 5 sn önce`. */
    fun formatSinceTr(idleMs: Long): String = "${formatDurationTr(idleMs)} önce"
}

/**
 * Seviye 1 kesici: akış veya araç çağrısı [idleMs] boyunca yeni token/bayt üretmediğinde fırlatılır.
 * Mesaj içinde "takıldı" ve "timeout" geçer; böylece geçici ağ hatası kurtarması da tetiklenebilir.
 */
class StreamIdleTimeoutException(
    val operationName: String,
    val idleMs: Long,
    message: String,
) : LlmException(message)

/**
 * Seviye 3 kesin durdurma: üst üste 6 dakika gerçek ilerleme yoksa temiz işi koruyup güvenli durdurur.
 */
class WatchdogStagnationException(
    val summary3Lines: String,
    val stagnantMs: Long,
) : StopException(summary3Lines)

/**
 * 3 Seviyeli İlerleme Bazlı Watchdog:
 * - Seviye 1 (60 sn Ağ/Stream Kesici): Herhangi bir LLM akışı veya araç çağrısı 60 sn yeni token/bayt
 *   üretmezse isteği anında iptal eder ve 1 kez temiz soketle yeniden dener.
 * - Seviye 2 (3 dk İlerleme Kalp Atışı — `lastMeaningfulProgressMs`): Son 3 dakikada yeni bir dosya değişikliği,
 *   geçilen test veya farklı bir aşama yoksa Kilitli Mimar'a (`architectModel`) cerrahi kurtarma devri önerir.
 * - Seviye 3 (6 dk İlerlemesiz Kesin Durdurma): Sağlıklı uzun görevlerde ASLA toplam süre tavanı uygulamaz;
 *   ancak Mimar devri dahil üst üste 6 dk gerçek ilerleme yoksa temiz işi koruyup 3 satırlık kök nedenle durdurur.
 *   Seviye 2 Mimar devri tetiklendiğinde Seviye 3'e tek seferlik +180 sn ([ARCHITECT_HANDOFF_GRACE_MS]) nefes payı
 *   eklenir; böylece Kilitli Mimar ilk uzun `github_write_files` / öz-denetim turunu tamamlayabilir.
 */
class ExecutionWatchdog(
    val streamIdleTimeoutMs: Long = STREAM_IDLE_TIMEOUT_MS,
    val maxCleanSocketRetries: Int = MAX_CLEAN_SOCKET_RETRIES,
    val architectHandoffMs: Long = PROGRESS_ARCHITECT_HANDOFF_MS,
    val hardStopStagnationMs: Long = STAGNATION_HARD_STOP_MS,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val onProgressUpdated: ((Long) -> Unit)? = null,
    /** Per-job policy. The VPS runner passes its job's thresholds; `callLlmMessages` reads the sticky pin from here. */
    val thresholds: HarnessThresholds = HarnessThresholds.DEFAULT,
    /** One-time grace added to the hard stop after an architect handoff (see [ARCHITECT_HANDOFF_GRACE_MS]). */
    val architectGraceMs: Long = thresholds.watchdogArchitectGraceMs,
) {
    companion object {
        const val STREAM_IDLE_TIMEOUT_MS = 60_000L
        val HEAVY_TOOL_IDLE_TIMEOUT_MS = HarnessThresholds.DEFAULT.watchdogHeavyToolIdleMs
        const val MAX_CLEAN_SOCKET_RETRIES = 1
        const val PROGRESS_ARCHITECT_HANDOFF_MS = 180_000L
        const val STAGNATION_HARD_STOP_MS = 360_000L

        /** VPS uzun Gradle/shell koşuları için Seviye 3 ilerlemesiz kesin durdurma eşiği (15 dk). */
        val VPS_STAGNATION_HARD_STOP_MS = HarnessThresholds.DEFAULT.watchdogHardStopMs

        private val VERIFICATION_SHELL_CMD_REGEX =
            Regex(
                """(?:^|[\s;&|()])(?:(?:\./)?gradlew|ktlint|actionlint|pytest)\b|(?:^|[\s;&|()])npm\s+(?:run\s+)?test\b""",
                RegexOption.IGNORE_CASE,
            )

        /** True when [command] runs a test/lint/build verification tool inside `run_shell`. */
        fun isVerificationShellCommand(command: String): Boolean = VERIFICATION_SHELL_CMD_REGEX.containsMatchIn(command)

        private val GRADLE_NOISE_TASK_REGEX = Regex(
            """^>?\s*Task\s+:?\S*\s+(?:UP-TO-DATE|SKIPPED|NO-SOURCE|FROM-CACHE)\b""",
            RegexOption.IGNORE_CASE,
        )

        private fun isGradleNoiseLine(line: String): Boolean {
            val t = line.trim()
            if (GRADLE_NOISE_TASK_REGEX.containsMatchIn(t)) return true
            val lower = t.lowercase(Locale.US)
            return lower.startsWith("to honour the jvm settings") ||
                lower.startsWith("daemon will be stopped") ||
                lower.startsWith("deprecated gradle features") ||
                lower.startsWith("you can use '--warning-mode all'") ||
                lower.startsWith("for more on this, please refer to https://docs.gradle.org") ||
                lower.startsWith("> configure project")
        }

        /**
         * Çok satırlı Gradle/shell hata çıktısından `> Task ... UP-TO-DATE` / `SKIPPED` gürültüsünü
         * eleyip gerçek kök neden satırlarını (`e: file://`, `AssertionError`, `Exception`, `FAILED`) çıkarır.
         */
        fun extractRootCauseLine(raw: String, maxChars: Int = 200): String {
            if (raw.isBlank() || maxChars <= 0) return ""
            val lines = raw.lineSequence()
                .map { it.trim().replace(Regex("\\s+"), " ") }
                .filter { it.isNotBlank() }
                .toList()
            if (lines.isEmpty()) return ""
            if (lines.size == 1 && !isGradleNoiseLine(lines[0])) {
                return lines[0].take(maxChars)
            }
            val nonNoise = lines.filterNot(::isGradleNoiseLine)
            val candidates = nonNoise.ifEmpty { lines }
            val tier1 = candidates.filter { line ->
                val l = line.lowercase(Locale.US)
                line.startsWith("e:") ||
                    line.contains("e: ") ||
                    line.contains("AssertionError") ||
                    (line.contains("Exception") && !l.startsWith("failure: build failed with an exception"))
            }
            val tier2 = candidates.filter { line ->
                val l = line.lowercase(Locale.US)
                line.contains("FAILED") || l.contains("error:")
            }
            val tier3 = candidates.filter { line ->
                val l = line.lowercase(Locale.US)
                line.contains("FAILURE:") || l.contains("what went wrong:")
            }
            val ordered = (tier1 + tier2 + tier3).distinct()
            val chosen = if (ordered.isNotEmpty()) ordered else candidates
            val sb = StringBuilder()
            for (line in chosen) {
                val sep = if (sb.isEmpty()) "" else " | "
                val nextLen = sb.length + sep.length + line.length
                if (nextLen <= maxChars) {
                    sb.append(sep).append(line)
                } else {
                    if (sb.isEmpty()) sb.append(line.take(maxChars))
                    break
                }
            }
            return sb.toString()
        }

        /** Seviye 2 Mimar devri sonrası Seviye 3 kesin durdurma için tek seferlik nefes payı (+3 dk). */
        val ARCHITECT_HANDOFF_GRACE_MS = HarnessThresholds.DEFAULT.watchdogArchitectGraceMs

        private val HEAVY_IDLE_TOOLS = setOf(
            "github_write_files",
            "patch_file",
            "github_apply_diff",
            "replace_lines",
            "build_apk",
            "lint",
            "ci_wait",
            "mutation_test",
            "run_cloud_tool",
            "run_gradle",
            "gradle_build",
            "gradle_test",
        )

        /**
         * LLM akışı 60 sn ([STREAM_IDLE_TIMEOUT_MS]) kalırken; `github_write_files`, `patch_file`
         * ve Gradle derleme/test araçları için 180 sn ([HEAVY_TOOL_IDLE_TIMEOUT_MS]) idle timeout döndürür.
         */
        fun idleTimeoutForTool(
            toolName: String,
            argsText: String? = null,
            heavyToolIdleMs: Long = HEAVY_TOOL_IDLE_TIMEOUT_MS,
        ): Long {
            val clean = toolName.trim().lowercase()
            if (clean in HEAVY_IDLE_TOOLS) return heavyToolIdleMs
            if (clean.contains("gradle") || clean.startsWith("build_")) return heavyToolIdleMs
            if (!argsText.isNullOrBlank() && argsText.contains("gradle", ignoreCase = true)) {
                return heavyToolIdleMs
            }
            return STREAM_IDLE_TIMEOUT_MS
        }
    }

    enum class ProgressKind {
        FILE_CHANGED,
        TEST_PASSED,
        STAGE_CHANGED,
    }

    sealed class Verdict {
        object Healthy : Verdict()
        data class HandoffToLockedArchitect(val stagnantMs: Long, val reason: String) : Verdict()
        data class HardStopStagnation(val stagnantMs: Long, val rootCause3Lines: String) : Verdict()
    }

    private class IdleBreakerCancelException(val idleMs: Long) : CancellationException("Idle timeout ($idleMs ms)")

    val startedAtMs: Long = clock()

    @Volatile
    var lastMeaningfulProgressMs: Long = startedAtMs
        private set

    @Volatile
    var lastProgressStage: String = "init"
        private set

    @Volatile
    var lastProgressDetail: String = "Oturum başladı"
        private set

    @Volatile
    var lastObservedError: String = ""
        private set

    @Volatile
    var architectHandoffTriggered: Boolean = false
        private set

    /** Mimar devriyle birlikte tek seferlik uygulanan +180 sn Seviye 3 nefes payı; ilk gerçek ilerlemede tüketilir. */
    @Volatile
    var architectGraceApplied: Boolean = false
        private set

    @Volatile
    var streamRetryCount: Int = 0
        private set

    val touchedFiles: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())
    val passedTests: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val progressLock = Any()

    @Volatile
    private var lastDistinctFailureSignature: String = ""
    private val seenExplorationKeys: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())

    /** Gerçek ilerlemeyi (`FILE_CHANGED`, `TEST_PASSED`, farklı `STAGE_CHANGED`) kaydeder ve kalp atışını günceller. */
    fun recordProgress(kind: ProgressKind, detail: String): Boolean {
        val clean = detail.trim()
        if (kind == ProgressKind.STAGE_CHANGED) {
            if (clean.isBlank() || clean == lastProgressStage) return false
            lastProgressStage = clean
        } else {
            if (kind == ProgressKind.FILE_CHANGED && clean.isNotBlank()) touchedFiles += clean
            if (kind == ProgressKind.TEST_PASSED && clean.isNotBlank()) passedTests += clean
            synchronized(progressLock) { lastDistinctFailureSignature = "" }
        }
        val now = clock()
        lastMeaningfulProgressMs = now
        // Mimar nefes payı tek seferliktir: ilk gerçek ilerlemede tüketilir, sonraki durgunlukta normal 6 dk geçerli.
        architectGraceApplied = false
        if (clean.isNotBlank()) lastProgressDetail = clean
        onProgressUpdated?.invoke(now)
        return true
    }

    /**
     * Records that the job is waiting on something outside the model, such as GitHub CI. The wait is not
     * stagnation, so it keeps the progress clock fresh; unlike [recordProgress] with [ProgressKind.STAGE_CHANGED],
     * repeating the same detail still counts, because each call means the wait is still live.
     */
    fun recordExternalWait(detail: String) {
        val now = clock()
        lastMeaningfulProgressMs = now
        val clean = detail.trim()
        if (clean.isNotBlank()) lastProgressDetail = clean
        onProgressUpdated?.invoke(now)
    }

    /**
     * Records a finished Gradle run: `exitCode == 0` marks [ProgressKind.TEST_PASSED];
     * non-zero updates [lastObservedError] and advances progress ONLY when a *new* distinct failure
     * signature appears (repeating the exact same error keeps stagnation accruing).
     */
    fun recordGradleCompletion(
        task: String,
        exitCode: Int,
        output: String,
    ): Boolean {
        val cleanTask = task.trim().ifBlank { "gradle" }
        if (exitCode == 0) {
            return recordProgress(ProgressKind.TEST_PASSED, cleanTask.take(120))
        }
        recordFailure(output)
        val signature = extractRootCauseLine(output, maxChars = 200).ifBlank { "exit=$exitCode:${cleanTask.take(60)}" }
        val isDistinct =
            synchronized(progressLock) {
                if (signature == lastDistinctFailureSignature) {
                    false
                } else {
                    lastDistinctFailureSignature = signature
                    true
                }
            }
        return if (isDistinct) {
            recordProgress(ProgressKind.STAGE_CHANGED, "verify_err:${signature.take(80)}")
        } else {
            false
        }
    }

    /**
     * Records progress for `run_shell` verification commands (`./gradlew`, `ktlint`, `actionlint`,
     * `pytest`, `npm test`) on pass (`exit=0`) or new distinct error signature; non-verification shell
     * commands never reset stagnation here.
     */
    fun recordVerificationShellResult(
        command: String,
        exitCode: Int,
        output: String,
    ): Boolean {
        if (!isVerificationShellCommand(command)) {
            if (exitCode != 0) recordFailure(output)
            return false
        }
        return recordGradleCompletion(command.trim().take(80), exitCode, output)
    }

    /**
     * Advances Watchdog heartbeat for non-duplicate file reads / ripgrep searches during active
     * exploration; repeated reads or searches never reset stagnation.
     */
    fun recordExplorationProgress(
        tool: String,
        normalizedKey: String,
        detail: String = normalizedKey,
    ): Boolean {
        val normTool = tool.trim().lowercase(Locale.US)
        val normKey = normalizedKey.trim()
        if (normTool.isBlank() || normKey.isBlank()) return false
        if (!seenExplorationKeys.add("$normTool:$normKey")) return false
        return recordProgress(ProgressKind.STAGE_CHANGED, "explore:${seenExplorationKeys.size}:$normTool:${detail.trim().take(60)}")
    }

    /** Hata özetini kök neden raporu için saklar; kalp atışını ASLA sıfırlamaz. */
    fun recordFailure(errorSummary: String) {
        val clean = extractRootCauseLine(errorSummary, maxChars = 200)
        if (clean.isNotBlank()) lastObservedError = clean
    }

    /** Son anlamlı ilerlemeden geçen süreyi döndürür (toplam çalışma süresi tavanı yoktur). */
    fun idleSinceLastProgressMs(): Long = (clock() - lastMeaningfulProgressMs).coerceAtLeast(0L)

    /** Toplam çalışma süresinden bağımsız olarak Seviye 2 / Seviye 3 kararını verir. */
    fun evaluate(): Verdict {
        val stagnantMs = idleSinceLastProgressMs()
        // Mimar devri yapıldıysa Seviye 3'e tek seferlik +180 sn nefes payı eklenir.
        val effectiveHardStopMs = hardStopStagnationMs + if (architectGraceApplied) architectGraceMs else 0L
        if (stagnantMs >= effectiveHardStopMs) {
            return Verdict.HardStopStagnation(stagnantMs, buildThreeLineRootCause(stagnantMs))
        }
        if (stagnantMs >= architectHandoffMs && !architectHandoffTriggered) {
            architectHandoffTriggered = true
            architectGraceApplied = true
            return Verdict.HandoffToLockedArchitect(
                stagnantMs = stagnantMs,
                reason = "Son ${DurationFormatter.formatDurationTr(stagnantMs)} içinde yeni dosya değişikliği, test geçişi veya yeni aşama ilerlemesi yok.",
            )
        }
        return Verdict.Healthy
    }

    fun buildThreeLineRootCause(stagnantMs: Long): String {
        val line1 = "Watchdog Durdurdu: ${DurationFormatter.formatDurationTr(stagnantMs)} boyunca gerçek ilerleme yok (Mimar devri: ${if (architectHandoffTriggered) "yapıldı" else "gerekmedi"})."
        val cause = lastObservedError.ifBlank { "Aynı aşamada tekrar eden döngü veya yanıtsız bekleme ($lastProgressStage)." }.take(150)
        val line2 = "Kök neden: $cause"
        val cleanWork = if (touchedFiles.isEmpty()) "Henüz dosya değişikliği yok" else touchedFiles.take(4).joinToString(", ")
        val line3 = "Korunan temiz iş: $cleanWork (son ilerleme: ${lastProgressDetail.take(80)})."
        return "$line1\n$line2\n$line3"
    }

    /**
     * Seviye 1 (60 sn Ağ/Stream Kesici):
     * [block] [idleTimeoutMs] boyunca `heartbeat()` çağırmazsa isteği anında iptal eder ve
     * `freshSocket = true` ile en fazla [maxRetries] (varsayılan 1) kez temiz soketten tekrar dener.
     */
    suspend fun <T> runWithIdleBreaker(
        operationName: String,
        idleTimeoutMs: Long = streamIdleTimeoutMs,
        maxRetries: Int = maxCleanSocketRetries,
        checkIntervalMs: Long = 200L,
        onRetry: (attempt: Int, reason: String) -> Unit = { _, _ -> },
        block: suspend (attempt: Int, freshSocket: Boolean, heartbeat: () -> Unit) -> T,
    ): T {
        val effectiveIdleMs = idleTimeoutMs.coerceAtLeast(10L)
        val pollMs = minOf(checkIntervalMs.coerceAtLeast(5L), (effectiveIdleMs / 4L).coerceAtLeast(5L))
        var attempt = 0
        while (true) {
            val freshSocket = attempt > 0
            val lastBeatMs = AtomicLong(clock())
            val heartbeat: () -> Unit = { lastBeatMs.set(clock()) }
            try {
                return coroutineScope {
                    var workerJob: Job? = null
                    val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                        while (true) {
                            delay(pollMs)
                            val idle = clock() - lastBeatMs.get()
                            if (idle >= effectiveIdleMs) {
                                workerJob?.cancel(IdleBreakerCancelException(idle))
                                break
                            }
                        }
                    }
                    try {
                        async {
                            block(attempt, freshSocket, heartbeat)
                        }.also { workerJob = it }.await()
                    } finally {
                        watcher.cancel()
                    }
                }
            } catch (e: CancellationException) {
                val root = unwrapIdleCancel(e)
                if (root == null) throw e
                if (attempt < maxRetries) {
                    attempt++
                    streamRetryCount++
                    onRetry(attempt, "$operationName: ${DurationFormatter.formatDurationTr(effectiveIdleMs)} veri akışı olmadı — temiz soketle yeniden deneniyor.")
                    continue
                }
                throw StreamIdleTimeoutException(
                    operationName = operationName,
                    idleMs = effectiveIdleMs,
                    message = "$operationName ${effectiveIdleMs / 1000L} sn boyunca yeni token/bayt üretmedi (takıldı / timeout; temiz soket denemesi de başarısız).",
                )
            } catch (e: StreamIdleTimeoutException) {
                if (attempt < maxRetries) {
                    attempt++
                    streamRetryCount++
                    onRetry(attempt, "$operationName: akış takıldı — temiz soketle yeniden deneniyor.")
                    continue
                }
                throw e
            } catch (e: GeminiClient.StallException) {
                if (attempt < maxRetries) {
                    attempt++
                    streamRetryCount++
                    onRetry(attempt, "$operationName: akış kesildi (${e.message}) — temiz soketle yeniden deneniyor.")
                    continue
                }
                throw StreamIdleTimeoutException(
                    operationName = operationName,
                    idleMs = effectiveIdleMs,
                    message = "$operationName takıldı (timeout): ${e.message}",
                )
            } catch (e: SocketTimeoutException) {
                if (attempt < maxRetries) {
                    attempt++
                    streamRetryCount++
                    onRetry(attempt, "$operationName: soket zaman aşımı — temiz soketle yeniden deneniyor.")
                    continue
                }
                throw StreamIdleTimeoutException(
                    operationName = operationName,
                    idleMs = effectiveIdleMs,
                    message = "$operationName soket timeout (${effectiveIdleMs / 1000L} sn, takıldı).",
                )
            }
        }
    }

    private fun unwrapIdleCancel(t: Throwable?): IdleBreakerCancelException? {
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth++ < 12) {
            if (cur is IdleBreakerCancelException) return cur
            cur = cur.cause
        }
        return null
    }
}

/**
 * Detects repeated identical non-zero git failures (e.g., 3x consecutive `exit=128 | fatal: refusing
 * to fetch into branch ...`) so the runner can immediately inject a targeted recovery hint instead
 * of burning turns until Watchdog stagnation fires.
 */
class GitErrorLoopDetector(
    private val threshold: Int = DEFAULT_THRESHOLD,
) {
    data class RecoveryHint(
        val exitCode: Int,
        val count: Int,
        val signature: String,
        val message: String,
    )

    private var lastSignature: String = ""
    private var consecutiveCount: Int = 0

    fun reset() {
        lastSignature = ""
        consecutiveCount = 0
    }

    fun recordShellOutcome(
        command: String,
        exitCode: Int,
        output: String,
    ): RecoveryHint? {
        if (exitCode == 0) {
            reset()
            return null
        }
        if (!isGitRelatedFailure(command, exitCode, output)) {
            reset()
            return null
        }
        val rawErrorLine = extractPrimaryGitErrorLine(output)
        val normalizedLine = normalizeGitErrorLine(rawErrorLine.ifBlank { output })
        if (normalizedLine.isBlank()) {
            reset()
            return null
        }
        val signature = "$exitCode:$normalizedLine"
        if (signature == lastSignature) {
            consecutiveCount++
        } else {
            lastSignature = signature
            consecutiveCount = 1
        }
        if (consecutiveCount < threshold.coerceAtLeast(1)) return null
        val hitCount = consecutiveCount
        consecutiveCount = 0
        return RecoveryHint(
            exitCode = exitCode,
            count = hitCount,
            signature = signature,
            message = buildHintMessage(exitCode, hitCount, rawErrorLine),
        )
    }

    private fun isGitRelatedFailure(
        command: String,
        exitCode: Int,
        output: String,
    ): Boolean {
        val cmdHit = Regex("""(?:^|[\s;|&`/("'])\bgit\b""", RegexOption.IGNORE_CASE).containsMatchIn(command)
        val outLower = output.lowercase(Locale.US)
        val outHit =
            outLower.contains("fatal:") ||
                outLower.contains("refusing to fetch") ||
                outLower.contains("not a git repository") ||
                (exitCode == 128 && outLower.contains("git"))
        return cmdHit || outHit
    }

    private fun extractPrimaryGitErrorLine(output: String): String {
        val lines =
            output
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotBlank() && !it.startsWith("exit=") }
                .toList()
        return lines.firstOrNull { line ->
            val l = line.lowercase(Locale.US)
            l.startsWith("fatal:") || l.startsWith("error:") || l.contains("refusing to fetch")
        } ?: lines.firstOrNull().orEmpty()
    }

    private fun normalizeGitErrorLine(line: String): String =
        line
            .lowercase(Locale.US)
            .replace(Regex("""duration_ms=\d+"""), "")
            .replace(Regex("""/opt/workspaces/worktrees/[^\s'"]+"""), "<worktree>")
            .replace(Regex("""[a-z]:\\[^\s'"]+"""), "<path>")
            .replace(Regex("""\s+"""), " ")
            .trim()

    private fun buildHintMessage(
        exitCode: Int,
        count: Int,
        rawErrorLine: String,
    ): String {
        val lower = rawErrorLine.lowercase(Locale.US)
        return if (lower.contains("refusing to fetch into branch") || lower.contains("checked out at")) {
            "RECOVERY HINT (${count}x repeated git exit=$exitCode): Do NOT run 'git fetch origin <src>:<dst>' " +
                "targeting a branch checked out in this worktree. Use 'git fetch origin <branch>' " +
                "(without ':<dst>' refspec) or proceed directly with edits / 'run_gradle'."
        } else {
            val preview = rawErrorLine.take(180).ifBlank { "exit=$exitCode" }
            "RECOVERY HINT (${count}x repeated git exit=$exitCode): Stop repeating the identical failing " +
                "git command ('$preview'). Run 'git status' or inspect current branch refs once and change strategy."
        }
    }

    companion object {
        const val DEFAULT_THRESHOLD = 3
    }
}
