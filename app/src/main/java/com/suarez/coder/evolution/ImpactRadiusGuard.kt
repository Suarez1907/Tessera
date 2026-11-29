package com.suarez.coder.evolution

import com.suarez.coder.context.RepoDependencyGraph
import com.suarez.coder.context.SymbolIndexer
import java.util.regex.Pattern

/**
 * İmza Değişim Etki Yarıçapı Koruyucusu (Impact Radius Guard).
 *
 * Public `fun` / `data class` / `constructor` imzası değiştiğinde:
 *   - SymbolIndexer / RepoDependencyGraph üzerinden tüm çağrı noktalarını
 *     (`dosya:satır`) bulur
 *   - Varsayılan değer (`= ...`) eklenmediyse VE çağrılar güncellenmediyse
 *     çağrı listesini modele vererek commit'i engeller
 */
class ImpactRadiusGuard(
    private val symbolIndexer: SymbolIndexer,
    private val repoGraph: RepoDependencyGraph,
) {
    data class SignatureChange(
        val path: String,
        val symbolName: String,
        val kind: String,
        val oldSignature: String,
        val newSignature: String,
        val hasDefaultValues: Boolean,
        val callSites: List<CallSite>,
        val unupdatedCallSites: List<CallSite>,
    )

    data class CallSite(
        val path: String,
        val line: Int,
        val kind: String,
        val context: String,
    )

    data class Result(
        val blocked: Boolean,
        val changes: List<SignatureChange>,
        val message: String,
    ) {
        val callSiteSummary: String
            get() = changes.flatMap { it.unupdatedCallSites }
                .joinToString(", ") { "${it.path}:${it.line}" }
                .ifBlank { "yok" }
    }

    fun check(changes: List<Triple<String, String?, String?>>): Result {
        val signatureChanges = mutableListOf<SignatureChange>()

        for ((path, before, after) in changes) {
            if (after == null || before == after) continue
            if (!isKotlinOrJava(path)) continue
            signatureChanges.addAll(detectSignatureChanges(path, before, after))
        }

        if (signatureChanges.isEmpty()) {
            return Result(false, emptyList(), "İmza değişikliği tespit edilmedi.")
        }

        val problematicChanges = mutableListOf<SignatureChange>()
        for (change in signatureChanges) {
            val callSites = findCallSites(change.path, change.symbolName)
            val unupdated = callSites.filter { !isCallerUpdated(it, changes) }
            if (!change.hasDefaultValues && unupdated.isNotEmpty()) {
                problematicChanges.add(change.copy(callSites = callSites, unupdatedCallSites = unupdated))
            }
        }

        if (problematicChanges.isEmpty()) {
            return Result(false, signatureChanges, "Tüm imza değişikliklerinde varsayılan değerler var veya çağrı siteleri güncellenmiş.")
        }

        val msg = buildString {
            append("İmza Değişim Etki Yarıçapı Koruyucusu commit'i durdurdu:\n")
            for (pc in problematicChanges) {
                append("- ${pc.path}:${pc.symbolName} (${pc.kind}) imzası değişti, varsayılan değer YOK.\n")
                append("  Güncellenmeyen ${pc.unupdatedCallSites.size} çağrı sitesi: ")
                append(pc.unupdatedCallSites.joinToString(", ") { "${it.path}:${it.line}" })
                append("\n")
            }
            append("Lütfen ya:\n  1. Yeni parametrelere varsayılan değer ekleyin.\n")
            append("  2. VEYA tüm çağrı sitelerini güncelleyin.")
        }

        return Result(true, problematicChanges, msg)
    }

    private fun isKotlinOrJava(path: String): Boolean {
        val ext = path.substringAfterLast('.', "").lowercase()
        return ext in setOf("kt", "kts", "java")
    }

    private fun detectSignatureChanges(path: String, before: String?, after: String): List<SignatureChange> {
        val changes = mutableListOf<SignatureChange>()
        val beforeText = before ?: ""

        val funPattern = Pattern.compile(
            "(?m)^(\\s*)((public|private|internal|protected|open|abstract|suspend|inline|operator|override|tailrec|external|actual|expect)\\s+)*fun\\s+(<[^>]+>\\s+)?(\\w+)\\s*\\(([^)]*)\\)"
        )
        val dataClassPattern = Pattern.compile(
            "(?m)^(\\s*)((public|private|internal)\\s+)*data\\s+class\\s+(\\w+)\\s*\\(([^)]*)\\)"
        )
        val classPattern = Pattern.compile(
            "(?m)^(\\s*)((public|private|internal|open|abstract|sealed)\\s+)*class\\s+(\\w+)\\s*\\(([^)]*)\\)"
        )

        for (pattern in listOf(funPattern, dataClassPattern, classPattern)) {
            val beforeMatches = mutableMapOf<String, String>()
            val afterMatches = mutableMapOf<String, String>()

            var matcher = pattern.matcher(beforeText)
            while (matcher.find()) {
                val name = matcher.group(matcher.groupCount() - 1)
                val params = matcher.group(matcher.groupCount())
                if (name != null && params != null) beforeMatches[name] = params
            }

            matcher = pattern.matcher(after)
            while (matcher.find()) {
                val name = matcher.group(matcher.groupCount() - 1)
                val params = matcher.group(matcher.groupCount())
                if (name != null && params != null) afterMatches[name] = params
            }

            for ((name, newParams) in afterMatches) {
                val oldParams = beforeMatches[name]
                if (oldParams != null && oldParams != newParams) {
                    val kind = when (pattern) {
                        funPattern -> "fun"
                        dataClassPattern -> "data class"
                        else -> "constructor"
                    }
                    changes.add(
                        SignatureChange(
                            path = path,
                            symbolName = name,
                            kind = kind,
                            oldSignature = "($oldParams)",
                            newSignature = "($newParams)",
                            hasDefaultValues = hasDefaultValues(newParams),
                            callSites = emptyList(),
                            unupdatedCallSites = emptyList(),
                        )
                    )
                }
            }
        }
        return changes
    }

    private fun hasDefaultValues(params: String): Boolean =
        params.split(",").map { it.trim() }.filter { it.isNotBlank() }.any { it.contains("=") }

    private fun findCallSites(changedPath: String, symbolName: String): List<CallSite> {
        val impacts = repoGraph.impact(changedPath, symbolName)
        return impacts.map { impact ->
            val source = repoGraph.source(impact.path) ?: ""
            val lineContent = source.lines().getOrNull(impact.line - 1)?.trim() ?: ""
            CallSite(path = impact.path, line = impact.line, kind = impact.kind, context = lineContent.take(120))
        }
    }

    private fun isCallerUpdated(caller: CallSite, changes: List<Triple<String, String?, String?>>): Boolean {
        for ((path, before, after) in changes) {
            if (path != caller.path || after == null) continue
            val beforeLines = before?.lines().orEmpty().toSet()
            val afterLines = after.lines().toSet()
            if (caller.context.isNotBlank() && caller.context in beforeLines && caller.context !in afterLines) return true
        }
        return false
    }

    companion object {
        fun createDefault(): ImpactRadiusGuard {
            val graph = RepoDependencyGraph()
            return ImpactRadiusGuard(SymbolIndexer(graph), graph)
        }
    }
}
