package com.suarez.coder.vps.core

import com.suarez.coder.vps.BuildRootDetector
import org.json.JSONObject
import java.io.File

/**
 * Chooses the build and tests that show whether a change broke something: the tests that mention the changed types, in
 * the changed module and in the modules that use it. A full test run of every module would find little more and takes
 * minutes.
 */
internal class AffectedTests(
    private val root: File,
    /** The Gradle command for a repository that has a Gradle build but no `gradlew`; null when there is none. */
    private val gradleWithoutWrapper: String? = null,
    /** The commit the change is measured against. */
    private val base: () -> String = { TreeState.HEAD },
    /** Runs a read-only command in the worktree and returns its output. */
    private val run: (List<String>) -> String,
) {
    /** One build step: a Gradle task with the test classes to run in it, or a whole command for other tools. */
    data class Step(
        val task: String,
        val testClasses: List<String> = emptyList(),
        /** True for a command that runs more than this step and with that all of it. */
        val isPartOf: (String) -> Boolean = { false },
    )

    data class Plan(
        /** Text before the steps, such as `./gradlew`. Empty when each step is a command of its own. */
        val runner: String,
        val steps: List<Step>,
    ) {
        /** The command for the steps that [passed] commands and [passedClasses] have not covered yet; null when all are covered. */
        fun commandFor(
            passed: List<String>,
            passedClasses: Set<String> = emptySet(),
        ): String? {
            val open =
                steps.mapNotNull { step ->
                    val left = step.copy(testClasses = step.testClasses.filterNot { "${step.task} $it" in passedClasses })
                    left.takeUnless { (step.testClasses.isNotEmpty() && left.testClasses.isEmpty()) || passed.any { covers(it, left) } }
                }
            if (open.isEmpty()) return null
            val parts = open.map { step -> step.task + step.testClasses.joinToString("") { " --tests '*.$it'" } }
            return if (runner.isEmpty()) parts.joinToString(" && ") else "$runner ${parts.joinToString(" ")}"
        }

        private fun covers(
            command: String,
            step: Step,
        ): Boolean {
            if (step.isPartOf(command)) return true
            if (runner.isEmpty()) return step.task in command
            val words = command.split(Regex("""[\s'"]+"""))
            val leaf = step.task.substringAfterLast(':')
            val module = step.task.substringBeforeLast(':', "")
            val sameTask = words.any { it == step.task || it == leaf || it == step.task.removePrefix(":") }
            if (step.testClasses.isEmpty()) return sameTask || words.any { module.isNotEmpty() && it.startsWith("$module:") && it.endsWith("est") }
            if (!sameTask) return false
            return "--tests" !in words || step.testClasses.all { name -> words.any { it.substringAfterLast('.') == name || it == "*$name" } }
        }
    }

    private data class Module(
        val dir: File,
        val path: String,
        val android: Boolean,
        val buildText: String,
    ) {
        val testTask: String get() = if (android) "$path:testDebugUnitTest" else "$path:test"
        val compileTask: String get() = if (android) "$path:compileDebugUnitTestKotlin" else "$path:testClasses"

        /** Android tests start slowly, and one class can take a minute and a half. */
        val maxTestClasses: Int get() = if (android) MAX_ANDROID_TEST_CLASSES else MAX_TEST_CLASSES
    }

    /** What to run for the [changed] files, one plan for each build tool that has something to say about them. */
    fun plans(changed: List<String>): List<Plan> {
        val sources = changed.filter { it.substringAfterLast('.') !in TEXT_ONLY || it.endsWith("Cargo.lock") }
        if (sources.isEmpty()) return emptyList()
        return listOfNotNull(gradlePlan(sources), cargoPlan(sources), pythonPlan(sources), goPlan(sources), nodePlan(sources))
    }

    // ---- Gradle ----------------------------------------------------------------------------------------------------

    private class Gradle(
        val root: File,
        val command: String,
    )

    private fun gradle(): Gradle? {
        val wrapped = BuildRootDetector.gradleRoot(root)
        if (wrapped != null) return Gradle(wrapped, if (wrapped == root) "./gradlew" else wrapped.relativeTo(root).path.let { "./$it/gradlew -p $it" })
        val command = gradleWithoutWrapper ?: return null
        return Gradle(root, command)
    }

    /** How this project is built and tested, for the system message. Blank when the build tool says it all. */
    fun describe(): String = listOf(describeGradle(), describeCargo()).filter { it.isNotEmpty() }.joinToString("\n")

    private fun describeGradle(): String {
        val gradle = gradle() ?: return ""
        val modules = gradleModules(gradle.root).filter { File(it.dir, "src").isDirectory }.sortedBy { it.path }
        if (modules.isEmpty()) return ""
        val plain = modules.firstOrNull { !it.android }
        val android = modules.firstOrNull { it.android }
        val examples =
            listOfNotNull(
                plain?.let { "${gradle.command} ${it.testTask} --tests '*ClassName'" },
                android?.let { "${gradle.command} ${it.testTask} --tests '*ClassName' (an Android module takes minutes to build)" },
            )
        return "This is a Gradle project with the modules ${modules.joinToString(", ") { it.path.ifEmpty { "(root)" } + if (it.android) " (Android)" else "" }}. " +
            "Run one test class with: ${examples.joinToString(" or ")}."
    }

    private fun gradlePlan(changed: List<String>): Plan? {
        val gradle = gradle() ?: return null
        val modules = gradleModules(gradle.root)
        val byModule = LinkedHashMap<Module, MutableList<String>>()
        for (path in changed) {
            val file = File(root, path)
            val module = modules.filter { file.path.startsWith(it.dir.path + File.separator) }.maxByOrNull { it.dir.path.length } ?: continue
            // The module at the top of the repository has no part in the sources of a folder with another build tool.
            if (file.startsWith(module.dir.resolve("src")) || file.name.startsWith("build.gradle")) byModule.getOrPut(module) { ArrayList() } += path
        }
        if (byModule.isEmpty()) return null

        val classes = LinkedHashMap<Module, LinkedHashSet<String>>()
        val closest = LinkedHashMap<Module, Set<String>>()
        val compileOnly = LinkedHashSet<Module>()
        for ((module, files) in byModule) {
            val (tests, main) = files.partition { isTestPath(it) }
            val found = classes.getOrPut(module) { LinkedHashSet() }
            tests.forEach { found += testClassesIn(it) }
            val own = found.toSet()
            val names = main.flatMap { namesOf(it) }.distinct()
            if (names.isEmpty()) continue
            found += testsMentioning(module, names)
            if (found.size > module.maxTestClasses) closest[module] = own + changedNames(main).let { if (it.isEmpty()) emptyList() else testsMentioning(module, it) }
            val rewritten = rewrittenDeclarations(main)
            for (user in modules.filter { it != module && it.buildText.contains("project(\"${module.path}\")") }) {
                // Building an Android app takes minutes, so it is compiled only when code it calls may have changed.
                val there = if (user.android) emptyList() else testsMentioning(user, names)
                if (there.isNotEmpty()) classes.getOrPut(user) { LinkedHashSet() } += there
                if (rewritten.isNotEmpty() && filesMentioning(listOf(user.dir.resolve("src")), rewritten).isNotEmpty()) compileOnly += user
            }
        }
        val steps =
            classes.map { (module, found) ->
                val first = ranked(found, byModule[module].orEmpty(), closest[module].orEmpty())
                if (found.isEmpty()) Step(module.compileTask) else Step(module.testTask, first.take(module.maxTestClasses).sorted())
            } + compileOnly.filter { classes[it].isNullOrEmpty() }.map { Step(it.compileTask) }
        return Plan(gradle.command, steps)
    }

    /** A test command that runs [testClasses] of an Android module (by module path) and not its whole suite. */
    data class Cut(
        val command: String,
        val testClasses: Map<String, List<String>>,
    )

    /**
     * [command] with every whole Android test suite in it cut down to the tests that mention what the [changed] files
     * declare, or to compiling them when there are none. Null when there is nothing to cut. Such a suite takes 5 to 15
     * minutes; the suites of other modules are left alone, because they take seconds.
     */
    fun withoutWholeAndroidSuites(
        command: String,
        changed: List<String>,
    ): Cut? {
        val suites = BuildCommands.wholeGradleSuites(command).ifEmpty { return null }
        val sources = changed.filter { it.contains("src/") && it.substringAfterLast('.') !in TEXT_ONLY }.ifEmpty { return null }
        val android = gradleModules((gradle() ?: return null).root).filter { it.android }
        val names = sources.filterNot(::isTestPath).flatMap(::namesOf).distinct()
        val chosen = LinkedHashMap<String, List<String>>()
        var cut = command
        for (word in suites) {
            val module = android.firstOrNull { word.text.substringBeforeLast(':', "") == it.path && word.text.substringAfterLast(':') in ANDROID_SUITES } ?: continue
            val own = sources.filter { isTestPath(it) && File(root, it).startsWith(module.dir) }.flatMap(::testClassesIn)
            val found = (own + if (names.isEmpty()) emptyList() else testsMentioning(module, names)).distinct()
            val all = module.dir.resolve("src").walkTopDown().count { it.isFile && isTestPath(it.relativeTo(root).path) && it.nameWithoutExtension.endsWith("Test") }
            if (all <= module.maxTestClasses) continue
            val picked = ranked(found, sources, own).take(module.maxTestClasses).sorted()
            chosen[module.path] = picked
            cut = cut.replaceRange(word.start, word.end, if (picked.isEmpty()) module.compileTask else module.testTask + picked.joinToString("") { " --tests '*.$it'" })
        }
        return if (chosen.isEmpty()) null else Cut(cut, chosen)
    }

    /** Dozens of tests mention a central class. Those named like a file in [files] come first, then those in [near]. */
    private fun ranked(
        testClasses: Collection<String>,
        files: List<String>,
        near: Collection<String>,
    ): List<String> = testClasses.sortedByDescending { name -> (if (namesMatch(name, files)) 2 else 0) + (if (name in near) 1 else 0) }

    private fun namesOf(path: String): List<String> {
        val file = File(root, path)
        val base = path.substringAfterLast('/').substringBeforeLast('.')
        val declared = if (file.isFile) SourceOutline.topLevelNames(path, file.readLines()) else emptyList()
        return (listOf(base) + declared).filter { it.length > 2 && it.matches(IDENTIFIER) }
    }

    private fun testsMentioning(
        module: Module,
        names: List<String>,
    ): List<String> {
        val dirs = module.dir.resolve("src").listFiles().orEmpty().filter { it.isDirectory && it.name.startsWith("test") }
        return filesMentioning(dirs, names).sorted().flatMap { testClassesIn(it) }.distinct()
    }

    private fun filesMentioning(
        dirs: List<File>,
        names: Collection<String>,
    ): List<String> {
        if (dirs.isEmpty()) return emptyList()
        val grep = listOf("git", "grep", "--untracked", "--files-with-matches", "--word-regexp", "--fixed-strings")
        val found = run(grep + names.take(MAX_SEARCHED_NAMES).flatMap { listOf("-e", it) } + listOf("--") + dirs.map { it.relativeTo(root).path })
        return found.lines().map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun testClassesIn(path: String): List<String> {
        val file = File(root, path).takeIf { it.isFile } ?: return emptyList()
        val lines = file.readLines()
        if (lines.none { it.trimStart().startsWith("@Test") || it.trimStart().startsWith("@ParameterizedTest") }) return emptyList()
        val base = file.nameWithoutExtension
        val names = SourceOutline.topLevelNames(path, lines)
        return if (base in names) listOf(base) else names.filter { it.contains("Test") }.take(3)
    }

    private fun namesMatch(
        testClass: String,
        files: List<String>,
    ): Boolean = files.any { testClass.startsWith(it.substringAfterLast('/').substringBeforeLast('.')) }

    /** The functions, types and properties in [files] that the change touches. */
    private fun changedNames(files: List<String>): List<String> =
        files.flatMap { path ->
            val lines = File(root, path).takeIf { it.isFile }?.readLines() ?: return@flatMap emptyList<String>()
            val hunks = HUNK.findAll(run(listOf("git", "diff", "-U0", base(), "--", path)))
            hunks.flatMap { hunk ->
                val from = hunk.groupValues[1].toInt()
                val count = hunk.groupValues[2].ifEmpty { "1" }.toInt()
                (from until from + maxOf(count, 1)).asSequence().flatMap { n ->
                    listOfNotNull(SourceOutline.around(path, lines, n), lines.getOrNull(n - 1)?.let { PROPERTY.find(it)?.groupValues?.get(1) })
                }
            }.toList()
        }.filter { it.length > 2 && it.matches(IDENTIFIER) }.distinct()

    /** Names that other modules can use and whose declaration the change removed or rewrote. */
    private fun rewrittenDeclarations(files: List<String>): Set<String> =
        files.flatMapTo(LinkedHashSet()) { path ->
            val before = SourceOutline.visibleSignatures(path, run(listOf("git", "show", "${base()}:$path")).lines())
            val after = SourceOutline.visibleSignatures(path, File(root, path).takeIf { it.isFile }?.readLines().orEmpty()).toSet()
            before.filterNot { it in after }.map { it.name }
        }

    // ---- other build tools -----------------------------------------------------------------------------------------

    /** `cargo test` compiles everything and takes minutes, so the worker learns how to run one module or one test file. */
    private fun describeCargo(): String {
        val folder = BuildRootDetector.cargoRoot(root) ?: return ""
        val workspace = CargoWorkspace.read(root, folder.resolve(CargoWorkspace.MANIFEST), run) ?: return ""
        val crate = workspace.crates.firstOrNull { "--lib" in it.units } ?: workspace.crates.firstOrNull() ?: return ""
        val call = workspace.testCall(crate)
        return (if (folder == root) "This repository" else folder.relativeTo(root).path + "/") + " is a Rust workspace with the crates ${workspace.crates.joinToString(", ") { it.name }}. " +
            "Run the unit tests of one module with: $call ${crate.units.firstOrNull() ?: "--lib"} -- module_name::, and one file of a crate's tests folder with: $call --test file_name."
    }

    private fun cargoPlan(changed: List<String>): Plan? {
        val manifests = changed.mapNotNull { nearest(it, CargoWorkspace.MANIFEST) }.distinct().take(MAX_MANIFESTS)
        if (manifests.isEmpty()) return null
        val workspaces = manifests.mapNotNull { CargoWorkspace.read(root, it, run) }.distinctBy { it.dir }
        if (workspaces.isNotEmpty()) return workspaces.flatMap { cargoSteps(it, changed) }.let { if (it.isEmpty()) null else Plan("", it) }
        val rust = changed.filter { it.endsWith(".rs") || File(it).name in CARGO_FILES }.mapNotNull { nearest(it, CargoWorkspace.MANIFEST) }.distinct()
        return if (rust.isEmpty()) null else Plan("", rust.take(MAX_MANIFESTS).map { Step("cargo test -q --manifest-path ${it.relativeTo(root).path}") })
    }

    /** The tests of one crate that a change concerns. */
    private class CrateTests {
        /** Modules with unit tests; an empty name stands for the whole crate. */
        val modules = LinkedHashSet<String>()

        /** Test programs, by name. */
        val files = LinkedHashSet<String>()
    }

    /**
     * The unit tests in the changed modules and in those that use them, and the test files that mention them. A crate that
     * uses the change and has no test for it is only compiled.
     */
    private fun cargoSteps(
        workspace: CargoWorkspace,
        changed: List<String>,
    ): List<Step> {
        val found = LinkedHashMap<CargoWorkspace.Crate, CrateTests>()

        fun pick(file: File) {
            val crate = workspace.crateOf(file) ?: return
            val tests = found.getOrPut(crate) { CrateTests() }
            val program = crate.testFiles.entries.firstOrNull { it.value == file }
            if (program != null) tests.files += program.key else crate.moduleOf(file)?.takeIf { file.isFile && RUST_TEST.containsMatchIn(file.readText()) }?.let { tests.modules += it }
        }
        val own = ArrayList<String>()

        /** Finds what mentions one of [names] in [crates]. */
        fun pickUsers(
            crates: List<CargoWorkspace.Crate>,
            names: Collection<String>,
        ) = filesMentioning(crates.map { it.dir }.filter { it.startsWith(root) }, names).filter { it.endsWith(".rs") }.forEach { pick(File(root, it)) }
        for (path in changed) {
            val file = File(root, path)
            if (!workspace.contains(file)) continue
            val crate = workspace.crateOf(file)
            when {
                file.name in CARGO_FILES -> (if (crate == null || file.name != CargoWorkspace.MANIFEST) workspace.crates else listOf(crate)).forEach { found.getOrPut(it) { CrateTests() } }
                crate == null || file.extension != "rs" -> pickUsers(workspace.crates, listOf(file.name))
                else -> {
                    pick(file)
                    if (file !in crate.testFiles.values) {
                        own += path
                        pickUsers(workspace.usersOf(crate), rustNames(path, crate))
                    }
                }
            }
        }
        val near = changedNames(own).let { if (it.isEmpty()) emptySet() else filesMentioning(listOf(workspace.dir), it).mapTo(HashSet()) { path -> path.substringAfterLast('/').removeSuffix(".rs") } }
        return found.entries.sortedBy { it.key.name }.flatMap { (crate, tests) ->
            val call = workspace.testCall(crate)
            val whole = { command: String -> workspace.runsAllTestsOf(crate, command) }
            listOfNotNull(
                if (tests.modules.isEmpty() || crate.units.isEmpty()) {
                    null
                } else {
                    val filter = if ("" in tests.modules || tests.modules.size > MAX_TEST_CLASSES) "" else tests.modules.sorted().joinToString(" ", " -- ") { "$it::" }
                    Step("$call --no-fail-fast ${crate.units.joinToString(" ")}$filter", isPartOf = whole)
                },
                if (tests.files.isEmpty()) null else Step("$call --no-fail-fast " + ranked(tests.files, own, near).take(MAX_TEST_CLASSES).sorted().joinToString(" ") { "--test $it" }, isPartOf = whole),
            ).ifEmpty { listOf(Step("$call --no-run", isPartOf = whole)) }
        }
    }

    /** What other files call the content of a Rust file: its module and the public items in it. */
    private fun rustNames(
        path: String,
        crate: CargoWorkspace.Crate,
    ): List<String> {
        val file = File(root, path)
        val module = (crate.moduleOf(file) ?: file.name.removeSuffix(".rs").let { if (it == "mod") file.parentFile.name else it }).substringAfterLast("::")
        // The root of a crate lists its modules, so all of its names would stand for the whole crate.
        val names = if (module.isEmpty() || file.name == "mod.rs") changedNames(listOf(path)) else publicRustNames(path)
        return (listOf(module) + names).filter { it.length > 2 && it.matches(IDENTIFIER) }.distinct()
    }

    private fun publicRustNames(path: String): List<String> {
        val lines = File(root, path).takeIf { it.isFile }?.readLines().orEmpty()
        return SourceOutline.topLevelNames(path, lines.filter { it.startsWith("pub") || it.startsWith("macro_rules!") })
    }

    private fun pythonPlan(changed: List<String>): Plan? {
        if (changed.none { it.endsWith(".py") }) return null
        val tests =
            run(listOf("git", "ls-files", "--cached", "--others", "--exclude-standard", "--", ":(glob)**/test_*.py", ":(glob)**/*_test.py"))
                .lines()
                .filter { it.isNotBlank() && File(root, it).isFile }
                .distinct()
                .sorted()
        if (tests.isEmpty()) return null
        val names = changed.filter { it.endsWith(".py") }.map { it.substringAfterLast('/').removeSuffix(".py") }.filter { it.length > 2 }
        val related = tests.filter { test -> test in changed || File(root, test).readText().let { text -> names.any { text.contains(it) } } }
        return Plan("python3 -m pytest -q", listOf(Step((related.ifEmpty { tests }).take(MAX_TEST_CLASSES).joinToString(" ") { "'$it'" })))
    }

    private fun goPlan(changed: List<String>): Plan? {
        if (!File(root, "go.mod").isFile) return null
        val dirs = changed.filter { it.endsWith(".go") }.map { it.substringBeforeLast('/', ".") }.distinct()
        return if (dirs.isEmpty()) null else Plan("go test", listOf(Step(dirs.joinToString(" ") { "./$it" })))
    }

    private fun nodePlan(changed: List<String>): Plan? {
        val script = changed.firstOrNull { it.substringAfterLast('.') in NODE_FILES } ?: return null
        val manifest = nearest(script, "package.json") ?: return null
        val test = runCatching { JSONObject(manifest.readText()).optJSONObject("scripts")?.optString("test") }.getOrNull().orEmpty()
        if (test.isBlank() || test.contains("no test specified") || !File(manifest.parentFile, "node_modules").isDirectory) return null
        // With CI set, no test runner stays open to watch the files.
        return Plan("CI=1 npm test --silent", listOf(Step("--prefix ${manifest.parentFile.relativeTo(root).path.ifEmpty { "." }}")))
    }

    private fun nearest(
        path: String,
        name: String,
    ): File? {
        var dir: File? = File(root, path).parentFile
        while (dir != null && dir.path.startsWith(root.path)) {
            File(dir, name).takeIf { it.isFile }?.let { return it }
            dir = dir.parentFile
        }
        return null
    }

    companion object {
        /**
         * Gradle tasks that compile code and tests of the modules a job can test quickly, so that the first real build
         * starts warm. An Android module takes minutes and is only in the way, unless the task names one of its files: then
         * its first build is needed anyway and gets done while the model reads. Blank when there is nothing to do.
         */
        fun warmUpTasks(
            root: File,
            namedFiles: List<String> = emptyList(),
        ): String {
            val gradleRoot = BuildRootDetector.gradleRoot(root) ?: return ""
            val (android, quick) = gradleModules(gradleRoot).filter { File(it.dir, "src").isDirectory }.sortedBy { it.path }.partition { it.android }
            val named = android.filter { module -> namedFiles.any { File(root, it).startsWith(module.dir) } }
            return (quick.take(MAX_WARM_UP_MODULES) + named.take(1)).joinToString(" ") { it.compileTask }
        }

        private fun gradleModules(gradleRoot: File): List<Module> =
            gradleRoot
                .walkTopDown()
                .maxDepth(MAX_MODULE_DEPTH)
                .onEnter { it.name !in SKIPPED_DIRS && !(it.name.startsWith(".") && it != gradleRoot) }
                .filter { it.name == "build.gradle.kts" || it.name == "build.gradle" }
                .map { build ->
                    val dir = build.parentFile
                    val path = if (dir == gradleRoot) "" else ":" + dir.relativeTo(gradleRoot).path.replace(File.separatorChar, ':')
                    val text = build.readText()
                    Module(dir, path, ANDROID.containsMatchIn(text), text)
                }.toList()

        /** True for a file in a test source set. */
        fun isTestPath(path: String): Boolean = path.contains("/src/test") || path.startsWith("src/test") || TEST_SOURCE_SET.containsMatchIn(path)

        private const val MAX_WARM_UP_MODULES = 4
        private const val MAX_TEST_CLASSES = 30
        private const val MAX_ANDROID_TEST_CLASSES = 8
        private const val MAX_MODULE_DEPTH = 4
        private const val MAX_MANIFESTS = 4
        private val CARGO_FILES = setOf(CargoWorkspace.MANIFEST, "Cargo.lock")
        private val RUST_TEST = Regex("""#\[(?:\w+::)*test\b|#\[cfg\(test\)]""")
        private val ANDROID_SUITES = setOf("test", "testDebugUnitTest", "testReleaseUnitTest")
        private val TEXT_ONLY = setOf("md", "txt", "png", "jpg", "svg", "webp", "pdf", "yml", "yaml", "lock")
        private val NODE_FILES = setOf("ts", "tsx", "js", "jsx", "mjs", "cjs", "vue", "svelte")
        private val SKIPPED_DIRS = setOf("build", "src", "node_modules", "gradle", "buildSrc")
        private val ANDROID = Regex("""com\.android\.(?:application|library)|android\.(?:application|library)|^\s*android\s*\{""", RegexOption.MULTILINE)
        private val TEST_SOURCE_SET = Regex("""(?:^|/)src/\w*[tT]est\w*/""")
        private val IDENTIFIER = Regex("""\w+""")
        private val HUNK = Regex("""(?m)^@@ -\S+ \+(\d+)(?:,(\d+))? @@""")
        private val PROPERTY = Regex("""\b(?:val|var)\s+(\w+)""")
        private const val MAX_SEARCHED_NAMES = 60
    }
}
