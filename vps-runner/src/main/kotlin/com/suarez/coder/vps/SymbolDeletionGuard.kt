package com.suarez.coder.vps

import java.util.regex.Pattern

/**
 * Guards against accidental removal of top-level symbols when writing files.
 * Detects common module/export/class declarations and blocks writes that would
 * drop them without surgical edits.
 */
object SymbolDeletionGuard {
    data class Symbol(
        val name: String,
        val kind: String,
    )

    private val rustModPattern = Pattern.compile(
        """^\s*(pub\s+mod|mod)\s+([A-Za-z0-9_]+)\s*;\s*$""",
        Pattern.MULTILINE,
    )

    private val tsExportPattern = Pattern.compile(
        """^\s*export\s+(?:default\s+)?(?:function|class|const|type|interface)\s+([A-Za-z0-9_$]+)""",
        Pattern.MULTILINE,
    )

    private val ktTopLevelPattern = Pattern.compile(
        """^\s*(?:public\s+|internal\s+|private\s+|sealed\s+|data\s+|enum\s+|annotation\s+|inline\s+|value\s+)?(?:class|object|interface)\s+([A-Za-z0-9_]+)""",
        Pattern.MULTILINE,
    )

    data class Result(
        val blocked: Boolean,
        val removedSymbols: List<Symbol>,
        val message: String?,
    )

    fun rejectionReason(
        path: String,
        before: String?,
        after: String,
        allowDestructiveShrink: Boolean = false,
    ): String? {
        if (before == null || allowDestructiveShrink) return null
        val res = check(path, before, after)
        return if (res.blocked) res.message else null
    }

    fun check(
        path: String,
        oldContent: String,
        newContent: String,
    ): Result {
        if (isTestFile(path)) {
            return Result(false, emptyList(), null)
        }

        val oldSymbols = extractSymbols(oldContent, path)
        val newSymbols = extractSymbols(newContent, path).associateBy { it.name to it.kind }.toMutableMap()

        val removed = mutableListOf<Symbol>()
        for (sym in oldSymbols) {
            val key = sym.name to sym.kind
            if (!newSymbols.containsKey(key)) {
                removed.add(sym)
            }
        }

        if (removed.isEmpty()) {
            return Result(false, emptyList(), null)
        }

        val msg = buildMessage(path, removed)
        return Result(true, removed, msg)
    }

    private fun isTestFile(path: String): Boolean {
        val p = path.lowercase()
        return p.contains("/test/") || p.contains("test.") || p.endsWith("_test.kt") ||
            p.endsWith("_test.rs") || p.endsWith(".spec.ts") || p.endsWith(".test.ts") ||
            p.endsWith(".spec.js") || p.endsWith(".test.js")
    }

    private fun extractSymbols(content: String, path: String): List<Symbol> {
        val symbols = mutableListOf<Symbol>()
        val lower = path.lowercase()

        if (lower.endsWith(".rs")) {
            rustModPattern.matcher(content).results().forEach { m ->
                val kind = m.group(1).replace("\\s+".toRegex(), " ")
                symbols.add(Symbol(m.group(2), kind))
            }
        } else if (lower.endsWith(".ts") || lower.endsWith(".tsx") || lower.endsWith(".js") || lower.endsWith(".jsx")) {
            tsExportPattern.matcher(content).results().forEach { m ->
                symbols.add(Symbol(m.group(1), "export"))
            }
        } else if (lower.endsWith(".kt")) {
            ktTopLevelPattern.matcher(content).results().forEach { m ->
                symbols.add(Symbol(m.group(1), "top-level"))
            }
        }
        return symbols.distinctBy { it.name to it.kind }
    }

    private fun buildMessage(path: String, removed: List<Symbol>): String {
        val sb = StringBuilder()
        sb.append("SymbolDeletionGuard blocked write to $path: detected removal of top-level symbol(s):\n")
        removed.forEach { sym ->
            sb.append("- ${sym.kind} ${sym.name}\n")
        }
        sb.append("Use surgical edits (patch_file/apply_patch) instead of dropping unrelated modules/classes.")
        return sb.toString()
    }
}
