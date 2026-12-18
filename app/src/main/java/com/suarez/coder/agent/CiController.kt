package com.suarez.coder.agent

import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.llm.ToolCall
import com.suarez.coder.tools.ToolRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

/** "Until green": what happens after each ci_wait (fix memory, escalation on a repeated error, round limit). */
internal class CiController(private val agent: Agent) {
    private val settings get() = agent.settings
    private val tools get() = agent.tools
    private val context get() = agent.context

    /** "Until green" bookkeeping for one agent loop. */
    internal class CiState {
        val seen = ArrayList<String>()
        var failures = 0
        var lastFailed = false
        var pendingSig: String? = null
        var pendingRepo = ""
        val fixes = ArrayList<String>()
        var nudges = 0
    }

    /** After a ci_wait: fix-memory hint, escalation on a repeated error, ask after too many rounds. Returns the model to use next, or null to stop. */
    internal suspend fun afterCi(call: com.suarez.coder.llm.ToolCall, result: ChatMessage.ToolResult, st: CiState, cur: ModelRef,
                                history: MutableList<ChatMessage>, ui: AgentUi): Pair<ChatMessage.ToolResult, ModelRef?> {
        val text = result.content
        val repo = call.args.optString("repo").ifBlank { tools.activeRepo() }
        if (com.suarez.coder.evolution.ExamRunner.ciMissing(text)) return result to cur
        if (com.suarez.coder.evolution.ExamRunner.ciPassed(text)) {
            st.lastFailed = false
            val sig = st.pendingSig
            if (sig != null && settings.fixMemory && st.fixes.isNotEmpty()) {
                val fix = st.fixes.joinToString("; ").take(800)
                agent.fixMemory?.record(FixMemory.Fix(st.pendingRepo, sig, fix, System.currentTimeMillis()))
                agent.ciKnowledge?.record(st.pendingRepo, sig, fix)
            }
            if (!agent.isEvolutionSession) agent.ciLessons?.onGreen(repo)
            st.pendingSig = null; st.fixes.clear()
            // Auto-Ship: yeşil build sürüm yayınlamadıysa kullanıcıya tek satır uyarı.
            if (!agent.isEvolutionSession) tools.takeShipNotice()?.let { history += it }
            return result to cur
        }
        if (!text.contains("\nHatalar (")) return result to cur
        if (!agent.isEvolutionSession) agent.ciLessons?.onRed(repo, text)
        val sig = com.suarez.coder.evolution.SessionTraceRecorder.signature(text)
        st.failures++; st.lastFailed = true
        val repeated = st.seen.any { ErrorSig.similar(it, sig) }
        st.seen += sig
        if (st.pendingSig == null) { st.pendingSig = sig; st.pendingRepo = repo }
        var out = result
        val candidateSources = LinkedHashMap<String, String>(tools.dependencyGraph.sources())
        if (repo.isNotBlank()) {
            val ktErrPath = Regex("""\b([A-Za-z0-9_/.]+\.kt):\d+:\d+: (?:error|warning):""").find(text)?.groupValues?.get(1)
            if (!ktErrPath.isNullOrBlank() && candidateSources.keys.none { it == ktErrPath || it.endsWith("/$ktErrPath") || ktErrPath.endsWith("/$it") }) {
                val ref = call.args.optString("ref").ifBlank { null }
                runCatching { tools.github.readFileRaw(repo, ktErrPath, ref) }.getOrNull()?.let { src ->
                    candidateSources[ktErrPath] = src
                }
            }
        }
        agent.sliceCompileErrorContext(text, candidateSources)?.let { structured ->
            // The digest replaces the raw CI log. Only the first non-blank line stays as the headline.
            val headline = text.lineSequence().firstOrNull { it.isNotBlank() }?.take(200)
            out = out.copy(content = listOfNotNull(headline, structured).joinToString("\n\n"))
        }
        val autoFixes = agent.attemptDeterministicKotlinAutoFix(text, candidateSources)
        if (autoFixes.isNotEmpty()) {
            val fixSummary = "[DeterministicKotlinAutoFixer · $0 pre-retry]\n" +
                autoFixes.joinToString("\n") { (p, r) -> "- $p: ${r.summary}" }
            out = out.copy(content = "${out.content}\n\n$fixSummary")
            if (!agent.isEvolutionSession) {
                history += ChatMessage.Notice("⚡ DeterministicKotlinAutoFixer ($0)", fixSummary)
            }
        }
        if (settings.fixMemory) agent.fixMemory?.let { m -> m.hint(m.lookup(repo, sig))?.let { out = out.copy(content = out.content + "\n\n" + it) } }
        // AutoHealer: hata sınıfı + eylem kararı; tek satır Notice ve ders defterinden geçen seferki çözüm.
        val heal = com.suarez.coder.ci.AutoHealer.decide(
            com.suarez.coder.ci.LogFilter.extract(text), repo,
            if (settings.fixMemory) agent.ciKnowledge else null, round = st.failures
        )
        if (!agent.isEvolutionSession) history += ChatMessage.Notice(com.suarez.coder.ci.AutoHealer.notice(heal), sig)
        heal.hint?.let { h -> out = out.copy(content = out.content + "\n\n" + h) }
        // Faz 9 Kademe 0 ($0): hatalar mekanikse model çağrısı yapmadan deterministik onarım tarifi ekle.
        if (settings.tier0RepairHook) tier0Hint(text)?.let { h ->
            out = out.copy(content = out.content + "\n\n" + h)
            if (!agent.isEvolutionSession) history += ChatMessage.Notice("Kademe 0 ($0) onarım tarifi", h)
        }
        var next: ModelRef? = cur
        if (settings.untilGreen && repeated && !agent.isEvolutionSession) {
            val up = Escalation.next(agent.escalationChain(), cur)
            if (up != null) {
                history += ChatMessage.Notice("Aynı CI hatası tekrarlandı: daha güçlü modele geçiliyor (${up.model})", sig)
            } else if (!ui.confirm("Aynı CI hatası tekrarlıyor", "Yükseltme zincirinin sonundasın (${cur.model}).\n\n$sig\n\nDevam edilsin mi?", "Devam et", "Durdur")) {
                next = null
            }
            if (up != null) next = up
        }
        if (next != null && st.failures >= settings.ciMaxRounds && !agent.isEvolutionSession &&
            !ui.confirm("${st.failures}. kırmızı CI turu", "CI hâlâ başarısız.\n\n$sig\n\nDüzeltmeye devam edilsin mi?", "Devam et", "Durdur")
        ) next = null
        ui.update()
        return out to next
    }

    /** Kademe 0: `$0` mekanik onarım tarifi (dosya:satır → uygulanacak kural); model yalnızca uygular. */
    private fun tier0Hint(ciText: String): String? {
        val diags = com.suarez.coder.repair.CompilerQuickFixer.parseDiagnostics(ciText)
        if (diags.isEmpty()) return null
        val items = diags.mapNotNull { d ->
            val rule = when (d.code) {
                "UNRESOLVED_REFERENCE" -> d.missingSymbol?.let { "eksik import: '$it' (benzersiz aday varsa import ekle)" }
                "MISSING_OPT_IN" -> "eksik @OptIn(...) anotasyonu"
                "VAL_REASSIGN" -> "yeniden atanan yerel: val → var"
                "DUPLICATE_IMPORT" -> "çift import satırını sil"
                else -> null
            }
            rule?.let { "${d.filePath}:${d.line} — $it" }
        }.distinct().take(8)
        if (items.isEmpty()) return null
        return "Kademe 0 ($0, model çağrısı yok): bu hatalar mekanik, tarifi doğrudan uygula:\n" +
            items.joinToString("\n") { "- $it" } + "\nUyguladıktan sonra commit'le."
    }
}
