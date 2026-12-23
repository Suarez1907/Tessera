package com.suarez.coder.vps

import com.suarez.coder.mutation.DiffMutationPlanner
import com.suarez.coder.mutation.MutantOutcome
import com.suarez.coder.mutation.MutantStatus
import com.suarez.coder.mutation.MutationKillReport
import com.suarez.coder.mutation.SyntheticMutant
import org.json.JSONObject
import java.io.File

/**
 * Diff-scoped Mutation Kill Score kapısı (Killer-2, opt-in).
 *
 * `mutationGateEnabled == false` (varsayılan) iken bu sınıf hiç çağrılmaz → mevcut akış %100 değişmez.
 * Etkin iken: değişen üretim dosyalarından sentetik mutantlar üretilir; her mutant için dosya
 * geçici olarak mutasyona uğratılır, ilgili Gradle testi koşulur ve dosya her durumda geri yüklenir.
 * Testler kırmızıysa mutant KILLED, yeşilse SURVIVED sayılır; derleme hatası COMPILE_ERROR,
 * zaman aşımı TIMEOUT olarak sınıflanır. Hiçbir sır/çıktı gövdesi rapora yazılmaz.
 */
class VpsMutationGateRunner(
    private val tools: VpsLocalTools,
    private val gradleTask: String = DEFAULT_GRADLE_TASK,
    private val mutantTimeoutMs: Long = DEFAULT_MUTANT_TIMEOUT_MS,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val testRunner: (SyntheticMutant) -> MutantOutcome,
) {
    constructor(
        tools: VpsLocalTools,
        gradleTask: String = DEFAULT_GRADLE_TASK,
        mutantTimeoutMs: Long = DEFAULT_MUTANT_TIMEOUT_MS,
        clock: () -> Long = { System.currentTimeMillis() },
    ) : this(
        tools = tools,
        gradleTask = gradleTask,
        mutantTimeoutMs = mutantTimeoutMs,
        clock = clock,
        testRunner = defaultTestRunner(tools, gradleTask, mutantTimeoutMs, clock),
    )

    /** Değişen üretim dosyalarını okur, mutantları üretir ve her birini sırayla koşar. */
    fun run(
        changedPaths: List<String>,
        maxMutants: Int,
        baseBranch: String = "main",
    ): MutationKillReport {
        val changed = collectChangedFiles(changedPaths, baseBranch)
        val mutants = DiffMutationPlanner.generateMutants(changed, maxMutants.coerceIn(1, 12))
        if (mutants.isEmpty()) return MutationKillReport.fromOutcomes(emptyList())
        val outcomes = ArrayList<MutantOutcome>(mutants.size)
        for (mutant in mutants) {
            outcomes += runMutant(mutant)
        }
        return MutationKillReport.fromOutcomes(outcomes)
    }

    /** Tek mutant: dosyayı mutasyona uğrat, testi koş, dosyayı her durumda geri yükle. */
    fun runMutant(mutant: SyntheticMutant): MutantOutcome {
        val file =
            runCatching { tools.resolve(mutant.filePath) }.getOrNull()
                ?: return MutantOutcome(mutant, MutantStatus.COMPILE_ERROR, 0L, "dosya çözümlenemedi")
        if (!file.isFile) return MutantOutcome(mutant, MutantStatus.COMPILE_ERROR, 0L, "dosya yok")
        val original =
            runCatching { file.readText() }.getOrNull()
                ?: return MutantOutcome(mutant, MutantStatus.COMPILE_ERROR, 0L, "dosya okunamadı")
        val lines = original.split('\n').toMutableList()
        val idx = mutant.lineNumber - 1
        if (idx !in lines.indices || lines[idx] != mutant.originalLine) {
            return MutantOutcome(mutant, MutantStatus.COMPILE_ERROR, 0L, "satır uyuşmuyor")
        }
        lines[idx] = mutant.mutatedLine
        val started = clock()
        return try {
            file.writeText(lines.joinToString("\n"))
            val outcome = testRunner(mutant)
            if (outcome.elapsedMs > 0L) outcome else outcome.copy(elapsedMs = (clock() - started).coerceAtLeast(0L))
        } catch (t: Throwable) {
            MutantOutcome(mutant, MutantStatus.COMPILE_ERROR, (clock() - started).coerceAtLeast(0L), "mutant koşusu hata verdi")
        } finally {
            runCatching { file.writeText(original) }
        }
    }

    /**
     * Değişen üretim dosyalarını (yol → içerik + değişen satır kümeleri) toplar.
     * Satır kümeleri `git diff --unified=0 <base>...HEAD` + çalışma ağacı diff'inden çıkarılır;
     * diff alınamazsa dosyadaki tüm satırlar aday sayılır (planner yine de yalnız operatörlü satırları seçer).
     */
    fun collectChangedFiles(
        changedPaths: List<String>,
        baseBranch: String = "main",
    ): Map<String, Pair<String, Set<Int>>> {
        val addedLines = addedLinesByPath(baseBranch)
        val out = LinkedHashMap<String, Pair<String, Set<Int>>>()
        for (path in changedPaths.sorted()) {
            if (!DiffMutationPlanner.isProductionSourcePath(path)) continue
            val file = runCatching { tools.resolve(path) }.getOrNull() ?: continue
            if (!file.isFile) continue
            val content = runCatching { file.readText() }.getOrNull() ?: continue
            val lines = addedLines[path]
            val changedLines =
                if (!lines.isNullOrEmpty()) {
                    lines
                } else {
                    (1..content.split('\n').size).toSet()
                }
            out[path] = content to changedLines
        }
        return out
    }

    /** `git diff --unified=0` çıktısından dosya başına eklenen satır numaralarını çıkarır. */
    internal fun addedLinesByPath(baseBranch: String): Map<String, Set<Int>> {
        val out = HashMap<String, MutableSet<Int>>()
        val diffs = ArrayList<String>()
        runCatching {
            val r = tools.runCommand(listOf("git", "diff", "--unified=0", "${tools.baseRef(baseBranch)}...HEAD", "--"))
            if (r.exitCode == 0) diffs += r.output
        }
        runCatching {
            val r = tools.runCommand(listOf("git", "diff", "--unified=0", "HEAD", "--"))
            if (r.exitCode == 0) diffs += r.output
        }
        for (diff in diffs) {
            var currentPath: String? = null
            var newLine = 0
            for (raw in diff.lineSequence()) {
                when {
                    raw.startsWith("+++ b/") -> {
                        currentPath = raw.removePrefix("+++ b/").trim()
                    }

                    raw.startsWith("@@") -> {
                        val m = HUNK_HEADER_REGEX.find(raw)
                        newLine = m?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    }

                    raw.startsWith("+") && !raw.startsWith("+++") -> {
                        val path = currentPath
                        if (path != null && newLine > 0) {
                            out.getOrPut(path) { LinkedHashSet() } += newLine
                            newLine++
                        }
                    }
                }
            }
        }
        return out
    }

    /** SSE `mutation_*` olay gövdesi: yalnızca sayılar + survived konumları; sır/çıktı gövdesi yok. */
    fun eventPayload(report: MutationKillReport): JSONObject =
        report.toJson().put(
            "message",
            "Mutation Kill Score: %${report.killScorePercent} (${report.killed}/${report.killed + report.survived})",
        )

    companion object {
        const val DEFAULT_GRADLE_TASK = "testDebugUnitTest"
        const val DEFAULT_MUTANT_TIMEOUT_MS = 600_000L

        private val HUNK_HEADER_REGEX = Regex("""@@ -\d+(?:,\d+)? \+(\d+)""")
        private val COMPILE_ERROR_HINTS =
            listOf("Compilation error", "compileDebugKotlin FAILED", "compileKotlin FAILED", "e: file://", "Unresolved reference")

        fun looksLikeCompileError(output: String): Boolean = COMPILE_ERROR_HINTS.any { it in output }

        /** Varsayılan mutant koşucusu: Gradle'ı koşar; yeşil=SURVIVED, kırmızı=KILLED, derleme hatası=COMPILE_ERROR. */
        fun defaultTestRunner(
            tools: VpsLocalTools,
            gradleTask: String,
            mutantTimeoutMs: Long,
            clock: () -> Long,
        ): (SyntheticMutant) -> MutantOutcome =
            { mutant ->
                val started = clock()
                val result =
                    runCatching { tools.runGradle(gradleTask) }
                        .getOrElse { null }
                val elapsed = (clock() - started).coerceAtLeast(0L)
                when {
                    result == null -> {
                        MutantOutcome(mutant, MutantStatus.COMPILE_ERROR, elapsed, "gradle başlatılamadı")
                    }

                    elapsed > mutantTimeoutMs -> {
                        MutantOutcome(mutant, MutantStatus.TIMEOUT, elapsed, "mutant zaman aşımı")
                    }

                    result.exitCode == 0 -> {
                        MutantOutcome(mutant, MutantStatus.SURVIVED, elapsed)
                    }

                    looksLikeCompileError(result.output) -> {
                        MutantOutcome(mutant, MutantStatus.COMPILE_ERROR, elapsed, "derleme hatası")
                    }

                    else -> {
                        MutantOutcome(mutant, MutantStatus.KILLED, elapsed)
                    }
                }
            }
    }
}
