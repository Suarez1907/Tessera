package com.suarez.coder.vps.grounding

import java.io.File

/**
 * Grounds test writing in the repository's own test code.
 *
 * Field finding (job-c61ff0e40b7c): the worker wrote the production fix in 3 steps, then spent ~35 turns in a
 * compile loop on a new test that extended a final class, overrode a method that does not exist and called a
 * suspend function outside a coroutine. A test in the same folder already showed the right setup; the worker never
 * opened it. When the verifier reports compile errors inside a test source file, this finds the existing test that
 * builds the same classes and returns its setup as an example, once per example per job.
 *
 * Pure apart from reading files under [root]; no network, no process.
 */
class TestExemplarFinder(
    private val root: File,
    private val maxExcerptChars: Int = 5_000,
    private val maxCandidateBytes: Long = 300_000,
) {
    data class TestCompileError(val path: String, val line: Int, val message: String)

    data class Exemplar(val relativePath: String, val excerpt: String, val score: Int)

    /** Exemplars already offered in this job (by relative path), so the same block is not repeated. */
    private val offered = HashSet<String>()

    /**
     * Returns a hint block for the worker, or null when the output has no compile error in a test file, no
     * matching existing test was found, or the best match was already offered in this job.
     */
    fun hintFor(verifierOutput: String): String? {
        val errors = parseTestCompileErrors(verifierOutput)
        if (errors.isEmpty()) return null
        val failing = errors.map { it.path }.distinct().mapNotNull { resolve(it) }
        if (failing.isEmpty()) return null
        val errorNames = errors.flatMap { capitalizedNames(it.message) }.toSet()
        for (testFile in failing) {
            val ex = findExemplar(testFile, errorNames) ?: continue
            if (!offered.add(ex.relativePath)) continue
            return buildString {
                append("ÖRNEK TEST: ").append(rel(testFile)).append(" derlenmiyor. Bu repoda aynı sınıfları kuran ve ")
                append("derlenen mevcut test: ").append(ex.relativePath).append(".\n")
                append("Test kurulumunu (kurucu parametreleri, sahte araçlar, runBlocking, MockWebServer) bu kalıba göre yaz; ")
                append("var olmayan sınıf, override ya da parametre uydurma. Emin olmadığın API için önce read_file/rg_search kullan.\n")
                append("```kotlin\n").append(ex.excerpt).append("\n```")
            }
        }
        return null
    }

    internal fun findExemplar(failingTest: File, extraNames: Set<String> = emptySet()): Exemplar? {
        val failingText = runCatching { failingTest.readText() }.getOrNull() ?: return null
        val ownDecls = DECL.findAll(failingText).map { it.groupValues[1] }.toSet()
        val wanted = (constructorNames(failingText) + extraNames)
            .filter { it !in ownDecls && it !in COMMON }
            .toSet()
        if (wanted.isEmpty()) return null
        val testRoot = testSourceRoot(failingTest) ?: return null
        var best: Exemplar? = null
        var bestSize = Long.MAX_VALUE
        testRoot.walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
            .filter { it.canonicalPath != failingTest.canonicalPath && it.length() in 1..maxCandidateBytes }
            .forEach { f ->
                val text = runCatching { f.readText() }.getOrNull() ?: return@forEach
                if ("@Test" !in text) return@forEach
                val score = wanted.sumOf { name ->
                    when {
                        Regex("\\b${Regex.escape(name)}\\s*\\(").containsMatchIn(text) -> 2
                        Regex("\\b${Regex.escape(name)}\\b").containsMatchIn(text) -> 1
                        else -> 0
                    }.toInt()
                }
                if (score <= 0) return@forEach
                val size = f.length()
                val current = best
                if (current == null || score > current.score || (score == current.score && size < bestSize)) {
                    best = Exemplar(rel(f), excerpt(text), score)
                    bestSize = size
                }
            }
        return best
    }

    /** Imports, class header, fields, setup and the first test: what a new test needs to copy. */
    internal fun excerpt(text: String): String {
        val lines = text.lines()
        val testIdx = lines.indices.filter { lines[it].trim().startsWith("@Test") }
        val end = if (testIdx.size >= 2) testIdx[1] else minOf(lines.size, 200)
        val body = lines.subList(0, end).joinToString("\n").trimEnd()
        return if (body.length <= maxExcerptChars) body else body.take(maxExcerptChars) + "\n// … (kısaltıldı)"
    }

    private fun resolve(path: String): File? {
        val direct = File(path)
        if (direct.isFile && direct.canonicalPath.startsWith(root.canonicalPath)) return direct
        val rootRel = File(root, path)
        if (rootRel.isFile) return rootRel
        // The compiler may print a path from another checkout of the same repo: keep the part from the module on.
        val marker = TEST_DIRS.firstOrNull { "/$it/" in path } ?: return null
        val idx = path.indexOf("/$marker/")
        val module = path.substring(0, idx).substringAfterLast('/')
        val rest = path.substring(idx + 1)
        return listOf(File(root, "$module/$rest"), File(root, rest)).firstOrNull { it.isFile }
    }

    private fun testSourceRoot(file: File): File? {
        var dir: File? = file.parentFile
        while (dir != null && dir.canonicalPath.startsWith(root.canonicalPath)) {
            val p = dir.parentFile
            if (p != null && p.name == "src" && dir.name in TEST_DIR_NAMES) return dir
            dir = p
        }
        return null
    }

    private fun rel(f: File): String = f.canonicalFile.relativeToOrNull(root.canonicalFile)?.path ?: f.path

    companion object {
        private val TEST_DIR_NAMES = setOf("test", "androidTest", "testDebug", "jvmTest", "commonTest")
        private val TEST_DIRS = TEST_DIR_NAMES.map { "src/$it" }
        private val ERROR_LINE = Regex("""(?m)^e: (?:file://)?(\S+?\.(?:kt|java)):(\d+):\d+:? (.+)$""")
        private val DECL = Regex("""\b(?:class|object|interface|fun)\s+([A-Za-z_][A-Za-z0-9_]*)""")
        private val CTOR = Regex("""\b([A-Z][A-Za-z0-9_]{2,})\s*\(""")
        private val CAP = Regex("""\b([A-Z][A-Za-z0-9_]{2,})\b""")

        /** Library and language names that say nothing about which project test to copy. */
        private val COMMON =
            setOf(
                "File", "JSONObject", "JSONArray", "MockResponse", "MockWebServer", "RecordedRequest", "Dispatcher",
                "String", "Int", "Long", "Boolean", "List", "Map", "Set", "Pair", "Triple", "Regex", "StringBuilder",
                "ArrayList", "HashMap", "HashSet", "IllegalStateException", "IllegalArgumentException", "Exception",
                "Test", "Before", "After", "Rule", "TemporaryFolder", "Assert", "Unit", "Any", "Nothing", "Thread",
                "TimeUnit", "AtomicInteger", "AtomicBoolean", "CopyOnWriteArrayList", "ConcurrentLinkedQueue",
                "Files", "Paths", "Path", "Duration", "Instant", "UUID", "Charsets", "Suppress", "JvmStatic",
                "Argument", "Type", "None", "Unresolved", "This", "Suspend", "Kotlin", "Java", "Return",
            )

        fun parseTestCompileErrors(output: String): List<TestCompileError> =
            ERROR_LINE.findAll(output)
                .map { TestCompileError(it.groupValues[1], it.groupValues[2].toIntOrNull() ?: 0, it.groupValues[3].trim()) }
                .filter { e -> TEST_DIRS.any { "/$it/" in e.path || e.path.startsWith("$it/") } }
                .toList()

        internal fun constructorNames(text: String): Set<String> = CTOR.findAll(text).map { it.groupValues[1] }.toSet()

        internal fun capitalizedNames(message: String): Set<String> =
            CAP.findAll(message).map { it.groupValues[1].substringAfterLast('.') }.filter { it !in COMMON }.toSet()
    }
}
