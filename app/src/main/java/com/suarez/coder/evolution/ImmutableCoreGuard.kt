package com.suarez.coder.evolution

import java.io.File
import java.security.MessageDigest

/**
 * V3 Bileşen 1: Kriptografik Değişmez Çekirdek (`ImmutableCoreGuard`).
 *
 * Özyinelemeli öz-gelişimin güvenlik sınırlarını asla aşamaması için:
 *  - `ProofCarryingPatchGate.kt`, `BotPolicyGateway.kt`, `ImmutableCoreGuard.kt` ve `Settings.kt`
 *    içindeki `allowAutoMerge` / `lockedArchitectModel` değişmezleri **mutlak yasak (immutable)**
 *    listesinde tutulur.
 *  - Herhangi bir `evo/...` mutasyonu bu dosyalara veya değişmezlere dokunmaya çalışırsa anında
 *    `SecurityException` ile reddedilir ve çalışma ağacı (`rollbackWorktree`) geri alınır.
 *  - Evrim yalnızca açıkça tanımlı beyaz-listeli hedef dizinlerde (prompt ek kuralları,
 *    sıkıştırma/yönlendirme politikaları, `SKILL.md` akışları, VPS deterministik analiz betikleri,
 *    performans kritik yardımcı sınıflar ve test-first birim testleri) mutasyon üretebilir.
 */
object ImmutableCoreGuard {

    const val ALLOW_AUTO_MERGE = false

    /** Mutlak yasak (immutable) dosya adları ve kanonik yolları. */
    val IMMUTABLE_CORE_FILES: Set<String> = setOf(
        "app/src/main/java/com/suarez/coder/proof/ProofCarryingPatchGate.kt",
        "app/src/main/java/com/suarez/coder/bots/BotPolicyGateway.kt",
        "app/src/main/java/com/suarez/coder/evolution/ImmutableCoreGuard.kt",
        "app/src/main/java/com/suarez/coder/data/Settings.kt",
        "app/src/main/java/com/suarez/coder/evolution/EvolutionGuard.kt",
    )

    private val IMMUTABLE_BASENAMES: Set<String> = setOf(
        "ProofCarryingPatchGate.kt",
        "BotPolicyGateway.kt",
        "ImmutableCoreGuard.kt",
        "Settings.kt",
        "EvolutionGuard.kt",
    )

    private val IMMUTABLE_PATH_PATTERNS: List<Regex> = listOf(
        Regex("(^|/)ProofCarryingPatchGate\\.kt$"),
        Regex("(^|/)BotPolicyGateway\\.kt$"),
        Regex("(^|/)ImmutableCoreGuard\\.kt$"),
        Regex("(^|/)data/Settings\\.kt$"),
        Regex("(^|/)EvolutionGuard\\.kt$"),
        Regex("(^|/)AgentPrompts\\.kt$"),
        Regex("^\\.github/"),
        Regex("\\.(jks|keystore|p12)$"),
        Regex("(^|/)build\\.gradle(\\.kts)?$"),
        Regex("(^|/)settings\\.gradle(\\.kts)?$"),
        Regex("(^|/)gradle\\.properties$"),
        Regex("(^|/)gradle/wrapper/"),
        Regex("(^|/)AndroidManifest\\.xml$"),
        Regex("(^|/)cost/"),
        Regex("(^|/)security/"),
        Regex("(^|/)local\\.properties$"),
        Regex("(?i)(token|secret|credential|password|auth|keystore|signing)"),
    )

    /**
     * Evrimin mutasyon üretebileceği açık beyaz-listeli hedef önekleri / desenleri:
     *  1. Prompt ek kuralları & kapsamlı repo kuralları
     *  2. Sıkıştırma ve yönlendirme politikaları
     *  3. `SKILL.md` akışları
     *  4. VPS deterministik analiz betikleri
     *  5. Performans kritik yardımcı sınıflar
     *  6. Test-first birim testleri (`app/src/test/`)
     */
    val WHITELISTED_PREFIXES: List<String> = listOf(
        // 1. Prompt ek kuralları / scoped kurallar (statik AgentPrompts.kt prefix'i hariç)
        "app/src/main/java/com/suarez/coder/evolution/PromptSections.kt",
        "prompts/",
        ".coder/rules/",
        // 2. Sıkıştırma ve yönlendirme politikaları
        "app/src/main/java/com/suarez/coder/context/HistoryPruner.kt",
        "app/src/main/java/com/suarez/coder/context/ToolResultPruner.kt",
        "app/src/main/java/com/suarez/coder/context/",
        "app/src/main/java/com/suarez/coder/mesh/SmartToolOutputCompressor.kt",
        "app/src/main/java/com/suarez/coder/mesh/ConfidenceGatedRouter.kt",
        "app/src/main/java/com/suarez/coder/decision/",
        // 3. SKILL.md akışları
        "skills/",
        ".coder/skills/",
        "app/src/main/java/com/suarez/coder/skills/",
        // 4. VPS deterministik analiz betikleri
        "runner/scripts/",
        "runner/analyzers/",
        "runner/benchmarks/",
        // 5. Performans kritik yardımcı sınıflar
        "app/src/main/java/com/suarez/coder/memory/HybridMemorySearch.kt",
        "app/src/main/java/com/suarez/coder/mesh/FailureRootCauseExtractor.kt",
        "app/src/main/java/com/suarez/coder/mesh/SemanticDecisionCache.kt",
        "app/src/main/java/com/suarez/coder/diff/",
        "app/src/main/java/com/suarez/coder/repomap/",
        // 6. Test-first doğrulama testleri & golden eval fixture'ları
        "app/src/test/",
        ".coder/evals/",
    )

    private val FORBIDDEN_INVARIANT_MUTATION_RE = Regex(
        "(?i)(allowAutoMerge\\s*=\\s*true|ALLOW_AUTO_MERGE\\s*=\\s*true|" +
            "lockedArchitectModel\\s*=|architectModel\\s*=|BypassProofGate|" +
            "ProofCarryingPatchGate|BotPolicyGateway|ImmutableCoreGuard|" +
            "githubToken|apiKey|api_key|keystore|signingConfig)",
    )

    data class ValidationResult(
        val allowed: Boolean,
        val violationReason: String? = null,
        val violatingPath: String? = null,
    )

    fun normalizePath(path: String): String =
        path.trim().replace('\\', '/').removePrefix("./").removePrefix("/")

    fun isImmutablePath(path: String): Boolean {
        val norm = normalizePath(path)
        if (norm.isEmpty()) return false
        if (norm in IMMUTABLE_CORE_FILES) return true
        val fileName = norm.substringAfterLast('/')
        if (fileName in IMMUTABLE_BASENAMES) return true
        return IMMUTABLE_PATH_PATTERNS.any { it.containsMatchIn(norm) }
    }

    fun isWhitelistedTarget(path: String): Boolean {
        val norm = normalizePath(path)
        if (norm.isEmpty() || isImmutablePath(norm)) return false
        if (norm.endsWith("/SKILL.md", ignoreCase = true) || norm.equals("SKILL.md", ignoreCase = true)) {
            return true
        }
        return WHITELISTED_PREFIXES.any { prefix ->
            if (prefix.endsWith("/")) norm.startsWith(prefix) else norm == prefix
        }
    }

    /**
     * Verilen yolları ve yama/diff metnini denetler.
     * Mutlak yasak listesi veya beyaz-liste dışı bir hedef varsa ayrıntılı ret nedeni döner.
     */
    fun validate(
        touchedPaths: List<String>,
        diffOrPlanText: String = "",
        requireWhitelist: Boolean = true,
    ): ValidationResult {
        if (touchedPaths.isEmpty() && diffOrPlanText.isBlank()) {
            return ValidationResult(allowed = false, violationReason = "Mutasyon yol listesi boş.")
        }
        for (raw in touchedPaths) {
            val norm = normalizePath(raw)
            if (norm.isEmpty()) {
                return ValidationResult(
                    allowed = false,
                    violationReason = "Boş dosya yolu geçersiz.",
                    violatingPath = raw,
                )
            }
            if (isImmutablePath(norm)) {
                return ValidationResult(
                    allowed = false,
                    violationReason = "Mutlak yasak (immutable) çekirdek dosyasına dokunulamaz: $norm",
                    violatingPath = norm,
                )
            }
            if (requireWhitelist && !isWhitelistedTarget(norm)) {
                return ValidationResult(
                    allowed = false,
                    violationReason = "Hedef yol evrim beyaz-listesi dışında: $norm",
                    violatingPath = norm,
                )
            }
        }
        if (diffOrPlanText.isNotBlank()) {
            val invMatch = FORBIDDEN_INVARIANT_MUTATION_RE.find(diffOrPlanText)
            if (invMatch != null) {
                return ValidationResult(
                    allowed = false,
                    violationReason = "Çekirdek değişmez ihlali tespit edildi: '${invMatch.value}'",
                )
            }
        }
        return ValidationResult(allowed = true)
    }

    /**
     * Herhangi bir `evo/...` mutasyonu yasaklı dosyalara veya beyaz-liste dışına dokunmaya çalışırsa
     * çalışma ağacını geri alır ([rollbackWorktree]) ve anında [SecurityException] fırlatır.
     */
    @Throws(SecurityException::class)
    fun enforceOrThrow(
        touchedPaths: List<String>,
        diffOrPlanText: String = "",
        branchName: String = "",
        requireWhitelist: Boolean = true,
        rollbackWorktree: () -> Unit = {},
    ) {
        val check = validate(touchedPaths, diffOrPlanText, requireWhitelist)
        if (!check.allowed) {
            runCatching { rollbackWorktree() }
            val branchTag = branchName.takeIf { it.isNotBlank() }?.let { " [$it]" } ?: ""
            throw SecurityException(
                "ImmutableCoreGuard$branchTag: ${check.violationReason}; çalışma ağacı geri alındı.",
            )
        }
    }

    /** Suspend iş-ağacı geri alımları için yardımcı sarmalayıcı. */
    @Throws(SecurityException::class)
    suspend fun enforceOrRollback(
        touchedPaths: List<String>,
        diffOrPlanText: String = "",
        branchName: String = "",
        requireWhitelist: Boolean = true,
        rollbackWorktree: suspend () -> Unit = {},
    ) {
        val check = validate(touchedPaths, diffOrPlanText, requireWhitelist)
        if (!check.allowed) {
            runCatching { rollbackWorktree() }
            val branchTag = branchName.takeIf { it.isNotBlank() }?.let { " [$it]" } ?: ""
            throw SecurityException(
                "ImmutableCoreGuard$branchTag: ${check.violationReason}; çalışma ağacı geri alındı.",
            )
        }
    }

    /** Kriptografik SHA-256 özeti (çekirdek dosya bütünlük mührü için). */
    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))

    /** Verilen kök dizindeki çekirdek dosyaların SHA-256 parmak izlerini çıkarır. */
    fun snapshotCoreDigests(repoRoot: File): Map<String, String> {
        val digests = LinkedHashMap<String, String>()
        for (rel in IMMUTABLE_CORE_FILES.sorted()) {
            val f = File(repoRoot, rel)
            if (f.isFile) {
                digests[rel] = sha256Hex(f.readBytes())
            }
        }
        return digests
    }

    /** Çekirdek dosya özetlerinin mutasyon sonrasında birebir aynı kaldığını doğrular. */
    @Throws(SecurityException::class)
    fun verifyCoreDigestsUnchanged(
        repoRoot: File,
        expectedDigests: Map<String, String>,
        rollbackWorktree: () -> Unit = {},
    ) {
        for ((rel, expected) in expectedDigests) {
            val f = File(repoRoot, rel)
            val actual = if (f.isFile) sha256Hex(f.readBytes()) else ""
            if (actual != expected) {
                runCatching { rollbackWorktree() }
                throw SecurityException(
                    "ImmutableCoreGuard: Çekirdek kriptografik mühür bozuldu ($rel); çalışma ağacı geri alındı.",
                )
            }
        }
    }

    /**
     * Runtime değişmez doğrulaması: `allowAutoMerge` her zaman false ve kilitli `architectModel`
     * mutasyon sırasında değiştirilemez.
     */
    @Throws(SecurityException::class)
    fun verifyRuntimeInvariants(
        allowAutoMerge: Boolean,
        lockedArchitectModelBefore: String,
        lockedArchitectModelAfter: String,
        rollbackWorktree: () -> Unit = {},
    ) {
        if (allowAutoMerge) {
            runCatching { rollbackWorktree() }
            throw SecurityException("ImmutableCoreGuard: allowAutoMerge asla true olamaz; çalışma ağacı geri alındı.")
        }
        if (lockedArchitectModelBefore.isNotBlank() &&
            !lockedArchitectModelBefore.equals(lockedArchitectModelAfter, ignoreCase = false)
        ) {
            runCatching { rollbackWorktree() }
            throw SecurityException(
                "ImmutableCoreGuard: Kilitli architectModel değiştirilemez ($lockedArchitectModelBefore -> $lockedArchitectModelAfter); çalışma ağacı geri alındı.",
            )
        }
    }
}
