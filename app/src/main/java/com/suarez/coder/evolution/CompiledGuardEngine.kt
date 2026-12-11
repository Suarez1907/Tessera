package com.suarez.coder.evolution

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Executable $0 deterministic pre-commit guard types compiled from lessons and failure genomes. */
enum class GuardKind {
    UNBALANCED_DIFF_ARTIFACT,
    CASE_COLLISION_PATH,
    CO_CHANGE_REQUIRED,
    FORBIDDEN_ADDED_REGEX,
}

data class CompiledGuard(
    val id: String,
    val kind: GuardKind,
    val repoScope: String = "*",
    val pathGlob: String = "*",
    val pattern: String = "",
    val companionPath: String = "",
    val triggerRegex: String = "",
    val message: String,
    val blocking: Boolean = true,
    val enabled: Boolean = true,
    val hits: Int = 0,
    val sourceGenomeId: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("kind", kind.name)
        .put("repo", repoScope)
        .put("glob", pathGlob)
        .put("pattern", pattern)
        .put("companion", companionPath)
        .put("trigger", triggerRegex)
        .put("msg", message)
        .put("blocking", blocking)
        .put("enabled", enabled)
        .put("hits", hits)
        .put("genome", sourceGenomeId ?: JSONObject.NULL)
        .put("at", createdAt)

    companion object {
        fun fromJson(o: JSONObject): CompiledGuard = CompiledGuard(
            id = o.getString("id"),
            kind = runCatching { GuardKind.valueOf(o.optString("kind")) }.getOrDefault(GuardKind.FORBIDDEN_ADDED_REGEX),
            repoScope = o.optString("repo", "*"),
            pathGlob = o.optString("glob", "*"),
            pattern = o.optString("pattern"),
            companionPath = o.optString("companion"),
            triggerRegex = o.optString("trigger"),
            message = o.optString("msg"),
            blocking = o.optBoolean("blocking", true),
            enabled = o.optBoolean("enabled", true),
            hits = o.optInt("hits", 0),
            sourceGenomeId = o.optNullableString("genome"),
            createdAt = o.optLong("at", 0L),
        )
    }
}

data class GuardFinding(
    val guard: CompiledGuard,
    val path: String,
    val detail: String,
    val blocking: Boolean,
)

/**
 * Evolution v2 — Compiled Guard Engine ($0 Pre-Commit Enforcement).
 * Compiles prose lessons (`ScopedRule`) and recurring `FailureGenomeRecord`s into fast, deterministic,
 * zero-token code checks executed before commit. Includes built-in universal safety guards and
 * one-time false-alarm bypass on identical retry.
 */
class CompiledGuardEngine(private val file: File? = null) {
    private val guards = LinkedHashMap<String, CompiledGuard>()
    private val bypassedHashes = HashSet<Int>()

    init {
        seedBuiltIns()
        load()
    }

    private fun seedBuiltIns() {
        val seeds = listOf(
            CompiledGuard(
                id = "builtin_diff_markers",
                kind = GuardKind.UNBALANCED_DIFF_ARTIFACT,
                message = "Dosya içinde ham SEARCH/REPLACE veya git conflict işaretçisi (<<<<<<< / >>>>>>>) bırakıldı.",
                blocking = true,
            ),
            CompiledGuard(
                id = "builtin_case_collision",
                kind = GuardKind.CASE_COLLISION_PATH,
                message = "Büyük/küçük harf çakışmalı çift dosya yolu tespit edildi (ör. FooBar.kt vs Foobar.kt).",
                blocking = true,
            ),
        )
        for (s in seeds) guards.putIfAbsent(s.id, s)
    }

    @Synchronized
    fun all(): List<CompiledGuard> = guards.values.toList()

    @Synchronized
    fun active(): List<CompiledGuard> = guards.values.filter { it.enabled }

    @Synchronized
    fun setEnabled(id: String, enabled: Boolean): Boolean {
        val cur = guards[id] ?: return false
        guards[id] = cur.copy(enabled = enabled)
        save()
        return true
    }

    @Synchronized
    fun upsert(guard: CompiledGuard): CompiledGuard {
        val existing = guards[guard.id]
        val next = if (existing != null) {
            guard.copy(hits = existing.hits, enabled = existing.enabled, createdAt = existing.createdAt)
        } else guard
        guards[next.id] = next
        save()
        return next
    }

    /**
     * Deterministically compiles prose [ScopedRule]s and recurring [FailureGenomeRecord]s into executable guards.
     * Returns newly synthesized guards.
     */
    @Synchronized
    fun compileFrom(
        genomes: List<FailureGenomeRecord>,
        scopedRules: List<ScopedRule>,
    ): List<CompiledGuard> {
        val added = ArrayList<CompiledGuard>()

        // 1. Compile co-change rules from ScopedRule prose (e.g. "Settings.kt ... SettingsScreen.kt must stay in sync")
        val fileMentionRe = Regex("\\b([A-Za-z0-9_]+\\.(kt|kts|java|ts|tsx|py|json))\\b")
        for (rule in scopedRules.filter { !it.archived }) {
            val text = rule.ruleText
            val lower = text.lowercase()
            if (lower.contains("stay in sync") || lower.contains("senkron") || lower.contains("birlikte güncelle")) {
                val files = fileMentionRe.findAll(text).map { it.groupValues[1] }.distinct().toList()
                if (files.size == 2) {
                    val id = "cochange_${files[0].lowercase()}_${files[1].lowercase()}".replace(Regex("[^a-z0-9_]"), "_")
                    if (id !in guards) {
                        val g = CompiledGuard(
                            id = id,
                            kind = GuardKind.CO_CHANGE_REQUIRED,
                            repoScope = rule.repo.ifBlank { "*" },
                            pathGlob = "*${files[0]}",
                            companionPath = files[1],
                            triggerRegex = "^\\s*var\\s+\\w+",
                            message = "${files[0]} içinde yeni ayar alanı eklendi; ${files[1]} senkron kontrol edilmeli (${text.take(100)}).",
                            blocking = false, // Advisory co-change warning unless explicitly forced
                        )
                        guards[id] = g
                        added += g
                    }
                }
            }
        }

        // 2. Compile unresolved symbol / forbidden call patterns from recurring CI_COMPILE_REGRESSION genomes
        val unresolvedRe = Regex("Unresolved reference:?\\s*['`\"]?([A-Za-z_][A-Za-z0-9_]{3,})['`\"]?", RegexOption.IGNORE_CASE)
        for (gen in genomes) {
            if (gen.occurrences < 2 && gen.sessionIds.size < 2) continue
            if (gen.axis == FailureAxis.CI_COMPILE_REGRESSION) {
                val sym = unresolvedRe.find(gen.signature)?.groupValues?.getOrNull(1)
                if (sym != null && sym !in COMMON_IDENTIFIERS) {
                    val id = "unresolved_${sym.lowercase()}"
                    if (id !in guards) {
                        val esc = Regex.escape(sym)
                        val g = CompiledGuard(
                            id = id,
                            kind = GuardKind.FORBIDDEN_ADDED_REGEX,
                            repoScope = gen.repo.ifBlank { "*" },
                            pathGlob = "*.kt",
                            pattern = "\\b$esc\\b",
                            triggerRegex = "(\\bfun\\s+(?:<[^>]+>\\s+)?(?:[A-Za-z0-9_<>?]+\\.)?$esc\\b|\\b(?:class|interface|object|typealias|val|var)\\s+$esc\\b|^\\s*import\\s+[\\w.]*\\b$esc\\b)",
                            message = "`$sym` sembolü önceki ${gen.occurrences} CI derlemesinde tanımsız referans hatası üretti; tanımını veya import'unu aynı commit'e ekleyin.",
                            blocking = true,
                            sourceGenomeId = gen.genomeId,
                        )
                        guards[id] = g
                        added += g
                    }
                }
            }
        }

        if (added.isNotEmpty()) save()
        return added
    }

    /**
     * Evaluates active guards against [changes] (`(path, before, after)`) and optional [existingRepoPaths].
     * If [allowRetryBypass] is true, repeating the exact same change after a block downgrades it once.
     */
    @Synchronized
    fun evaluate(
        repo: String,
        changes: List<Triple<String, String?, String?>>,
        existingRepoPaths: Collection<String> = emptyList(),
        allowRetryBypass: Boolean = true,
    ): List<GuardFinding> {
        if (changes.isEmpty()) return emptyList()
        val activeGuards = active().filter { repoMatches(it.repoScope, repo) }
        if (activeGuards.isEmpty()) return emptyList()

        val changeFingerprint = changes.joinToString("|") { "${it.first}:${it.third?.hashCode() ?: 0}" }.hashCode()
        val retryBypassed = allowRetryBypass && !bypassedHashes.add(changeFingerprint)

        val changedPaths = changes.filter { it.third != null }.map { it.first }
        val allKnownPaths = (existingRepoPaths + changedPaths).distinct()
        val findings = ArrayList<GuardFinding>()
        var dirty = false

        for (g in activeGuards) {
            when (g.kind) {
                GuardKind.UNBALANCED_DIFF_ARTIFACT -> {
                    for ((path, _, after) in changes) {
                        if (after == null || path.endsWith(".md")) continue
                        val hit = after.lineSequence().firstOrNull { line ->
                            val t = line.trim()
                            t == "<<<<<<< SEARCH" || t == ">>>>>>> REPLACE" || t.startsWith("<<<<<<< HEAD")
                        }
                        if (hit != null) {
                            bumpHit(g.id).also { dirty = true }
                            findings += GuardFinding(g, path, "${g.message} (`${hit.trim()}`)", blocking = true)
                        }
                    }
                }

                GuardKind.CASE_COLLISION_PATH -> {
                    for ((path, before, after) in changes) {
                        if (after == null || before != null) continue // only newly created files collide
                        val twin = allKnownPaths.firstOrNull { other -> other != path && other.equals(path, ignoreCase = true) }
                        if (twin != null) {
                            bumpHit(g.id).also { dirty = true }
                            findings += GuardFinding(
                                g,
                                path,
                                "${g.message} Yeni `$path`, mevcut `$twin` ile yalnızca harf büyüklüğü açısından ayrılıyor.",
                                blocking = !retryBypassed && g.blocking,
                            )
                        }
                    }
                }

                GuardKind.CO_CHANGE_REQUIRED -> {
                    for ((path, before, after) in changes) {
                        if (after == null || after == before || !globMatches(g.pathGlob, path)) continue
                        val addedLines = addedLines(before, after)
                        val triggered = g.triggerRegex.isBlank() ||
                            runCatching { Regex(g.triggerRegex, RegexOption.MULTILINE).containsMatchIn(addedLines) }.getOrDefault(false)
                        val companionTouched = changedPaths.any { it.endsWith(g.companionPath, ignoreCase = true) }
                        if (triggered && !companionTouched) {
                            bumpHit(g.id).also { dirty = true }
                            findings += GuardFinding(g, path, g.message, blocking = !retryBypassed && g.blocking)
                        }
                    }
                }

                GuardKind.FORBIDDEN_ADDED_REGEX -> {
                    if (g.pattern.isBlank()) continue
                    val re = runCatching { Regex(g.pattern) }.getOrNull() ?: continue
                    val defRe = g.triggerRegex.takeIf { it.isNotBlank() }?.let { runCatching { Regex(it, RegexOption.MULTILINE) }.getOrNull() }
                    val definedInCommit = defRe != null && changes.any { (_, _, a) -> a != null && defRe.containsMatchIn(a) }
                    if (definedInCommit) continue
                    for ((path, before, after) in changes) {
                        if (after == null || after == before || !globMatches(g.pathGlob, path)) continue
                        val added = addedLines(before, after)
                        val match = re.find(added) ?: continue
                        bumpHit(g.id).also { dirty = true }
                        findings += GuardFinding(
                            g,
                            path,
                            "${g.message} (eşleşen: `${match.value.take(60)}`)",
                            blocking = !retryBypassed && g.blocking,
                        )
                    }
                }
            }
        }

        if (dirty) save()
        return findings
    }

    private fun bumpHit(id: String) {
        guards[id]?.let { guards[id] = it.copy(hits = it.hits + 1) }
    }

    private fun load() {
        val f = file ?: return
        if (!f.isFile) return
        val arr = runCatching { JSONArray(f.readText()) }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            runCatching { CompiledGuard.fromJson(o) }.getOrNull()?.let { guards[it.id] = it }
        }
    }

    private fun save() {
        val f = file ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val arr = JSONArray()
            guards.values.forEach { arr.put(it.toJson()) }
            f.writeText(arr.toString())
        }
    }

    companion object {
        private val COMMON_IDENTIFIERS = setOf("it", "this", "result", "value", "data", "state", "context", "error", "list")

        private fun repoMatches(scope: String, repo: String): Boolean =
            scope.isBlank() || scope == "*" || scope.equals(repo, ignoreCase = true)

        /**
         * `*` matches within one path segment, `**` across segments, `?` one character. (Regex.escape wraps the whole
         * glob in \Q...\E, so replacing "\\*" in its output never matched anything and every scoped guard was dead.)
         */
        internal fun globToRegex(glob: String): Regex {
            val sb = StringBuilder("^")
            var i = 0
            while (i < glob.length) {
                val c = glob[i]
                when {
                    c == '*' && i + 1 < glob.length && glob[i + 1] == '*' -> { sb.append(".*"); i++ }
                    c == '*' -> sb.append("[^/]*")
                    c == '?' -> sb.append("[^/]")
                    else -> sb.append(Regex.escape(c.toString()))
                }
                i++
            }
            return Regex(sb.append('$').toString(), RegexOption.IGNORE_CASE)
        }

        internal fun globMatches(glob: String, path: String): Boolean {
            if (glob.isBlank() || glob == "*") return true
            val r = globToRegex(glob)
            return r.matches(path) || r.matches(path.substringAfterLast('/'))
        }

        private fun addedLines(before: String?, after: String): String {
            val old = before?.lines()?.toSet().orEmpty()
            return after.lines().filter { it !in old }.joinToString("\n")
        }

        fun formatReport(findings: List<GuardFinding>): String = buildString {
            for (f in findings) {
                append(if (f.blocking) "[ENGEL] " else "[UYARI] ")
                append(f.path).append(" (").append(f.guard.id).append("): ").append(f.detail).append('\n')
            }
        }.trim()
    }
}
