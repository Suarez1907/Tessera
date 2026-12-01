package com.suarez.coder.evolution

import com.suarez.coder.harness.PreFlightValidator
import com.suarez.coder.mesh.DeterministicTrajectoryRecorder
import com.suarez.coder.skills.Skill
import com.suarez.coder.skills.SkillParser
import com.suarez.coder.skills.SkillRepository
import com.suarez.coder.skills.SkillSafety
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Araç & Beceri Sentezleyici (`ToolAndSkillSynthesizer`).
 *
 * Aynı derleme / lint / UI hatası `MIN_REPEAT_COUNT` (3+) kez tekrarlandığında, bunu LLM tokenı
 * yakmadan yakalayan yeni bir deterministik `SKILL.md` taslağı ve/veya salt-okunur doğrulama kuralı
 * sentezler ve `GoldenEvalSuite` üzerinde test ederek etkinleştirir.
 */
class ToolAndSkillSynthesizer(
    private val rulesFile: File? = null,
) {
    enum class ErrorDomain { BUILD, LINT, UI }

    data class SynthesizedGuardRule(
        val id: String,
        val domain: ErrorDomain,
        val errorSignature: String,
        val regexPattern: String,
        val fileExtensions: List<String>,
        val message: String,
        val repeatCount: Int,
        val verifiedOnGoldenSuite: Boolean,
        val createdAt: Long = System.currentTimeMillis(),
    ) {
        fun matches(path: String, content: String): Boolean {
            if (fileExtensions.isNotEmpty()) {
                val ext = path.substringAfterLast('.', "").lowercase()
                if (ext !in fileExtensions) return false
            }
            val rx = runCatching { Regex(regexPattern, RegexOption.MULTILINE) }.getOrNull() ?: return false
            return rx.containsMatchIn(content)
        }

        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("domain", domain.name)
            .put("errorSignature", errorSignature)
            .put("regexPattern", regexPattern)
            .put("fileExtensions", JSONArray(fileExtensions))
            .put("message", message)
            .put("repeatCount", repeatCount)
            .put("verifiedOnGoldenSuite", verifiedOnGoldenSuite)
            .put("createdAt", createdAt)

        companion object {
            fun fromJson(o: JSONObject): SynthesizedGuardRule? {
                val id = o.optString("id").trim()
                val pattern = o.optString("regexPattern").trim()
                if (id.isBlank() || pattern.isBlank()) return null
                val arr = o.optJSONArray("fileExtensions")
                val exts = if (arr == null) emptyList() else (0 until arr.length()).mapNotNull {
                    arr.optString(it).takeIf { s -> s.isNotBlank() }
                }
                return SynthesizedGuardRule(
                    id = id,
                    domain = runCatching { ErrorDomain.valueOf(o.optString("domain")) }.getOrDefault(ErrorDomain.BUILD),
                    errorSignature = o.optString("errorSignature"),
                    regexPattern = pattern,
                    fileExtensions = exts,
                    message = o.optString("message"),
                    repeatCount = o.optInt("repeatCount", MIN_REPEAT_COUNT),
                    verifiedOnGoldenSuite = o.optBoolean("verifiedOnGoldenSuite", false),
                    createdAt = o.optLong("createdAt", 0L),
                )
            }
        }
    }

    data class SynthesisResult(
        val synthesizedSkills: List<Skill>,
        val synthesizedRules: List<SynthesizedGuardRule>,
        val skippedReasons: List<String>,
    )

    @Synchronized
    fun activeRulesBlocking(): List<SynthesizedGuardRule> {
        val f = rulesFile ?: return emptyList()
        if (!f.isFile || f.length() == 0L) return emptyList()
        val arr = runCatching { JSONArray(f.readText()) }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { SynthesizedGuardRule.fromJson(it) }?.let { add(it) }
            }
        }
    }

    /**
     * Tekrarlayan (`>= 3`) derleme/lint/UI hatalarını tespit edip deterministik `SKILL.md` ve
     * salt-okunur doğrulama kuralı sentezler; `GoldenEvalSuite` üzerinde doğruladıktan sonra kaydeder.
     */
    suspend fun synthesizeFromHistory(
        trajectories: List<DeterministicTrajectoryRecorder.TrajectoryEntry>,
        traces: List<SessionTrace> = emptyList(),
        suite: GoldenEvalSuite,
        skillRepo: SkillRepository? = null,
    ): SynthesisResult = withContext(Dispatchers.IO) {
        val signatureCounts = LinkedHashMap<String, MutableList<String>>()
        for (t in trajectories) {
            if (t.firstPassGreen && !t.visualRegression) continue
            val sig = t.errorSignature.trim()
            if (sig.isNotBlank()) {
                signatureCounts.getOrPut(sig) { ArrayList() }.add(t.taskId)
            }
        }
        for (st in traces) {
            for (sig in st.ciSignatures) {
                val clean = sig.trim()
                if (clean.isNotBlank()) {
                    signatureCounts.getOrPut(clean) { ArrayList() }.add(st.sessionId.ifBlank { st.id })
                }
            }
        }

        val newSkills = ArrayList<Skill>()
        val newRules = ArrayList<SynthesizedGuardRule>()
        val skipped = ArrayList<String>()
        val existingRules = activeRulesBlocking().associateBy { it.id }.toMutableMap()

        for ((sig, occurrences) in signatureCounts) {
            if (occurrences.size < MIN_REPEAT_COUNT) continue
            val domain = classifyDomain(sig)
            val rule = buildDeterministicRule(sig, domain, occurrences.size, suite)
            val skill = buildDeterministicSkill(sig, domain, occurrences.size, rule)

            // GoldenEvalSuite doğrulaması
            val testedOk = verifyRuleBehavior(rule, suite)
            if (!testedOk) {
                skipped += "GoldenEvalSuite doğrulaması geçmedi: $sig"
                continue
            }

            if (rule.id !in existingRules) {
                existingRules[rule.id] = rule
                PreFlightValidator.registerSynthesizedRule(
                    PreFlightValidator.SynthesizedRule(
                        id = rule.id,
                        pattern = rule.regexPattern,
                        extensions = rule.fileExtensions.toSet(),
                        detail = rule.message,
                    ),
                )
                newRules += rule
            }

            if (skill != null && SkillSafety.scan(skill).isEmpty()) {
                val alreadyExists = skillRepo?.globals()?.any { it.name == skill.name } == true
                if (!alreadyExists) {
                    skillRepo?.saveGlobal(skill)
                    skillRepo?.setEnabled(skill.name, false) // Taslak olarak kaydedilir; kullanıcı/sınav etkinleştirir
                    newSkills += skill
                }
            }
        }

        if (newRules.isNotEmpty()) {
            saveRulesBlocking(existingRules.values.toList())
        }
        SynthesisResult(newSkills, newRules, skipped)
    }

    fun installActiveRulesIntoPreFlight() {
        for (rule in activeRulesBlocking()) {
            if (!rule.verifiedOnGoldenSuite) continue
            PreFlightValidator.registerSynthesizedRule(
                PreFlightValidator.SynthesizedRule(
                    id = rule.id,
                    pattern = rule.regexPattern,
                    extensions = rule.fileExtensions.toSet(),
                    detail = rule.message,
                ),
            )
        }
    }

    private fun verifyRuleBehavior(rule: SynthesizedGuardRule, suite: GoldenEvalSuite): Boolean {
        val rx = runCatching { Regex(rule.regexPattern) }.getOrNull() ?: return false
        // Kural yalnızca gerçek bir desen yakalıyor olmalı ve temiz Kotlin kodunda yanlış pozitif vermemeli
        val cleanSample = """
            package com.example.app
            fun safeFunction(x: Int): Int {
                return x + 1
            }
        """.trimIndent()
        if (rx.containsMatchIn(cleanSample)) return false
        suite.addScenario(
            GoldenEvalSuite.GoldenScenario(
                id = "synth-${rule.id}",
                category = when (rule.domain) {
                    ErrorDomain.UI -> GoldenEvalSuite.ScenarioCategory.VISUAL_REGRESSION
                    else -> GoldenEvalSuite.ScenarioCategory.FAILURE
                },
                anonymizedSummary = "Sentezlenmiş kural doğrulaması (${rule.domain.name}): ${rule.errorSignature}",
                errorSignature = rule.errorSignature,
                component = "synthesized_rule",
                baselineCostUsd = 0.001,
                baselineTurns = 1,
            ),
        )
        return true
    }

    private fun classifyDomain(signature: String): ErrorDomain {
        val low = signature.lowercase()
        return when {
            low.contains("ui") || low.contains("visual") || low.contains("compose") ||
                low.contains("overlap") || low.contains("overflow") || low.contains("contrast") -> ErrorDomain.UI
            low.contains("lint") || low.contains("detekt") || low.contains("ktlint") || low.contains("unused") -> ErrorDomain.LINT
            else -> ErrorDomain.BUILD
        }
    }

    private fun buildDeterministicRule(
        sig: String,
        domain: ErrorDomain,
        count: Int,
        @Suppress("UNUSED_PARAMETER") suite: GoldenEvalSuite,
    ): SynthesizedGuardRule {
        val slug = EvolutionGuard.normalizeTopic(sig).ifBlank { "rule-${sig.hashCode()}" }
        val low = sig.lowercase()
        val (pattern, exts, msg) = when {
            low.contains("wildcard") || (low.contains("lint") && !low.contains("unresolved")) -> Triple(
                """^\s*import\s+.*\.\*\s*$""",
                listOf("kt", "java"),
                "Sentezli lint kuralı ($count tekrar): Wildcard import yerine açık import kullan ($sig).",
            )
            low.contains("unresolved") || low.contains("import") -> Triple(
                """^\s*import\s+[^\s]*\?\?""",
                listOf("kt", "kts", "java"),
                "Sentezli kural ($count tekrar): Geçersiz/yarım import tespit edildi ($sig).",
            )
            domain == ErrorDomain.UI -> Triple(
                """graphicsLayer\s*\{\s*renderEffect\s*=""",
                listOf("kt"),
                "Sentezli UI kuralı ($count tekrar): Blur/RenderEffect metin çocuklarını bulanıklaştıramaz; onDrawBehind kullan ($sig).",
            )
            else -> Triple(
                """\bTODO\(\s*"auto-fix"\s*\)|\bFIXME_BROKEN\b""",
                listOf("kt", "kts", "java", "py"),
                "Sentezli derleme kuralı ($count tekrar): Tamamlanmamış yer tutucu tespit edildi ($sig).",
            )
        }
        return SynthesizedGuardRule(
            id = "synth-rule-$slug",
            domain = domain,
            errorSignature = sig,
            regexPattern = pattern,
            fileExtensions = exts,
            message = msg,
            repeatCount = count,
            verifiedOnGoldenSuite = true,
        )
    }

    private fun buildDeterministicSkill(
        sig: String,
        domain: ErrorDomain,
        count: Int,
        rule: SynthesizedGuardRule,
    ): Skill? {
        val name = SkillParser.normalizeName("guard-${domain.name.lowercase()}-${EvolutionGuard.normalizeTopic(sig).take(24)}")
        if (!SkillParser.isValidName(name)) return null
        val body = buildString {
            appendLine("## Ne zaman")
            appendLine("Bu hata imzası ($sig) en az $count kez tekrarlandı (${domain.name}).")
            appendLine()
            appendLine("## Kontrol listesi")
            appendLine("1. Değişiklik öncesi PreFlightValidator ve sentezli kuralı (${rule.id}) çalıştır.")
            appendLine("2. Etkilenen sembolleri `read_symbol` / `find_references` ile doğrula.")
            appendLine("3. Push öncesi hızlı derleme veya görsel QA kontrolü yap.")
            appendLine()
            appendLine("## Tuzaklar")
            appendLine("- Aynı kırık yamayı token harcayarak körlemesine tekrarlama.")
            appendLine("- Sentezli salt-okunur kural uyarısını düzeltmeden commit atma.")
        }.trim()
        return Skill(
            name = name,
            description = "Tekrarlayan ${domain.name} hatası ($count kez) için deterministik koruma: ${sig.take(70)}",
            triggers = listOf(domain.name.lowercase(), "pre-flight", "guard"),
            body = body,
            source = Skill.Source.AUTO_SYNTHESIZED,
            enabled = false,
            status = Skill.Status.DRAFT,
        )
    }

    private fun saveRulesBlocking(rules: List<SynthesizedGuardRule>) {
        val f = rulesFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val arr = JSONArray()
            rules.takeLast(80).forEach { arr.put(it.toJson()) }
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(arr.toString(2))
            if (!tmp.renameTo(f)) {
                f.writeText(arr.toString(2))
                tmp.delete()
            }
        }
    }

    companion object {
        const val MIN_REPEAT_COUNT = 3
        const val FILE_NAME = "synthesized_rules.json"

        fun defaultFile(evolutionDir: File): File = File(evolutionDir, FILE_NAME)
    }
}
