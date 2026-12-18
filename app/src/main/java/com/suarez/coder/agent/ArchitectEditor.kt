package com.suarez.coder.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async

import com.suarez.coder.diff.SearchReplace
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.llm.ToolCall
import com.suarez.coder.tools.Args
import com.suarez.coder.tools.GitHub
import org.json.JSONObject
import com.suarez.coder.validate.CodeValidator

/**
 * Two-phase mode: an expensive ARCHITECT plans with read-only tools (on a cacheable stable context incl. the repo map),
 * a cheap EDITOR turns the plan into SEARCH/REPLACE blocks.
 * Editor failures climb a price ladder: editor → editor again (appended to the same conversation, so the large file
 * contents come from cache) → a mid-priced escalation model → the architect model (after asking, as that is the
 * third consecutive failure).
 */
data class PlanFile(val path: String, val action: String, val instructions: String)

data class ParsedPlan(
    val repo: String,
    val branch: String,
    val base: String?,
    val message: String,
    val notes: String,
    val files: List<PlanFile>,
    /** Why the plan cannot be used (sent back to the architect), or null. */
    val error: String? = null,
)

class ArchitectEditor(private val agent: Agent) {

    /** [repairable]: the executor gave up after its retries (the user may retry, guide it or ask the architect). */
    data class Outcome(val ok: Boolean, val text: String, val repairable: Boolean = false)

    companion object {
        const val GROUP_CHARS = 45_000
        const val MAX_FILES_PER_GROUP = 5
        const val APPLIED_IN_RESULT_CHARS = 4_000
        const val MAX_EXECUTOR_RETRIES = 10
        /** Plan agreement below this asks the user before editing. */
        const val UNCERTAIN_BELOW = 0.34
        /** Above this size only the region around the failed SEARCH is re-sent after a failure. */
        const val REREAD_FULL_CHARS = 30_000

        /**
         * Attempts for one file group: all executor-class (editor, then the escalation model for the last two when one is
         * set). The architect is never part of it.
         */
        fun executorLadder(max: Int, editor: ModelRef, escalation: ModelRef?, early: Boolean = false): List<Step> =
            executorLadder(max, editor, listOfNotNull(escalation), early)

        /** Same, climbing the user's ordered model chain. */
        fun executorLadder(max: Int, editor: ModelRef, chain: List<ModelRef>, early: Boolean = false): List<Step> =
            Escalation.ladder(max, editor, chain, early).map { Step(it.ref, it.role) }

        /** The failing files as they are now (re-read), so the next attempt fixes the root cause instead of guessing. */
        fun repairPrompt(feedback: String, paths: Set<String>, state: Map<String, String?>): String = buildString {
            append("Some changes failed:\n").append(feedback).append('\n')
            append("Blocks that applied are already in the files. Re-read the CURRENT text below, find the root cause, and return ")
            append("corrected SEARCH/REPLACE blocks only for the failed or missing changes. Never repeat a failed SEARCH.\n")
            for (p in paths.sorted()) {
                val text = state[p]
                append("\nCURRENT ").append(p)
                if (text == null) { append(" (file does not exist yet)\n"); continue }
                if (text.length <= REREAD_FULL_CHARS) append(":\n```\n").append(text).append("\n```\n")
                else {
                    val lines = text.split("\n")
                    val anchor = Regex("SEARCH başı:\\n(.+)").findAll(feedback).map { it.groupValues[1].trim() }.firstOrNull { it.isNotBlank() }
                    val idx = anchor?.let { a -> lines.indexOfFirst { it.trim() == a || it.contains(a) } }?.takeIf { it >= 0 } ?: 0
                    val from = (idx - 80).coerceAtLeast(0); val to = (idx + 120).coerceAtMost(lines.size)
                    append(" (lines ${from + 1}-$to of ${lines.size}):\n```\n").append(lines.subList(from, to).joinToString("\n")).append("\n```\n")
                }
            }
        }

        /** Artımlı Cerrahi Onarım: hata satırı etrafında Uygulayıcıya gönderilen ±pencere (satır). */
        const val SURGICAL_WINDOW_LINES = 80
        /** Kapı hatası en fazla bu kadar çalışma-seti dosyasını adlandırıyorsa cerrahi onarım denenir. */
        const val MAX_SURGICAL_FILES = 2
        /** Bir implement() koşusunda en fazla bu kadar cerrahi tur; sonra güvenli tam-deneme fallback'i. */
        const val MAX_SURGICAL_ROUNDS = 2

        private val REPORT_PATH = Regex("""(?:[A-Za-z0-9_.\-]+/)*[A-Za-z0-9_.\-]+\.[A-Za-z0-9]+(?::(\d+))?""")

        /**
         * Derleme/denetçi hata raporunda adı geçen çalışma-seti dosyaları ve ilk bildirilen satır (varsa).
         * Boş sonuç = genel/çapraz hata (dosya yolu çıkarılamadı) → çağıran mevcut tam-deneme akışına düşer.
         */
        fun failingFilesFromReport(report: String, paths: Collection<String>): Map<String, Int?> {
            val known = paths.map { it.trim().removePrefix("./").removePrefix("/") }.filter { it.isNotBlank() }.distinct()
            if (report.isBlank() || known.isEmpty()) return emptyMap()
            val out = LinkedHashMap<String, Int?>()
            for (m in REPORT_PATH.findAll(report)) {
                val cand = m.value.substringBefore(':')
                val line = m.groupValues[1].toIntOrNull()
                val hit = known.firstOrNull { it == cand || cand.endsWith("/$it") || it.endsWith("/$cand") }
                    ?: if ('/' !in cand) known.filter { it.substringAfterLast('/') == cand }.singleOrNull() else null
                if (hit != null && hit !in out) out[hit] = line
            }
            return out
        }

        /**
         * Cerrahi onarım istemi: yalnızca hata özeti + hatalı dosyanın ±[SURGICAL_WINDOW_LINES] satır penceresi.
         * Önceki başarısız dev diff'ler ve sağlam dosyalar ASLA tekrar yapıştırılmaz (token + KV-cache koruması).
         */
        fun surgicalRepairPrompt(report: String, failing: Map<String, Int?>, state: Map<String, String?>): String = buildString {
            append("SURGICAL REPAIR: the other files of this change already passed the gate and are preserved untouched. ")
            append("Fix ONLY the file(s) below; output SEARCH/REPLACE blocks only for them, never rewrite a whole file.\n\n")
            val sourceMap = state.mapNotNull { (k, v) -> if (v != null) k to v else null }.toMap()
            // Structured diagnostics replace the raw build log. The log's noise (task banners, progress, stack frames) is dropped.
            val ctx = com.suarez.coder.repair.CompilerDiagnosticExtractor.buildRepairContext(report, sourceMap)
            if (ctx.diagnostics.isNotEmpty()) {
                append(ctx.text).append('\n')
            } else {
                append("ERROR REPORT:\n").append(report.take(2_000)).append('\n')
            }
            // Files the diagnostics located are shown as minimal slices. The rest keep the ±80-line window.
            val sliced = ctx.slices.map { it.path }.toSet()
            for ((p, line) in failing) {
                val text = state[p]
                if (text == null) { append("\nCURRENT ").append(p).append(" (file does not exist yet)\n"); continue }
                if (p in sliced) continue
                append("\nCURRENT ").append(p)
                val lines = text.split("\n")
                val idx = ((line ?: 1) - 1).coerceIn(0, (lines.size - 1).coerceAtLeast(0))
                val from = (idx - SURGICAL_WINDOW_LINES).coerceAtLeast(0)
                val to = (idx + SURGICAL_WINDOW_LINES + 1).coerceAtMost(lines.size)
                append(" (lines ${from + 1}-$to of ${lines.size}, error near line ${line ?: "?"}):\n```\n")
                append(lines.subList(from, to).joinToString("\n")).append("\n```\n")
            }
        }

        const val PLAN_FORMAT = "submit_plan biçimi: {\"repo\":\"sahip/isim\",\"branch\":\"feat/x\",\"commit_message\":\"...\"," +
            "\"files\":[{\"path\":\"app/src/main/java/.../A.kt\",\"action\":\"modify\",\"instructions\":\"1. ...\"}]} — " +
            "'files' dizisinin her öğesi path, action (modify/create/delete) ve instructions alanları olan bir NESNE olmalı."

        /** Reads the architect's plan leniently; returns an error message for the architect when it is not usable. */
        fun parsePlan(a: JSONObject, defaultRepo: String): ParsedPlan {
            val repo = a.optString("repo").ifBlank { defaultRepo }.trim()
                .removePrefix("https://github.com/").trim('/').removeSuffix(".git")
            val branch = a.optString("branch").trim()
            val base = a.optString("base_branch").trim().takeIf { it.isNotBlank() && it != "null" }
            val message = a.optString("commit_message").ifBlank { "Coder: değişiklikler" }
            val notes = a.optString("notes").takeIf { it != "null" } ?: ""
            fun fail(why: String) = ParsedPlan(repo, branch, base, message, notes, emptyList(), "$why $PLAN_FORMAT")
            if (repo.isBlank()) return fail("Planda 'repo' yok.")
            if (branch.isBlank()) return fail("Planda 'branch' yok.")
            val els = Args.elements(a, "files") ?: return fail("Planda 'files' yok.")
            val files = ArrayList<PlanFile>()
            for (e in els) {
                val obj = when (e) {
                    is JSONObject -> e
                    is String -> e.trim().takeIf { it.startsWith("{") }?.let { runCatching { JSONObject(it) }.getOrNull() }
                    else -> null
                }
                val f = if (obj != null) {
                    val path = obj.optString("path").ifBlank { obj.optString("file").ifBlank { obj.optString("filename") } }
                    val action = obj.optString("action", "modify").lowercase().let { if (it in setOf("modify", "create", "delete")) it else "modify" }
                    val instr = obj.optString("instructions").ifBlank { obj.optString("changes").ifBlank { obj.optString("description") } }
                    PlanFile(path.trim().removePrefix("./").removePrefix("/"), action, instr)
                } else {
                    // "path: instructions" written as plain text
                    val s = e.toString().trim()
                    val idx = s.indexOf(':')
                    if (idx > 0 && Args.looksLikePath(s.substring(0, idx).trim())) {
                        PlanFile(s.substring(0, idx).trim().removePrefix("./").removePrefix("/"), "modify", s.substring(idx + 1).trim())
                    } else PlanFile(s.removePrefix("./").removePrefix("/"), "modify", "")
                }
                if (!Args.looksLikePath(f.path)) return fail("'${f.path.take(80)}' bir dosya yolu değil.")
                if (f.action != "delete" && f.instructions.isBlank() && notes.isBlank()) return fail("${f.path} için talimat (instructions) yok.")
                files += f
            }
            if (files.isEmpty()) return fail("Plan boş.")
            return ParsedPlan(repo, branch, base, message, notes, files.distinctBy { it.path })
        }
    }

    suspend fun run(history: MutableList<ChatMessage>, ui: AgentUi) {
        val outcome0 = agent.architectTurns(
            history, ui, "architect", agent.architectSystem(agent.architectHasMap, singleShot = true), agent.tools.singleShotSpecs,
            "submit_plan",
        ) { call -> parsePlan(call.args, agent.settings.defaultRepo).error }
        val plan = when (outcome0) {
            is ArchOutcome.Answered -> return
            is ArchOutcome.Delegated -> { agent.runDelegated(history, ui, outcome0.call, outcome0.instructions); return }
            is ArchOutcome.Unusable -> {
                history += ChatMessage.Assistant("⚠️ Mimar ${Agent.MAX_ARCHITECT_CALLS} çağrıda kullanılabilir bir plan vermedi; değişiklik yapılmadı.\n\n${outcome0.why.take(400)}", model = "coder")
                return
            }
            is ArchOutcome.Submitted -> outcome0.call
        }
        val parsed = agent.critiquePlan(history, ui, parsePlan(plan.args, agent.settings.defaultRepo))
        // Plan uncertainty: when independent guesses of the files disagree with the plan, the request is probably ambiguous.
        agent.foresight.planUncertainty(history, ui, parsed)?.let { (agreement, guesses) ->
            val pct = (agreement * 100).toInt()
            val planned = parsed.files.map { it.path }.toSet()
            val missing = PlanUncertainty.missing(planned, guesses)
            val detail = "Mimar: ${planned.joinToString()}\n" + guesses.mapIndexed { i, g -> "Bağımsız tahmin ${i + 1}: ${g.joinToString()}" }.joinToString("\n") +
                (if (missing.isNotEmpty()) "\nTahminlerin çoğunun söylediği ama planda olmayan: ${missing.joinToString()}" else "")
            if (agreement >= UNCERTAIN_BELOW) {
                history += ChatMessage.Notice("Plan belirsizliği düşük (uyum %$pct)", detail)
            } else {
                history += ChatMessage.Notice("Plan belirsizliği YÜKSEK (uyum %$pct)", detail, isError = true)
                ui.update()
                val go = agent.unattended || ui.confirm("Plan belirsiz",
                    "Bu isteğe dokunulacak dosyalar konusunda bağımsız tahminler Mimar'la uyuşmuyor (uyum %$pct):\n\n$detail\n\n" +
                        "İstek birden fazla şekilde anlaşılabilir. Plana göre devam edilsin mi?", "Devam et", "Dur, netleştirelim")
                if (!go) {
                    history += ChatMessage.ToolResult(plan.id, plan.name, "Kullanıcı belirsiz planı durdurdu; netleştirme bekleniyor.", isError = true)
                    history += ChatMessage.Assistant("${Agent.CLARIFY_MARK} Plan belirsiz (uyum %$pct). Hangi dosyalar/ekranlar değişmeli? " +
                        "Mimar ${planned.joinToString()} dedi; bağımsız tahminler ${guesses.flatten().toSet().joinToString()} dedi.", model = "coder")
                    ui.update()
                    return
                }
            }
            ui.update()
        }

        val outcome = try {
            implement(history, ui, parsed)
        } catch (e: StopException) {
            Outcome(false, e.message ?: "Durduruldu")
        }
        history += ChatMessage.ToolResult(plan.id, plan.name, outcome.text, isError = !outcome.ok)
        if (!outcome.ok && outcome.repairable) {
            pauseForUser(history, parsed, outcome)
        } else {
            history += ChatMessage.Assistant(
                (if (outcome.ok) "✅ Plan uygulandı.\n\n" else "⚠️ Plan uygulanamadı.\n\n") + outcome.text.substringBefore("\nUYGULANAN DEĞİŞİKLİKLER:"),
                model = "coder",
            )
        }
        ui.update()
    }

    /**
     * The executor ran out of attempts: never call the architect automatically. The plan is saved as a paused repair
     * card (Tekrar Dene / Yönlendirme Ekle / Mimar'a Sor) and the user decides.
     */
    private fun pauseForUser(history: MutableList<ChatMessage>, p: ParsedPlan, o: Outcome) {
        history += ChatMessage.Assistant("⏸ Uygulayıcı ${agent.settings.maxExecutorRetries} denemede değişiklikleri uygulayamadı. " +
            "Aşağıdaki karttan **Tekrar Dene**, **Yönlendirme Ekle** (açıklamaya ipucu yaz) veya **Mimar'a Sor** seçin.\n\n" +
            o.text.take(600), model = "coder")
        val hooks = agent.orchestratorHooks ?: return
        hooks.save(com.suarez.coder.orchestrator.OrchestratorTools.repairPlan(p.repo, p.branch, p.base, p.message,
            planText(p), p.files, o.text))
    }

    private fun planText(p: ParsedPlan): String = buildString {
        append("Commit: ").append(p.message).append('\n')
        if (p.notes.isNotBlank()) append("Notes: ").append(p.notes).append('\n')
        p.files.forEach { append("\n## ").append(it.path).append(" [").append(it.action).append("]\n").append(it.instructions).append('\n') }
    }

    internal suspend fun implement(history: MutableList<ChatMessage>, ui: AgentUi, plan: ParsedPlan): Outcome {
        val repo = plan.repo
        val branch = plan.branch
        val base = plan.base
        val message = plan.message
        val files = plan.files

        history += ChatMessage.Notice("📋 Plan hazır: ${files.size} dosya → $repo@$branch", planText(plan))
        if (files.size > Agent.MAX_ARCHITECT_READS) {
            history += ChatMessage.Notice("ℹ️ Plan ${files.size} dosyaya dokunuyor (hedef 1-${Agent.MAX_ARCHITECT_READS}). Uygulayıcıya giden içerik ve maliyet buna göre artar.")
        }
        ui.update()

        val originals = HashMap<String, String?>()
        val state = HashMap<String, String?>()
        val editorOutputs = StringBuilder()
        val edited = editFiles(history, ui, planText(plan), files, repo, branch, base, originals, state, editorOutputs)
        if (!edited.ok) return edited

        var (changes, summary) = changesFor(files.map { it.path to (it.action == "delete") }, originals, state)
        if (changes.isEmpty()) return Outcome(false, "Uygulayıcı hiçbir değişiklik üretmedi.")

        if (!agent.settings.autoApprove) {
            val ok = ui.confirm(
                "Commit onayı",
                "$repo@$branch\n$message\n\n$summary\n" + editorOutputs.toString().take(15_000),
                "Commit et", "Reddet",
            )
            if (!ok) return Outcome(false, "Kullanıcı commit'i reddetti. Değişiklikler yazılmadı.")
        }
        // The same checks as direct commits: secrets, dependencies, self-review, quick check.
        // Artımlı Cerrahi Onarım: VpsFastCompile / CrossModelDiffVerifier kapısı yalnızca 1-2 çalışma-seti
        // dosyasını adlandırıyorsa sağlam yamalar bellekte korunur (preservedChanges) ve Uygulayıcıya tüm plan
        // yerine yalnızca hatalı dosya(lar)ın ±80 satır penceresi + kesin hata gönderilir; düzeltme birleştirilip
        // kapıdan tekrar geçirilir. Dosya yolu çıkarılamazsa mevcut tam-deneme akışına güvenli fallback.
        val editablePaths = files.filter { it.action != "delete" }.map { it.path }
        var surgicalRounds = 0
        var deterministicFixRounds = 0
        while (true) {
            agent.tools.commitNotes.clear()
            try {
                agent.tools.preCommit?.invoke(repo, branch, changes.map { Triple(it.path, originals[it.path], if (it.delete) null else it.content) })
                break
            } catch (e: com.suarez.coder.tools.ToolException) {
                val report = e.message ?: ""
                if (deterministicFixRounds < 2) {
                    val ktFiles = LinkedHashMap<String, String>()
                    state.forEach { (p, content) ->
                        if (content != null && p.endsWith(".kt", ignoreCase = true)) ktFiles[p] = content
                    }
                    val autoFixes = agent.attemptDeterministicKotlinAutoFix(report, ktFiles)
                    if (autoFixes.isNotEmpty()) {
                        autoFixes.forEach { (p, _) -> state[p] = ktFiles[p] }
                        val (merged, mergedSummary) = changesFor(files.map { it.path to (it.action == "delete") }, originals, state)
                        if (merged.isNotEmpty()) {
                            changes = merged
                            summary = mergedSummary
                            deterministicFixRounds++
                            history += ChatMessage.Notice(
                                "⚡ DeterministicKotlinAutoFixer ($0 pre-retry)",
                                autoFixes.joinToString("\n") { (p, r) -> "- $p: ${r.summary}" },
                            )
                            ui.update()
                            continue
                        }
                    }
                }
                val failing = failingFilesFromReport(report, editablePaths)
                if (failing.isEmpty() || failing.size > MAX_SURGICAL_FILES || failing.size >= editablePaths.size || surgicalRounds >= MAX_SURGICAL_ROUNDS) {
                    return Outcome(false, "Commit denetimi değişikliği durdurdu, commit yapılmadı:\n$report", repairable = true)
                }
                val preservedChanges = state.filterKeys { it !in failing.keys }
                history += ChatMessage.Notice(
                    "🩺 Artımlı Cerrahi Onarım ${surgicalRounds + 1}/$MAX_SURGICAL_ROUNDS: ${preservedChanges.size} sağlam dosyanın yaması korunuyor (preservedChanges); yalnızca ${failing.keys.joinToString()} onarılacak",
                    report.take(1_500),
                )
                ui.update()
                val prompt = surgicalRepairPrompt(report, failing, state)
                val repaired = editFiles(
                    history, ui, prompt, files.filter { it.path in failing.keys }, repo, branch, base,
                    originals, state, editorOutputs, surgicalPrompt = prompt,
                )
                // Merge: cerrahi tur yalnızca hatalı dosyalara dokunur; korunan yamaları savunmacı olarak geri koy.
                for ((p, content) in preservedChanges) state[p] = content
                if (!repaired.ok) {
                    return Outcome(false, "Cerrahi onarım başarısız, commit yapılmadı:\n${repaired.text}\n\nİlk kapı hatası:\n$report", repairable = true)
                }
                val (merged, mergedSummary) = changesFor(files.map { it.path to (it.action == "delete") }, originals, state)
                changes = merged; summary = mergedSummary
                if (changes.isEmpty()) return Outcome(false, "Uygulayıcı hiçbir değişiklik üretmedi.")
                surgicalRounds++
            }
        }
        agent.tools.beforeWrite?.invoke(repo, branch)
        val withNotes = agent.tools.attachNotes?.invoke(repo, branch, changes) ?: changes
        val result = agent.tools.github.commitFiles(repo, branch, message, withNotes, base)
        agent.tools.afterCommit?.invoke(repo, result, changes.map { it.path }, changes.count { !it.delete && originals[it.path] == null })
        agent.tools.onCommittedDiffs?.invoke(repo, branch, changes.map { Triple(it.path, originals[it.path], if (it.delete) null else it.content) })
        agent.tools.onRepoChanged()
        val notes = agent.tools.commitNotes.joinToString("\n").also { agent.tools.commitNotes.clear() }
        // Keep the applied blocks in the conversation so later turns know the new code without re-reading it.
        val applied = editorOutputs.toString().take(APPLIED_IN_RESULT_CHARS)
        return Outcome(true, result + "\n" + summary + (if (notes.isNotBlank()) "\n$notes" else "") + "\nUYGULANAN DEĞİŞİKLİKLER:\n" + applied)
    }

    /**
     * Reads the files not yet in [originals] and lets the editor ladder apply [planText] to them; results land in
     * [state] (shared with other subtasks in orchestrator mode). Nothing is committed here.
     */
    suspend fun editFiles(
        history: MutableList<ChatMessage>,
        ui: AgentUi,
        planText: String,
        files: List<PlanFile>,
        repo: String,
        branch: String,
        base: String?,
        originals: MutableMap<String, String?>,
        state: MutableMap<String, String?>,
        outputs: StringBuilder,
        sharedPrefixSnapshot: String? = null,
        workerRefOverride: ModelRef? = null,
        isOuterParallelWorker: Boolean = false,
        /** Artımlı Cerrahi Onarım: doluysa ilk deneme istemi bu olur (yalnızca hata özeti + ±80 satır pencere). */
        surgicalPrompt: String? = null,
    ): Outcome {
        val editable = files.filter { it.action != "delete" }
        for (f in editable) {
            if (!originals.containsKey(f.path)) originals[f.path] = agent.tools.readForEdit(repo, branch, base, f.path)
            if (!state.containsKey(f.path)) state[f.path] = originals[f.path]
        }
        val groups = ArrayList<MutableList<PlanFile>>()
        var size = 0
        for (f in editable) {
            val len = state[f.path]?.length ?: 0
            if (groups.isEmpty() || groups.last().size >= MAX_FILES_PER_GROUP || size + len > GROUP_CHARS) { groups += mutableListOf<PlanFile>(); size = 0 }
            groups.last() += f; size += len
        }
        for (group in groups) {
            val ok = editGroup(
                history = history,
                ui = ui,
                planText = planText,
                group = group,
                originals = originals,
                state = state,
                outputs = outputs,
                repo = repo,
                sharedPrefixSnapshot = sharedPrefixSnapshot,
                workerRefOverride = workerRefOverride,
                isOuterParallelWorker = isOuterParallelWorker,
                surgicalPrompt = surgicalPrompt,
            )
            if (!ok.ok) return ok
        }
        return Outcome(true, "")
    }

    /** File changes between [originals] and [state] for (path, delete) pairs, plus a "+add −rem" summary. */
    fun changesFor(paths: List<Pair<String, Boolean>>, originals: Map<String, String?>, state: Map<String, String?>): Pair<List<GitHub.FileChange>, String> {
        val changes = ArrayList<GitHub.FileChange>()
        val summary = StringBuilder()
        for ((path, delete) in paths.distinctBy { it.first }) {
            if (delete) { changes += GitHub.FileChange(path, null, true); summary.append("$path (silinecek)\n"); continue }
            val before = originals[path]; val after = state[path]
            if (after != null && after != before) {
                changes += GitHub.FileChange(path, after, false)
                val (add, rem) = SearchReplace.lineDelta(before, after)
                summary.append("$path +$add −$rem\n")
            }
        }
        return changes to summary.toString()
    }

    fun planTextFor(message: String, notes: String, files: List<PlanFile>) =
        planText(ParsedPlan("", "", null, message, notes, files))

    /** Validates edited files locally; returns problems keyed by path. */
    private fun validate(paths: Collection<String>, originals: Map<String, String?>, state: Map<String, String?>): Map<String, String> =
        paths.mapNotNull { p ->
            val after = state[p] ?: return@mapNotNull null
            val problems = listOfNotNull(CodeValidator.validate(p, originals[p], after)) +
                com.suarez.coder.harness.PreFlightValidator.check(p, originals[p], after).map { "ön kontrol (${it.rule}): ${it.detail}" }
            if (problems.isEmpty()) null else p to problems.joinToString("\n")
        }.toMap()

    data class Step(val ref: ModelRef, val role: String)

    /** A reply applied to a copy of the files: what changed and what went wrong (nothing is written). */
    private data class Applied(val state: Map<String, String?>, val problems: List<String>, val touched: Set<String>, val failed: Set<String>, val blocks: Int)

    private fun applyReply(text: String, paths: Set<String>, pending: List<PlanFile>, originals: Map<String, String?>, start: Map<String, String?>): Applied {
        val st = HashMap(start)
        val parsed = SearchReplace.parse(text)
        val problems = ArrayList<String>(parsed.errors)
        val touched = HashSet<String>(); val failed = HashSet<String>()
        for ((path, blocks) in parsed.blocks.groupBy { it.path.trim().removePrefix("./") }) {
            if (path !in paths) { problems += "$path planda yok; atlandı."; continue }
            val res = SearchReplace.applyToFile(st[path], blocks)
            st[path] = if (res.applied.isEmpty() && st[path] == null) null else res.content
            if (res.applied.isNotEmpty()) touched += path
            if (res.failures.isNotEmpty()) { failed += path; problems += SearchReplace.describeFailures(res.failures) }
        }
        val untouched = pending.filter { it.path !in touched && it.path !in failed }.map { it.path }
        if (untouched.isNotEmpty() && parsed.blocks.isEmpty()) problems += "Hiç geçerli SEARCH/REPLACE bloğu üretilmedi (biçim bozuk)."
        else if (untouched.isNotEmpty()) problems += "Şu dosyalar için blok yok: ${untouched.joinToString()}"
        validate(touched, originals, st).forEach { (p, why) -> problems += "Yerel kontrol, $p: $why"; failed += p }
        return Applied(st, problems, touched, failed + untouched, parsed.blocks.size)
    }

    /**
     * Several candidate edits of the first attempt at once (different temperatures); each is applied to a copy,
     * checked locally and by the self-reviewer, and the best one (passing, reviewed, most agreed on, smallest) is kept.
     */
    private suspend fun bestCandidate(
        history: MutableList<ChatMessage>, ui: AgentUi, convo: List<ChatMessage>, step: Step, n: Int, thinking: String?,
        paths: Set<String>, pending: List<PlanFile>, originals: Map<String, String?>, state: Map<String, String?>,
        repo: String = "",
        sharedPrefixSnapshot: String? = null,
    ): ChatMessage.Assistant {
        ui.status("$n aday düzenleme aynı anda üretiliyor")
        // Result saklanır: CancellationException asla yutulmaz, ilk gerçek hata kök-neden olarak raporlanır.
        val replies: List<Result<ChatMessage.Assistant>> = try {
            kotlinx.coroutines.coroutineScope {
                (0 until n).map { i ->
                    async {
                        val r = runCatching {
                            val candTemp = if (agent.settings.modelPresetsEnabled) {
                                agent.settings.presetFor(step.ref.model).effectiveTemperature(step.role, Candidates.temperature(i))
                            } else Candidates.temperature(i)
                            agent.callModel(history, convo, step.ref, step.role, agent.editorSystem, emptyList(), ui, useCache = sharedPrefixSnapshot != null,
                                maxOut = agent.settings.maxOutEditor, thinking = thinking, stable = sharedPrefixSnapshot, temperature = candTemp)
                        }
                        r.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                        r
                    }
                }.map { it.await() }
            }
        } finally { ui.status(null) }
        var ok = replies.withIndex().filter { it.value.isSuccess }.map { it.index to it.value.getOrThrow() }
        if (ok.isEmpty()) {
            val firstError = replies.firstNotNullOfOrNull { it.exceptionOrNull() }
            // Tüm paralel adaylar başarısız: 1 kez tekil (serial) temperature=null fallback (Anthropic thinking/HTTP 400 önlemi).
            ui.status("Tüm adaylar başarısız; tekil (serial) fallback deneniyor")
            val serial = try {
                val r = runCatching {
                    agent.callModel(history, convo, step.ref, step.role, agent.editorSystem, emptyList(), ui,
                        useCache = sharedPrefixSnapshot != null, maxOut = agent.settings.maxOutEditor,
                        thinking = thinking, stable = sharedPrefixSnapshot, temperature = null)
                }
                r.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                r
            } finally { ui.status(null) }
            val serialReply = serial.getOrNull()
            if (serialReply != null) {
                ok = listOf(0 to serialReply)
            } else {
                val rootCause = firstError ?: serial.exceptionOrNull()
                val detail = rootCause?.let { it.message ?: it.javaClass.simpleName } ?: "bilinmeyen hata"
                throw com.suarez.coder.llm.LlmException("Aday düzenlemelerin hiçbiri üretilemedi. İlk hata: $detail")
            }
        }
        val applied = ok.map { (i, r) -> i to applyReply(r.text, paths, pending, originals, state) }
        val passing = applied.filter { it.second.problems.isEmpty() }

        // Turnuva modu açıksa ve birden fazla geçerli aday varsa, VPS izole worktree derleyici turnuvası çalıştır.
        if (agent.settings.tournamentEnabled && passing.size > 1 && repo.isNotBlank() && agent.tools.vpsSelected()) {
            ui.status("Worktree Turnuvası: ${passing.size} aday VPS'de doğrulanıyor")
            val branch = agent.context.ref?.takeIf { it.isNotBlank() } ?: agent.settings.defaultBranch.ifBlank { "main" }
            val patchCandidates = passing.map { (i, a) ->
                WorktreeTournament.PatchCandidate(
                    label = "#${i + 1}",
                    files = a.state.filterKeys { k -> k in paths },
                )
            }
            val tourOutcome = runCatching {
                agent.runCandidateTournament(repo, branch, patchCandidates, originals, useVpsWorktrees = true)
            }.let { r ->
                r.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                r.getOrNull()
            }
            ui.status(null)
            if (tourOutcome != null) {
                val winOriginalIdx = passing[tourOutcome.winner.index].first
                history += ChatMessage.Notice(
                    "🏆 ${tourOutcome.summary()}",
                    tourOutcome.ranked.joinToString("\n") {
                        "${it.label}: passes=${it.passes}, vpsOk=${it.vpsOk}, oy=${it.votes}, satır=${it.lineDelta}" +
                            if (it.reason.isNotBlank()) " (${it.reason})" else ""
                    },
                )
                ui.update()
                return ok.first { it.first == winOriginalIdx }.second
            }
        }

        val votes = passing.groupingBy { Candidates.fingerprint(it.second.state.filterKeys { k -> k in paths }) }.eachCount()
        // The self-reviewer only judges when there is a real choice between different passing edits.
        val review = HashMap<Int, Boolean>()
        if (votes.size > 1) for ((i, a) in passing) {
            review[i] = agent.guards.reviewVerdict(a.touched.map { p -> Triple(p, originals[p], a.state[p]) }) ?: true
        }
        val scored = applied.map { (i, a) ->
            Candidates.Scored(i, a.problems.isEmpty(), review[i],
                votes[Candidates.fingerprint(a.state.filterKeys { k -> k in paths })] ?: 0,
                a.touched.sumOf { p -> (a.state[p]?.length ?: 0) - (originals[p]?.length ?: 0) }.let { kotlin.math.abs(it) })
        }
        val best = Candidates.rank(scored).first()
        history += ChatMessage.Notice("Çok aday: ${ok.size} aday, ${passing.size} yerel kontrolden geçti; #${best.index + 1} seçildi" +
            (if (best.votes > 1) " (${best.votes} aday aynı sonuca vardı)" else ""),
            scored.joinToString("\n") { s -> "#${s.index + 1}: " + (if (s.passes) "geçti" else "kaldı") + (s.reviewOk?.let { if (it) ", öz-denetim tamam" else ", öz-denetim itiraz etti" } ?: "") + ", oy ${s.votes}" })
        ui.update()
        return ok.first { it.first == best.index }.second
    }

    private suspend fun editGroup(
        history: MutableList<ChatMessage>,
        ui: AgentUi,
        planText: String,
        group: List<PlanFile>,
        originals: Map<String, String?>,
        state: MutableMap<String, String?>,
        outputs: StringBuilder,
        repo: String = "",
        sharedPrefixSnapshot: String? = null,
        workerRefOverride: ModelRef? = null,
        isOuterParallelWorker: Boolean = false,
        surgicalPrompt: String? = null,
    ): Outcome {
        val paths = group.map { it.path }.toSet()
        // Executor-only self-repair: never the architect. The last attempts may use the (executor-class) escalation model.
        val baseEditorRef = workerRefOverride ?: agent.editorRef()
        val ladder = executorLadder(agent.settings.maxExecutorRetries, baseEditorRef, agent.escalationChain(),
            early = agent.earlyEscalation(baseEditorRef.model))
        var pending = group
        var feedback: String? = null
        var failedNow: Set<String> = emptySet()
        var convo = ArrayList<ChatMessage>()
        var forceEscalation = false
        val prevLoopRef = agent.activeLoopModelRef
        try {
        for ((attempt, step) in ladder.withIndex()) {
            agent.activeLoopModelRef = step.ref
            if (forceEscalation && step.role != "escalation") continue
            if (attempt > 0 && ladder[attempt - 1].ref.key != step.ref.key) {
                history += ChatMessage.Notice("⤴️ Onarım denemesi ${attempt + 1}: ${Agent.roleLabel(step.role)} modeli (${step.ref.model}).")
                ui.update()
            }
            if (convo.isNotEmpty()) {
                // Append-only repair turn: the error plus a fresh read of the failing files (the big first message stays cached).
                convo += ChatMessage.User(repairPrompt(feedback ?: "", failedNow.ifEmpty { pending.map { it.path }.toSet() }, state))
            } else {
                // Cerrahi onarım turunda dev plan/diff yerine yalnızca hata özeti + pencere gider (KV-cache koruması).
                val initialTurn = surgicalPrompt ?: buildPrompt(planText, pending, state, feedback).let { basePrompt ->
                    if (!Agent.isFreeOrSmallModel(step.ref, agent.settings)) {
                        basePrompt
                    } else {
                        val repoFiles = LinkedHashMap<String, String>(agent.tools.dependencyGraph.sources())
                        state.forEach { (p, body) -> if (body != null && p !in repoFiles) repoFiles[p] = body }
                        val extras = ArrayList<String>(2)
                        agent.smallModelExemplarBlock(step.ref, pending.map { it.path }, repoFiles)?.let { extras += it }
                        pending.firstNotNullOfOrNull { f ->
                            val estLines = state[f.path]?.lines()?.size ?: estimatePlannedLines(f.instructions)
                            agent.smallModelSkeletonGuidance(step.ref, f.path, estLines)
                        }?.let { extras += it }
                        if (extras.isEmpty()) basePrompt else "$basePrompt\n\n${extras.joinToString("\n\n")}"
                    }
                }
                convo = arrayListOf(ChatMessage.User(initialTurn))
            }
            val implEffort = com.suarez.coder.llm.RoleBindingResolver.resolve(
                agent.settings,
                com.suarez.coder.data.AgentRole.IMPLEMENTER,
                botBinding = agent.botProfile?.endpointBinding,
            ).effortOverride
            val thinking = when {
                step.role == "architect" -> agent.architectThinking()
                implEffort != null -> implEffort
                // Adaptive budget: the first try is cheap; repairs think at the configured level.
                agent.settings.adaptiveBudget && attempt == 0 && agent.settings.thinkingEditor in setOf("medium", "high", "xhigh") -> "low"
                else -> agent.settings.thinkingEditor
            }
            // Risky groups (or Best-of-N Tournament mode) get several candidate edits on the first attempt.
            val baseCand = if (attempt == 0) agent.foresight.candidates(repo, group.map { it.path }, group.count { originals[it.path] == null }) else 1
            val nCand = if (attempt == 0 && agent.settings.tournamentEnabled) maxOf(baseCand, 3) else baseCand
            val dispatch = kotlin.coroutines.coroutineContext[com.suarez.coder.orchestrator.OrchestratorBase.WheelWorkDispatchContext]
            val reply = kotlinx.coroutines.withContext(
                com.suarez.coder.orchestrator.OrchestratorBase.WheelWorkDispatchContext(
                    sharedSnapshot = dispatch?.sharedSnapshot,
                    isParallelOuterWorker = isOuterParallelWorker || (dispatch?.isParallelOuterWorker == true),
                    workerWatchdog = dispatch?.workerWatchdog,
                ),
            ) {
                if (nCand > 1) bestCandidate(history, ui, convo, step, nCand, thinking, paths, pending, originals, state, repo, sharedPrefixSnapshot)
                else agent.callModel(history, convo, step.ref, step.role, agent.editorSystem, emptyList(), ui,
                    useCache = sharedPrefixSnapshot != null, maxOut = agent.settings.maxOutEditor, thinking = thinking, stable = sharedPrefixSnapshot)
            }
            convo += reply
            outputs.append(reply.text).append("\n\n")

            val parsed = SearchReplace.parse(reply.text)
            val problems = ArrayList<String>()
            problems += parsed.errors
            val touched = HashSet<String>()
            val failedPaths = HashSet<String>()
            var tier2 = 0
            var tier3 = 0
            for ((path, blocks) in parsed.blocks.groupBy { it.path.trim().removePrefix("./") }) {
                if (path !in paths) { problems += "$path planda yok; atlandı."; continue }
                val res = SearchReplace.applyToFile(state[path], blocks)
                tier2 += res.tier2
                tier3 += res.tier3
                state[path] = if (res.applied.isEmpty() && state[path] == null) null else res.content
                if (res.applied.isNotEmpty()) {
                    touched += path
                    val body = state[path]
                    if (body != null && agent.tools.oscillation.observe(path, body).escalate) forceEscalation = true
                }
                if (res.failures.isNotEmpty()) {
                    failedPaths += path
                    problems += SearchReplace.describeFailures(res.failures)
                }
            }
            val untouched = pending.filter { it.path !in touched && it.path !in failedPaths }.map { it.path }
            if (untouched.isNotEmpty() && parsed.blocks.isEmpty()) problems += "Hiç geçerli SEARCH/REPLACE bloğu üretilmedi (biçim bozuk)."
            else if (untouched.isNotEmpty()) problems += "Şu dosyalar için blok yok: ${untouched.joinToString()}"
            // Cheap local checks catch broken edits before they cost a CI round trip.
            if (tier2 + tier3 > 0) history += ChatMessage.Notice("SEARCH kademe 2: $tier2; SEARCH kademe 3: $tier3")
            val invalid = validate(touched, originals, state)
            val preflight = invalid.values.sumOf { Regex("ön kontrol").findAll(it).count() }
            if (preflight > 0) history += ChatMessage.Notice("ön kontrol: $preflight")
            invalid.forEach { (p, why) -> problems += "Yerel kontrol, $p: $why"; failedPaths += p }
            if (forceEscalation && step.role != "escalation") problems += "Salınım eşiği aşıldı; aynı dosya A-B-A döndü. Yükseltme modeli denenecek."

            val label = Agent.roleLabel(step.role)
            history += ChatMessage.Notice(
                "✏️ $label: ${parsed.blocks.size} blok, ${touched.size} dosya" + if (problems.isNotEmpty()) " (${problems.size} sorun)" else "",
                reply.text,
                isError = problems.isNotEmpty(),
            )
            ui.update()
            if (problems.isEmpty()) return Outcome(true, "")
            feedback = problems.joinToString("\n")
            pending = group.filter { it.path in failedPaths || it.path in untouched }
            failedNow = (failedPaths + untouched).toSet()
        }
        return Outcome(false, "Uygulayıcı ${ladder.size} denemede değişiklikleri uygulayamadı, commit yapılmadı.\n\nSon hata:\n$feedback", repairable = true)
        } finally {
            agent.activeLoopModelRef = prevLoopRef
        }
    }

    private fun estimatePlannedLines(instructions: String): Int {
        val explicit = Regex("""(\d+)\s*(?:satır|lines?)""", RegexOption.IGNORE_CASE).find(instructions)?.groupValues?.get(1)?.toIntOrNull()
        if (explicit != null) return explicit
        return instructions.lines().size * 25
    }

    private fun buildPrompt(planText: String, pending: List<PlanFile>, state: Map<String, String?>, feedback: String?) = buildString {
        append("PLAN:\n").append(planText).append("\n\nFILES TO EDIT (current content):\n")
        for (f in pending) {
            val c = state[f.path]
            append("\n").append(f.path).append(if (c == null) " (new file)\n" else "\n```\n$c\n```\n")
        }
        if (feedback != null) append("\nPREVIOUS ATTEMPT FAILED:\n").append(feedback)
            .append("\nThe content above already includes the blocks that did apply. Output blocks only for the remaining changes.\n")
    }
}
