package com.suarez.coder.vps.harness

import java.io.File

/**
 * P21b: turns raw kotlinc/javac errors into a compact (<= 15 lines) repair card listing the real
 * declarations of the offending symbol, so a cheap model can fix the error in one turn.
 *
 * Feature flag `TESSERA_SURGICAL_COMPILE_CARD=on`, default OFF. Fail-open: [build] returns null on
 * any problem (flag off, nothing recognized, exception); callers keep the original log.
 */
object SurgicalCompileErrorCard {
    const val ENV_FLAG = "TESSERA_SURGICAL_COMPILE_CARD"
    const val MAX_LINES = 15
    private const val MAX_LINE_CHARS = 160
    private const val MAX_CANDIDATES = 5
    private const val MAX_FILES = 3000
    private const val MAX_FILE_BYTES = 512L * 1024
    private val SKIP_DIRS = setOf("build", ".git", ".gradle", "node_modules", "out", ".idea")

    enum class Kind { UNRESOLVED_REFERENCE, TYPE_MISMATCH, TOO_MANY_ARGUMENTS, NO_VALUE_PASSED }

    data class ParsedError(
        val kind: Kind,
        val message: String,
        val file: String?,
        val line: Int?,
        val symbol: String?,
    )

    fun isEnabled(env: Map<String, String> = System.getenv()): Boolean =
        try {
            env[ENV_FLAG]?.trim()?.equals("on", ignoreCase = true) == true
        } catch (_: Exception) {
            false
        }

    /** Returns the card, or null (fail-open) when disabled, nothing matched, or anything threw. */
    fun build(
        compilerOutput: String?,
        sourceDir: File?,
        env: Map<String, String> = System.getenv(),
    ): String? =
        try {
            if (compilerOutput.isNullOrBlank() || !isEnabled(env)) {
                null
            } else {
                val err = parse(compilerOutput, sourceDir)
                if (err == null) null else render(err, sourceDir)
            }
        } catch (_: Exception) {
            null
        }

    /** Returns [card] followed by the original log, or the original log untouched. */
    fun enrich(
        compilerOutput: String,
        sourceDir: File?,
        env: Map<String, String> = System.getenv(),
    ): String {
        val card = build(compilerOutput, sourceDir, env) ?: return compilerOutput
        return card + "\n\n" + compilerOutput
    }

    // kotlinc: "e: file:///a/B.kt:12:5 msg" or "e: /a/B.kt:12:5: msg" or "e: /a/B.kt: (12, 5): msg"
    private val KOTLIN_LOC =
        Regex("""^e:\s+(?:file://)?(\S+?\.kt)(?::|:\s*\()(\d+)(?:[:,]\s*\d+\)?)?:?\s*(.*)$""")
    private val JAVAC_LOC = Regex("""^(\S+?\.java):(\d+):\s*error:\s*(.*)$""")
    private val UNRESOLVED_K = Regex("""Unresolved reference:?\s*'?([A-Za-z_][\w]*)'?""")
    private val NO_VALUE = Regex("""No value passed for parameters?\s*'?([A-Za-z_]\w*)'?""")
    private val FUN_IN_MSG = Regex("""\bfun\s+(?:<[^>]*>\s*)?(?:[\w.<>?]+\.)?([A-Za-z_]\w*)\s*\(""")
    private val JAVAC_SYMBOL = Regex("""^\s*symbol:\s*(?:class|variable|method)\s+([A-Za-z_]\w*)""")
    private val JAVAC_METHOD_APPLIED = Regex("""(?:method|constructor)\s+([A-Za-z_]\w*)\s+in\s""")
    private val CALL_IN_SOURCE = Regex("""([A-Za-z_]\w*)\s*\(""")

    fun parse(
        output: String,
        sourceDir: File?,
    ): ParsedError? {
        val lines = output.lines()
        for ((idx, raw) in lines.withIndex()) {
            val l = raw.trim()
            val km = KOTLIN_LOC.find(l)
            if (km != null) {
                val msg = km.groupValues[3]
                val kind = kindOf(msg) ?: continue
                val file = km.groupValues[1]
                val line = km.groupValues[2].toIntOrNull()
                return ParsedError(kind, msg.take(MAX_LINE_CHARS), file, line, symbolFor(kind, msg, file, line, sourceDir))
            }
            val jm = JAVAC_LOC.find(l)
            if (jm != null) {
                val msg = jm.groupValues[3]
                val file = jm.groupValues[1]
                val line = jm.groupValues[2].toIntOrNull()
                val tail = lines.drop(idx + 1).take(4)
                val kind: Kind
                var sym: String? = null
                when {
                    msg.startsWith("cannot find symbol") -> {
                        kind = Kind.UNRESOLVED_REFERENCE
                        sym = tail.firstNotNullOfOrNull { JAVAC_SYMBOL.find(it)?.groupValues?.get(1) }
                    }
                    msg.startsWith("incompatible types") -> kind = Kind.TYPE_MISMATCH
                    msg.contains("cannot be applied to given types") || msg.contains("actual and formal argument lists differ") -> {
                        kind = if (msg.contains("too many")) Kind.TOO_MANY_ARGUMENTS else Kind.NO_VALUE_PASSED
                        sym = JAVAC_METHOD_APPLIED.find(msg)?.groupValues?.get(1)
                    }
                    else -> continue
                }
                return ParsedError(kind, msg.take(MAX_LINE_CHARS), file, line, sym ?: sourceCallName(file, line, sourceDir))
            }
        }
        return null
    }

    private fun kindOf(msg: String): Kind? =
        when {
            msg.contains("Unresolved reference") -> Kind.UNRESOLVED_REFERENCE
            msg.contains("Type mismatch") -> Kind.TYPE_MISMATCH
            msg.contains("Too many arguments") -> Kind.TOO_MANY_ARGUMENTS
            msg.contains("No value passed for parameter") -> Kind.NO_VALUE_PASSED
            else -> null
        }

    private fun symbolFor(
        kind: Kind,
        msg: String,
        file: String,
        line: Int?,
        sourceDir: File?,
    ): String? =
        when (kind) {
            Kind.UNRESOLVED_REFERENCE -> UNRESOLVED_K.find(msg)?.groupValues?.get(1)
            Kind.TOO_MANY_ARGUMENTS, Kind.NO_VALUE_PASSED ->
                FUN_IN_MSG.find(msg)?.groupValues?.get(1) ?: sourceCallName(file, line, sourceDir)
            Kind.TYPE_MISMATCH -> sourceCallName(file, line, sourceDir)
        }

    private fun resolveFile(
        path: String,
        sourceDir: File?,
    ): File? {
        val direct = File(path)
        if (direct.isFile) return direct
        if (sourceDir == null || !sourceDir.isDirectory) return null
        val rel = File(sourceDir, path)
        if (rel.isFile) return rel
        return sourceFiles(sourceDir).firstOrNull { it.name == direct.name }
    }

    private fun sourceCallName(
        file: String,
        line: Int?,
        sourceDir: File?,
    ): String? {
        if (line == null || line < 1) return null
        val f = resolveFile(file, sourceDir) ?: return null
        val text = f.useLines { it.drop(line - 1).firstOrNull() } ?: return null
        val skip = setOf("if", "for", "while", "when", "return", "catch", "switch", "fun")
        return CALL_IN_SOURCE.findAll(text).map { it.groupValues[1] }.firstOrNull { it !in skip }
    }

    private fun sourceFiles(root: File): List<File> {
        val out = ArrayList<File>()
        val stack = ArrayDeque<File>()
        stack.addLast(root)
        while (stack.isNotEmpty() && out.size < MAX_FILES) {
            val dir = stack.removeLast()
            val children = dir.listFiles()?.sortedBy { it.name } ?: continue
            for (c in children) {
                if (c.isDirectory) {
                    if (c.name !in SKIP_DIRS) stack.addLast(c)
                } else if ((c.extension == "kt" || c.extension == "java") && c.length() <= MAX_FILE_BYTES) {
                    out += c
                    if (out.size >= MAX_FILES) break
                }
            }
        }
        return out.sortedBy { it.path }
    }

    fun findCandidates(
        symbol: String,
        sourceDir: File?,
    ): List<String> {
        if (sourceDir == null || !sourceDir.isDirectory || !Regex("""[A-Za-z_]\w*""").matches(symbol)) return emptyList()
        val s = Regex.escape(symbol)
        val kotlinDecl =
            Regex("""\b(?:class|interface|object|typealias|fun|val|var)\s+(?:<[^>]*>\s*)?(?:[\w.<>?]+\.)?$s\b""")
        val javaMethod = Regex("""^\s*(?:public|protected|private|static|final|abstract|synchronized|\s)*[\w<>\[\],.? ]+\s+$s\s*\(""")
        val out = ArrayList<String>()
        for (f in sourceFiles(sourceDir)) {
            val rel = f.relativeTo(sourceDir).path
            var n = 0
            for (text in f.readLines()) {
                n++
                val t = text.trim()
                if (t.startsWith("//") || t.startsWith("*") || t.startsWith("import ")) continue
                val hit = kotlinDecl.containsMatchIn(t) || (f.extension == "java" && javaMethod.containsMatchIn(text))
                if (hit) {
                    out += "$rel:$n  ${t.take(MAX_LINE_CHARS)}"
                    if (out.size >= MAX_CANDIDATES) return out
                }
            }
        }
        return out
    }

    private fun render(
        err: ParsedError,
        sourceDir: File?,
    ): String {
        val card = ArrayList<String>()
        card += "COMPILE ERROR REPAIR CARD"
        card += "Error: ${err.kind.name.lowercase().replace('_', ' ')}: ${err.message}"
        if (err.file != null) card += "At: ${err.file.substringAfterLast('/')}${err.line?.let { ":$it" } ?: ""}"
        val candidates = err.symbol?.let { findCandidates(it, sourceDir) }.orEmpty()
        if (err.symbol != null) {
            if (candidates.isEmpty()) {
                card += "Symbol '${err.symbol}': no declaration found in the source tree."
            } else {
                card += "Real declarations of '${err.symbol}':"
                candidates.forEach { card += "  $it" }
            }
        }
        card +=
            when (err.kind) {
                Kind.UNRESOLVED_REFERENCE -> "Fix: use a name/import from the declarations above; do not invent symbols."
                Kind.TYPE_MISMATCH -> "Fix: convert or change the value so its type matches the declared type."
                Kind.TOO_MANY_ARGUMENTS -> "Fix: call with exactly the parameters in the signature above."
                Kind.NO_VALUE_PASSED -> "Fix: pass every required parameter from the signature above."
            }
        return card.take(MAX_LINES).joinToString("\n") { it.take(MAX_LINE_CHARS + 20) }
    }
}
