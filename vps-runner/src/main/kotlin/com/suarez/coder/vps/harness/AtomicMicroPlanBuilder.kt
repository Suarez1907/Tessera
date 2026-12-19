package com.suarez.coder.vps.harness

import java.io.File

/**
 * P23a: gives small/cheap models exact ground-truth APIs up front. From a task prompt and a repo root it
 * deterministically extracts referenced file paths and class/method names, then builds a compact
 * Symbol Signature Slice (real signatures read from disk, <= [MAX_SLICE_CHARS]) and 1-3 ordered [MicroStep]s.
 *
 * Feature flag `TESSERA_ATOMIC_MICRO_PLAN=on`, default OFF. Fail-open: [build] returns null on any problem
 * (flag off, nothing recognized, exception). Same inputs produce the same output.
 */
object AtomicMicroPlanBuilder {
    const val ENV_FLAG = "TESSERA_ATOMIC_MICRO_PLAN"
    const val MAX_SLICE_CHARS = 1500
    const val MAX_STEPS = 3
    private const val MAX_SIG_CHARS = 160
    private const val MAX_FILES_SCANNED = 3000
    private const val MAX_FILE_BYTES = 512L * 1024
    private const val MAX_SYMBOL_FILES = 6
    private val SKIP_DIRS = setOf("build", ".git", ".gradle", "node_modules", "out", ".idea", "target")
    private val EXTS = setOf("kt", "java", "rs")

    data class MicroStep(
        val index: Int,
        val targetFile: String,
        val objective: String,
        val verificationCommand: String,
    )

    data class Extraction(
        val paths: List<String>,
        val classNames: List<String>,
        val methodNames: List<String>,
    )

    data class Plan(val symbolSlice: String, val steps: List<MicroStep>) {
        fun render(): String = buildString {
            append(symbolSlice)
            append("\n\nMicro-steps:")
            steps.forEach {
                append("\n${it.index}. [${it.targetFile}] ${it.objective}\n   verify: ${it.verificationCommand}")
            }
        }
    }

    fun isEnabled(env: Map<String, String> = System.getenv()): Boolean =
        try {
            env[ENV_FLAG]?.trim()?.equals("on", ignoreCase = true) == true
        } catch (_: Exception) {
            false
        }

    /** Returns the plan, or null (fail-open) when disabled, nothing matched, or anything threw. */
    fun build(
        taskPrompt: String?,
        repoRoot: File?,
        env: Map<String, String> = System.getenv(),
    ): Plan? =
        try {
            if (taskPrompt.isNullOrBlank() || repoRoot == null || !isEnabled(env) || !repoRoot.isDirectory) {
                null
            } else {
                buildInternal(taskPrompt, repoRoot)
            }
        } catch (_: Throwable) {
            null
        }

    private val PATH_RE = Regex("""[A-Za-z0-9_./\-]+\.(?:kt|java|rs)\b""")
    private val CLASS_RE = Regex("""\b[A-Z][A-Za-z0-9]{2,}\b""")
    private val CALL_RE = Regex("""\b([a-z_][A-Za-z0-9_]*)\s*\(""")
    private val QUALIFIED_RE = Regex("""\b[A-Z][A-Za-z0-9]*(?:\.|::)([a-z_][A-Za-z0-9_]*)""")
    private val STOP_WORDS = setOf(
        "if", "for", "while", "when", "return", "fun", "fn", "val", "var", "let", "the", "and", "use", "new",
        "catch", "switch", "print", "println", "main", "mut", "match", "loop",
    )

    fun extract(prompt: String): Extraction {
        val paths = PATH_RE.findAll(prompt).map { it.value.trimStart('.', '/').ifEmpty { it.value } }
            .filter { it.substringAfterLast('.') in EXTS }.distinct().toList()
        val fileStems = paths.map { it.substringAfterLast('/').substringBeforeLast('.') }.toSet()
        val noPaths = PATH_RE.replace(prompt, " ")
        val classes = CLASS_RE.findAll(noPaths).map { it.value }.filter { c -> c.any { it.isLowerCase() } }
            .plus(fileStems.filter { it.firstOrNull()?.isUpperCase() == true })
            .distinct().toList()
        val methods = (QUALIFIED_RE.findAll(noPaths).map { it.groupValues[1] } +
            CALL_RE.findAll(noPaths).map { it.groupValues[1] })
            .filter { it !in STOP_WORDS && it.length > 1 }.distinct().toList()
        return Extraction(paths, classes, methods)
    }

    private fun buildInternal(prompt: String, root: File): Plan? {
        val ex = extract(prompt)
        val canonRoot = root.canonicalFile
        val files = LinkedHashMap<String, File>() // rel path -> file
        for (p in ex.paths) {
            val f = File(canonRoot, p).canonicalFile
            if (f.path.startsWith(canonRoot.path + File.separator) && isReadableSource(f)) {
                files[rel(canonRoot, f)] = f
            }
        }
        val needScan = ex.classNames.filter { c -> files.keys.none { it.substringAfterLast('/').substringBeforeLast('.') == c } }
        if (needScan.isNotEmpty() && files.size < MAX_SYMBOL_FILES) {
            val byStem = scan(canonRoot)
            for (c in needScan) {
                for (f in byStem[c].orEmpty()) {
                    if (files.size >= MAX_SYMBOL_FILES) break
                    files.putIfAbsent(rel(canonRoot, f), f)
                }
            }
        }
        if (files.isEmpty()) return null

        val sections = ArrayList<Pair<String, List<String>>>()
        for ((relPath, f) in files.entries.take(MAX_SYMBOL_FILES)) {
            val sigs = signatures(f, ex)
            if (sigs.isNotEmpty()) sections.add(relPath to sigs)
        }
        if (sections.isEmpty()) return null
        val slice = renderSlice(sections)
        val steps = buildSteps(sections.map { it.first }, ex, canonRoot)
        return Plan(slice, steps)
    }

    private fun renderSlice(sections: List<Pair<String, List<String>>>): String {
        val sb = StringBuilder("Symbol Signature Slice (ground truth from disk):")
        outer@ for ((path, sigs) in sections) {
            val header = "\n// $path"
            if (sb.length + header.length > MAX_SLICE_CHARS) break
            sb.append(header)
            for (s in sigs) {
                val line = "\n$s"
                if (sb.length + line.length > MAX_SLICE_CHARS) break@outer
                sb.append(line)
            }
        }
        return sb.toString().take(MAX_SLICE_CHARS)
    }

    private fun isReadableSource(f: File): Boolean =
        f.isFile && f.extension in EXTS && f.length() <= MAX_FILE_BYTES && f.canRead()

    private fun rel(root: File, f: File): String = f.relativeTo(root).path.replace(File.separatorChar, '/')

    private fun scan(root: File): Map<String, List<File>> {
        val out = sortedMapOf<String, MutableList<File>>()
        var seen = 0
        fun walk(d: File) {
            if (seen >= MAX_FILES_SCANNED) return
            val kids = d.listFiles()?.sortedBy { it.name } ?: return
            for (k in kids) {
                if (seen >= MAX_FILES_SCANNED) return
                if (k.isDirectory) {
                    if (k.name !in SKIP_DIRS && !k.name.startsWith(".")) walk(k)
                } else if (k.extension in EXTS) {
                    seen++
                    out.getOrPut(k.nameWithoutExtension) { ArrayList() }.add(k)
                }
            }
        }
        walk(root)
        return out
    }

    private val DECL_RE = Regex(
        """^\s*(?:@\w+\s+)*(?:(?:public|protected|internal|override|open|abstract|suspend|inline|operator|data|sealed|static|final|pub(?:\([a-z]+\))?|async|const|unsafe)\s+)*""" +
            """(?:fun\s|class\s|object\s|interface\s|constructor\s*\(|fn\s|struct\s|enum\s|trait\s|impl\b|[A-Za-z_][\w<>\[\],.? ]*\s+[a-z_]\w*\s*\()""",
    )

    private fun signatures(f: File, ex: Extraction): List<String> {
        if (!isReadableSource(f)) return emptyList()
        val bytes = f.readBytes()
        if (bytes.any { it == 0.toByte() }) return emptyList()
        val lines = String(bytes, Charsets.UTF_8).lines()
        val cands = ArrayList<Pair<Int, String>>() // priority, text
        lines.forEachIndexed { i, raw ->
            val t = raw.trim()
            if (t.isEmpty() || t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")) return@forEachIndexed
            if (t.startsWith("private ") || t.startsWith("pub(crate)")) return@forEachIndexed
            if (t.startsWith("return ") || t.startsWith("val ") || t.startsWith("var ") || t.startsWith("let ")) return@forEachIndexed
            if (!DECL_RE.containsMatchIn(raw) || !(t.contains("(") || Regex("""\b(class|object|interface|struct|enum|trait|impl)\b""").containsMatchIn(t))) return@forEachIndexed
            if (Regex("""^(if|for|while|when|else|switch|catch|try)\b""").containsMatchIn(t)) return@forEachIndexed
            var sig = t.removeSuffix("{").removeSuffix("=").trim()
            if (sig.length > MAX_SIG_CHARS) sig = sig.take(MAX_SIG_CHARS - 1) + "…"
            val mentionsMethod = ex.methodNames.any { Regex("""\b${Regex.escape(it)}\b""").containsMatchIn(t) }
            val mentionsClass = ex.classNames.any { Regex("""\b${Regex.escape(it)}\b""").containsMatchIn(t) }
            val prio = when {
                mentionsMethod -> 0
                mentionsClass -> 1
                else -> 2
            }
            cands.add(prio * 100000 + i to sig)
        }
        return cands.sortedBy { it.first }.map { it.second }.distinct().take(12)
    }

    private fun buildSteps(relPaths: List<String>, ex: Extraction, root: File): List<MicroStep> {
        val targets = relPaths.take(MAX_STEPS)
        val explicit = ex.paths.map { it.substringAfterLast('/') }.toSet()
        val ordered = targets.sortedBy { if (it.substringAfterLast('/') in explicit) 0 else 1 }
        val method = ex.methodNames.firstOrNull()
        return ordered.mapIndexed { i, p ->
            val obj = if (i == 0) {
                "Read $p and make the minimal change the task needs" + (method?.let { " (touching `$it`)" } ?: "") + ", using only the signatures above."
            } else {
                "Update $p to stay consistent with the change in step ${i}; use only the signatures above."
            }
            MicroStep(i + 1, p, obj, verifyCommand(p, root))
        }
    }

    private fun verifyCommand(relPath: String, root: File): String {
        val ext = relPath.substringAfterLast('.')
        if (ext == "rs") return "cargo check"
        val module = relPath.substringBefore('/', "")
        val hasModule = module.isNotEmpty() && relPath.contains('/') &&
            (File(root, "$module/build.gradle.kts").isFile || File(root, "$module/build.gradle").isFile)
        val task = if (ext == "java") "compileJava" else "compileKotlin"
        return if (hasModule) "./gradlew :$module:$task" else "./gradlew $task"
    }
}
