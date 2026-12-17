package com.suarez.coder.gardener

import com.suarez.coder.security.SecretDetector
import java.io.File
import java.security.MessageDigest

/**
 * Deterministic, pure-JVM static scanner. No Android imports, no network,
 * no clock/randomness: same input tree always yields the same ordered findings.
 * Secret values are ALWAYS redacted in evidence snippets and fingerprints.
 */
class RedTeamStaticScanner {
    @JvmOverloads
    fun scan(
        root: File,
        config: GardenerRunConfig,
        includeTestFiles: Boolean = false,
    ): List<GardenerFinding> {
        if (!root.exists()) return emptyList()
        val files =
            if (root.isFile) {
                listOf(root)
            } else {
                root
                    .walkTopDown()
                    .onEnter { dir -> dir.name !in SKIP_DIRS }
                    .filter { it.isFile && it.extension.lowercase() in SCANNABLE_EXTENSIONS }
                    .toList()
            }
        val findings = ArrayList<GardenerFinding>()
        for (file in files) {
            val rel = relativePath(root, file)
            // Repository scans cover production sources only by default.
            // Callers may opt in via includeTestFiles = true; direct scanText calls remain unchanged.
            if (root.isDirectory && !includeTestFiles && isTestFixture(rel, file.name)) continue
            val text =
                try {
                    file.readText(Charsets.UTF_8)
                } catch (_: Exception) {
                    continue
                }
            if (text.contains('\u0000')) continue // binary guard
            val suppressSecretAndTls = (!includeTestFiles && isTestFixture(rel, file.name)) || isRuleDefinitionFile(file.name)
            findings +=
                scanText(rel, text, config.mode).filter { f ->
                    !(
                        suppressSecretAndTls &&
                            (f.category == GardenerCategory.SECRET_LEAK || f.category == GardenerCategory.INSECURE_TLS)
                    )
                }
        }
        return applyLimitsAndSort(findings, config)
    }

    /** Directory scan entry point; skips test sources by default unless [includeTestFiles] is true. */
    @JvmOverloads
    fun scanDirectory(
        root: File,
        config: GardenerRunConfig = GardenerRunConfig(repo = root.name.ifBlank { "local/repo" }),
        includeTestFiles: Boolean = false,
    ): List<GardenerFinding> = scan(root, config, includeTestFiles)

    /** Scan in-memory content (used by tests and callers with already-loaded sources). */
    fun scanText(
        filePath: String,
        content: String,
        mode: GardenerRunMode = GardenerRunMode.FULL_OVERNIGHT,
    ): List<GardenerFinding> {
        val out = ArrayList<GardenerFinding>()
        val lines = content.lines()
        lines.forEachIndexed { idx, rawLine ->
            val lineNo = idx + 1
            val line = rawLine.trim()
            if (line.isEmpty()) return@forEachIndexed
            val commentOnly = isCommentOnlyLine(line)
            // Scanner/auditor rules contain vulnerability signatures as data, not executable behavior.
            // This suppresses only non-secret rules; secret detection below must never be bypassed.
            val patternMatcherLine = isPatternMatcherLine(line)
            val quotedLiteralLine = isQuotedMessageLine(line)

            // SECRET_LEAK (CRITICAL) — checked first; evidence is redacted.
            if (!commentOnly) {
                secretMatch(line, patternMatcherLine)?.let { (redacted, _) ->
                    out +=
                        finding(
                            GardenerCategory.SECRET_LEAK,
                            GardenerSeverity.CRITICAL,
                            filePath,
                            lineNo,
                            "Hardcoded secret / credential",
                            redacted,
                            "Sırrı kaynaktan kaldır, secret manager/env kullan ve sızan değeri rotate et.",
                            false,
                            redacted,
                        )
                    return@forEachIndexed
                }
            }
            if (mode != GardenerRunMode.REPO_HYGIENE_ONLY && !commentOnly && !patternMatcherLine && !quotedLiteralLine) {
                when {
                    line.contains("Runtime.getRuntime().exec(") -> {
                        out +=
                            finding(
                                GardenerCategory.COMMAND_INJECTION,
                                GardenerSeverity.HIGH,
                                filePath,
                                lineNo,
                                "Runtime.exec ile komut çalıştırma",
                                snippet(line),
                                "Komutları argüman listesiyle çalıştır; shell yorumlamasından kaçın.",
                                false,
                                line,
                            )
                    }

                    isShellProcessBuilder(line) -> {
                        out +=
                            finding(
                                GardenerCategory.COMMAND_INJECTION,
                                GardenerSeverity.HIGH,
                                filePath,
                                lineNo,
                                "ProcessBuilder ile shell (-c) çalıştırma",
                                snippet(line),
                                "Shell kullanma; komutu ve argümanları ayrı liste öğeleri olarak ver.",
                                false,
                                line,
                            )
                    }

                    line.contains("ObjectInputStream") || line.contains("readObject(") -> {
                        out +=
                            finding(
                                GardenerCategory.UNSAFE_DESERIALIZATION,
                                GardenerSeverity.HIGH,
                                filePath,
                                lineNo,
                                "Güvensiz deserialization (ObjectInputStream/readObject)",
                                snippet(line),
                                "Java native deserialization kullanma; güvenli format (JSON/protobuf) + şema doğrulama kullan.",
                                false,
                                line,
                            )
                    }

                    isInsecureTls(line, lines, idx) -> {
                        out +=
                            finding(
                                GardenerCategory.INSECURE_TLS,
                                GardenerSeverity.CRITICAL,
                                filePath,
                                lineNo,
                                "Güvensiz TLS doğrulaması devre dışı",
                                snippet(line),
                                "Varsayılan hostname verifier ve trust manager kullan; sertifika doğrulamasını aç.",
                                false,
                                line,
                            )
                    }

                    isPathTraversal(line) -> {
                        out +=
                            finding(
                                GardenerCategory.PATH_TRAVERSAL,
                                GardenerSeverity.HIGH,
                                filePath,
                                lineNo,
                                "Doğrulanmamış kullanıcı yolu ile File oluşturma",
                                snippet(line),
                                "Yolu canonicalize et ve izinli kök dizin altında olduğunu doğrula.",
                                false,
                                line,
                            )
                    }
                }
            }
            if (mode != GardenerRunMode.RED_TEAM_ONLY && !patternMatcherLine && !quotedLiteralLine) {
                when {
                    line.startsWith("@Ignore") || line.startsWith("@Disabled") -> {
                        out +=
                            finding(
                                GardenerCategory.IGNORED_TEST,
                                GardenerSeverity.MEDIUM,
                                filePath,
                                lineNo,
                                "Devre dışı bırakılmış test (@Ignore/@Disabled)",
                                snippet(line),
                                "Testi düzeltip yeniden etkinleştir veya gerekçesini belgeleyip kaldır.",
                                true,
                                line,
                            )
                    }

                    STALE_TODO_REGEX.containsMatchIn(line) -> {
                        out +=
                            finding(
                                GardenerCategory.STALE_TODO,
                                GardenerSeverity.LOW,
                                filePath,
                                lineNo,
                                if (line.contains("FIXME")) "FIXME işareti" else "TODO işareti",
                                snippet(line),
                                "TODO/FIXME'yi iş öğesine çevir veya şimdi çöz.",
                                true,
                                line,
                            )
                    }

                    line.contains("if (false)") || line.contains("if(false)") ||
                        line.contains("while (false)") || line.contains("while(false)") -> {
                        out +=
                            finding(
                                GardenerCategory.DEAD_CODE,
                                GardenerSeverity.INFO,
                                filePath,
                                lineNo,
                                "Ölü kod: koşul her zaman false",
                                snippet(line),
                                "Ulaşılamaz bloğu kaldır.",
                                true,
                                line,
                            )
                    }
                }
            }
        }
        return out
    }

    private fun isCommentOnlyLine(line: String): Boolean = line.startsWith("//") || line.startsWith("/*") || line.startsWith("*")

    private fun isPatternMatcherLine(line: String): Boolean =
        line.contains(".contains(\"") ||
            line.contains(".contains('") ||
            PATTERN_MATCHER_REGEX.containsMatchIn(line)

    private fun isQuotedMessageLine(line: String): Boolean =
        QUOTED_LITERAL_LINE_REGEX.matches(line)

    private fun isTestFixture(
        relPath: String,
        fileName: String,
    ): Boolean {
        val normalized = ("/" + relPath.replace('\\', '/')).lowercase()
        return normalized.contains("/src/test/") ||
            normalized.contains("/src/androidtest/") ||
            normalized.contains("/test/") ||
            normalized.contains("/androidtest/") ||
            fileName.endsWith("Test.kt") ||
            fileName.endsWith("Test.java")
    }

    private fun isRuleDefinitionFile(fileName: String): Boolean =
        fileName == "RedTeamStaticScanner.kt" || fileName == "StoreComplianceAuditor.kt"

    private fun applyLimitsAndSort(
        findings: List<GardenerFinding>,
        config: GardenerRunConfig,
    ): List<GardenerFinding> {
        val sorted =
            findings.sortedWith(
                compareBy<GardenerFinding> { it.severity.ordinal }
                    .thenBy { it.filePath }
                    .thenBy { it.lineNumber }
                    .thenBy { it.category.name }
                    .thenBy { it.id },
            )
        val counts = HashMap<GardenerCategory, Int>()
        return sorted.filter { f ->
            val n = (counts[f.category] ?: 0) + 1
            counts[f.category] = n
            n <= config.maxFindingsPerCategory
        }
    }

    private fun finding(
        category: GardenerCategory,
        severity: GardenerSeverity,
        filePath: String,
        lineNumber: Int,
        title: String,
        evidence: String,
        hint: String,
        autoFix: Boolean,
        normalizedSource: String,
    ): GardenerFinding {
        val normalized = normalizedSource.trim().replace(Regex("\\s+"), " ")
        val fingerprint = sha256("$category|$filePath|$normalized")
        return GardenerFinding(
            id = "gardener-" + fingerprint.take(16),
            category = category,
            severity = severity,
            filePath = filePath,
            lineNumber = lineNumber,
            title = title,
            evidenceSnippet = evidence.take(200),
            remediationHint = hint,
            fingerprint = fingerprint,
            autoFixEligible = autoFix,
        )
    }

    private fun snippet(line: String): String = line.trim().take(200)

    /** Returns redacted line if a high-signal secret pattern matches; never returns the raw secret. */
    private fun secretMatch(
        line: String,
        patternMatcherLine: Boolean = false,
    ): Pair<String, String>? {
        // Private key block header (ignore detector predicates checking for "BEGIN" / "PRIVATE KEY")
        if (!patternMatcherLine && line.contains("BEGIN") && line.contains("PRIVATE KEY")) {
            return "***REDACTED***" to "private-key"
        }
        // Well-known token shapes
        val tokenPatterns =
            listOf(
                Regex("""gh[pousr]_[A-Za-z0-9]{20,}"""),
                Regex("""AKIA[0-9A-Z]{16}"""),
                Regex("""sk-[A-Za-z0-9_-]{16,}"""),
                Regex("""xox[baprs]-[A-Za-z0-9-]{10,}"""),
            )
        for (p in tokenPatterns) {
            val m = p.find(line) ?: continue
            return line.replace(m.value, "***REDACTED***").take(200) to "token"
        }
        SecretDetector.find(line).firstOrNull()?.let { return SecretDetector.mask(line).take(200) to "token" }
        // Assignment: apiKey/token/secret/password = "long-value"
        val assign =
            Regex(
                """(?i)\b(api[_-]?key|access[_-]?token|auth[_-]?token|secret|password|passwd|private[_-]?key)\b\s*[:=]\s*["']([^"']{8,})["']""",
            ).find(line)
        if (assign != null) {
            val value = assign.groupValues[2]
            // Skip obvious placeholders
            val lower = value.lowercase()
            if (lower.contains("example") || lower.contains("placeholder") || lower.contains("your-") ||
                lower.contains("changeme") || lower == "null" || value.all { it == '*' }
            ) {
                return null
            }
            return line.replace(value, "***REDACTED***").take(200) to "assignment"
        }
        return null
    }

    private fun isShellProcessBuilder(line: String): Boolean {
        if (!line.contains("ProcessBuilder")) return false
        return line.contains("\"-c\"") || line.contains("'-c'") ||
            line.contains("\"sh\"") || line.contains("\"bash\"") ||
            line.contains("/bin/sh") || line.contains("/bin/bash") ||
            // Kotlin/Java string interpolation inside the ProcessBuilder call
            Regex("""ProcessBuilder\([^)]*\$""").containsMatchIn(line)
    }

    private fun isInsecureTls(
        line: String,
        lines: List<String>,
        idx: Int,
    ): Boolean {
        if (line.contains("ALLOW_ALL_HOSTNAME_VERIFIER") || line.contains("NoopHostnameVerifier")) return true
        if (line.contains("trustAll", ignoreCase = true) || line.contains("TrustAll")) return true
        if (line.contains("checkServerTrusted")) {
            // Empty body on same line, or empty body in following lines.
            if (Regex("""checkServerTrusted\([^)]*\)\s*\{\s*\}""").containsMatchIn(line)) return true
            val window = lines.subList(idx, minOf(lines.size, idx + 4)).joinToString(" ")
            if (Regex("""checkServerTrusted\([^)]*\)\s*\{\s*\}""").containsMatchIn(window)) return true
            if (Regex("""checkServerTrusted\([^)]*\)\s*\{\s*//""").containsMatchIn(window)) return true
        }
        return false
    }

    private fun isPathTraversal(line: String): Boolean {
        // Safe when the same line already canonicalizes the resolved path.
        if (CANONICALIZATION_REGEX.containsMatchIn(line)) return false
        // File(<variable>) where variable looks user-controlled; literal paths are fine.
        val m = Regex("""\bFile\(\s*([A-Za-z_][A-Za-z0-9_.]*)\s*[,)]""").find(line) ?: return false
        val arg = m.groupValues[1]
        if (arg.startsWith("\"") || arg.startsWith("'")) return false
        val lower = arg.lowercase()
        return lower.contains("user") || lower.contains("input") || lower.contains("request") ||
            lower == "path" || lower.endsWith("path") || lower.contains("param")
    }

    private fun relativePath(
        root: File,
        file: File,
    ): String {
        val rootPath = root.canonicalPath
        val filePath = file.canonicalPath
        val rel = if (filePath.startsWith(rootPath)) filePath.removePrefix(rootPath).trimStart('/', '\\') else file.name
        return rel.replace('\\', '/')
    }

    private fun sha256(input: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    companion object {
        val SCANNABLE_EXTENSIONS = setOf("kt", "java", "kts", "xml", "json", "properties", "sh")
        val SKIP_DIRS = setOf(".git", "build", ".gradle", "node_modules", ".idea")
        private val PATTERN_MATCHER_REGEX = Regex("""\b(Regex|Pattern\.compile)\s*\(""")
        private val QUOTED_LITERAL_LINE_REGEX = Regex("""^"(?:[^"\\]|\\.)*"[,)]?$""")
        private val STALE_TODO_REGEX = Regex("""\b(TODO|FIXME)\b""")
        private val CANONICALIZATION_REGEX =
            Regex("""\??\.(canonicalFile|canonicalPath|getCanonicalFile\s*\(|getCanonicalPath\s*\(|toRealPath\s*\()""")
    }
}
