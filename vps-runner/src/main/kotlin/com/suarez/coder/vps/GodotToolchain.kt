package com.suarez.coder.vps

import com.suarez.coder.llm.Http
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * Godot repositories have no Gradle wrapper, so the job used to end with "verification in CI" and the agent never saw
 * its own test results. This reads the repository's own CI workflows for the engine version and the headless checks
 * they run, installs that engine once per VPS (cached under [home]) and runs the same checks in the job worktree.
 *
 * Without such workflows it falls back to the engine version in `project.godot` and a short headless run of the main
 * scene that fails on script or parse errors.
 */
object GodotToolchain {
    data class Engine(
        /** Release tag, e.g. `4.8-beta4` or `4.3-stable`; also the cache folder name. */
        val tag: String,
        val zipUrl: String,
        /** Executable name inside the zip, e.g. `Godot_v4.3-stable_linux.x86_64`. */
        val binaryName: String,
    )

    data class Check(
        /** Worktree-relative directory the command runs in ("." for the root). */
        val workdir: String,
        /** Arguments after the engine binary, e.g. `--headless -- --check`. */
        val args: List<String>,
        /** Worktree-relative Godot project the command uses (holds `project.godot`). */
        val project: String,
        val engine: Engine,
        val timeoutSec: Int,
        /** Fails on `SCRIPT ERROR` / `Parse Error` output even when the exit code is 0 (fallback smoke run only). */
        val failOnScriptErrors: Boolean = false,
    ) {
        val label: String get() = (listOf("godot") + args).joinToString(" ")
    }

    data class Plan(
        val checks: List<Check>,
        /** Where the checks came from, for the job log. */
        val source: String,
    ) {
        val projects: List<Pair<String, Engine>> get() = checks.map { it.project to it.engine }.distinct()
    }

    data class RunResult(
        val exitCode: Int,
        val output: String,
        /** True when the checks could not run in this job (first import too long); verification stays with CI. */
        val skipped: Boolean = false,
    )

    const val DEFAULT_CHECK_TIMEOUT_SEC = 300
    const val MAX_CHECK_TIMEOUT_SEC = 900
    const val IMPORT_TIMEOUT_SEC = 1_800
    private const val MAX_IMPORT_CACHE_BYTES = 4L * 1024 * 1024 * 1024
    private const val MAX_OUTPUT_PER_CHECK = 6_000

    private val ZIP_URL_REGEX =
        Regex(
            """https://github\.com/godotengine/(?:godot|godot-builds)/releases/download/([A-Za-z0-9._-]+)/""" +
                """(Godot_v[A-Za-z0-9._-]+_linux\.x86_64)\.zip""",
        )
    private val FEATURE_VERSION_REGEX = Regex("""config/features\s*=\s*PackedStringArray\(\s*"(\d+\.\d+(?:\.\d+)?)"""")
    private val JOB_HEADER_REGEX = Regex("""^ {2}([A-Za-z0-9_-]+):\s*(#.*)?$""")
    private val WORKDIR_REGEX = Regex("""^\s*(?:-\s+)?working-directory:\s*['"]?([^'"#\s]+)['"]?""")
    private val SKIPPED_ARGS = setOf("--import", "--version", "-e", "--editor", "--doctool", "--dump-extension-api")
    private val STOP_TOKENS = setOf("|", "||", "&&", ";", "&")

    fun isGodotRepo(root: File): Boolean = findProjects(root).isNotEmpty()

    /** Worktree-relative folders that hold a `project.godot` (root and up to two levels down). */
    fun findProjects(root: File): List<String> {
        val out = ArrayList<String>()
        if (File(root, "project.godot").isFile) out += "."
        root.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.sortedBy { it.name }?.forEach { d1 ->
            if (File(d1, "project.godot").isFile) out += d1.name
            d1.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.sortedBy { it.name }?.forEach { d2 ->
                if (File(d2, "project.godot").isFile) out += "${d1.name}/${d2.name}"
            }
        }
        return out
    }

    /** Null when the worktree holds no Godot project. */
    fun planFor(root: File): Plan? {
        val projects = findProjects(root)
        if (projects.isEmpty()) return null
        val wfDir = File(root, ".github/workflows")
        val fromCi =
            wfDir
                .listFiles { f -> f.isFile && (f.name.endsWith(".yml") || f.name.endsWith(".yaml")) }
                ?.sortedBy { it.name }
                ?.flatMap { wf -> parseWorkflow(wf.readText()).map { it to wf.name } }
                .orEmpty()
                .filter { (check, _) -> File(root, check.project).resolve("project.godot").isFile }
        if (fromCi.isNotEmpty()) {
            val checks = fromCi.map { it.first }.distinctBy { it.project to it.args }
            return Plan(checks, "CI iş akışları: " + fromCi.map { it.second }.distinct().joinToString(", "))
        }
        val smoke =
            projects.mapNotNull { project ->
                val engine = engineFromProjectFile(File(root, project).resolve("project.godot")) ?: return@mapNotNull null
                Check(
                    workdir = ".",
                    args = listOf("--headless", "--path", project, "--quit-after", "120"),
                    project = project,
                    engine = engine,
                    timeoutSec = DEFAULT_CHECK_TIMEOUT_SEC,
                    failOnScriptErrors = true,
                )
            }
        return if (smoke.isEmpty()) null else Plan(smoke, "project.godot (CI'da Godot komutu yok; ana sahne kısa koşu)")
    }

    /** `config/features=PackedStringArray("4.3", …)` → the matching stable release. */
    fun engineFromProjectFile(projectGodot: File): Engine? {
        val text = runCatching { projectGodot.readText() }.getOrNull() ?: return null
        val ver = FEATURE_VERSION_REGEX.find(text)?.groupValues?.get(1) ?: return null
        val tag = "$ver-stable"
        val bin = "Godot_v${tag}_linux.x86_64"
        return Engine(tag, "https://github.com/godotengine/godot/releases/download/$tag/$bin.zip", bin)
    }

    /**
     * Line-based reading of one workflow file: per job, the Godot zip it downloads, its default and per-step
     * `working-directory`, and every `--headless` engine command in its `run:` blocks. Imports, exports and version
     * probes are dropped ([run] always imports first); commands whose arguments need shell variables are skipped.
     */
    fun parseWorkflow(yaml: String): List<Check> {
        val lines = yaml.lines()
        val jobsAt = lines.indexOfFirst { it.trimEnd() == "jobs:" }
        if (jobsAt < 0) return emptyList()
        val jobs = ArrayList<List<String>>()
        var current: MutableList<String>? = null
        for (line in lines.drop(jobsAt + 1)) {
            if (line.isNotBlank() && !line.startsWith(" ") && !line.startsWith("#")) break
            if (JOB_HEADER_REGEX.matches(line)) {
                current = ArrayList<String>().also { jobs += it }
                continue
            }
            current?.add(line)
        }
        val out = ArrayList<Check>()
        for (job in jobs) {
            val zip = job.firstNotNullOfOrNull { ZIP_URL_REGEX.find(it) } ?: continue
            val engine =
                Engine(
                    tag = zip.groupValues[1],
                    zipUrl = zip.value,
                    binaryName = zip.groupValues[2],
                )
            var jobWorkdir: String? = null
            var stepsIndent = -1
            var stepIndent = -1
            var stepWorkdir: String? = null
            for (line in job) {
                val indent = line.length - line.trimStart().length
                if (stepsIndent < 0) {
                    if (line.trim() == "steps:") {
                        stepsIndent = indent
                        continue
                    }
                    WORKDIR_REGEX.find(line)?.let { jobWorkdir = it.groupValues[1] }
                    continue
                }
                val trimmed = line.trimStart()
                if (trimmed.startsWith("- ") && (stepIndent < 0 || indent == stepIndent) && indent > stepsIndent - 1) {
                    stepIndent = indent
                    stepWorkdir = null
                }
                WORKDIR_REGEX.find(line)?.let {
                    if (!line.contains("--headless")) stepWorkdir = it.groupValues[1]
                }
                if (!line.contains("--headless")) continue
                val cwd = normalize(stepWorkdir ?: jobWorkdir ?: ".")
                commandFrom(line, cwd, engine)?.let { out += it }
            }
        }
        return out
    }

    private fun commandFrom(
        line: String,
        cwd: String,
        engine: Engine,
    ): Check? {
        val body = line.trim().removePrefix("run:").trim().removePrefix("- ").trim()
        val tokens = shellSplit(body)
        var i = 0
        var timeout = DEFAULT_CHECK_TIMEOUT_SEC
        while (i < tokens.size) {
            val t = tokens[i]
            when {
                t == "timeout" -> {
                    tokens.getOrNull(i + 1)?.toIntOrNull()?.let { timeout = it }
                    i += 2
                }
                t == "env" || Regex("""^[A-Z_][A-Z0-9_]*=.*""").matches(t) -> i++
                else -> break
            }
        }
        val bin = tokens.getOrNull(i) ?: return null
        val isEngine =
            bin.contains("godot", ignoreCase = true) || bin == "\$GODOT_BIN" || bin == "\${GODOT_BIN}"
        if (!isEngine) return null
        val args = ArrayList<String>()
        for (t in tokens.drop(i + 1)) {
            if (t in STOP_TOKENS || t.startsWith(">") || t.startsWith("2>") || t.startsWith("1>")) break
            if (t.endsWith(";")) {
                args += t.removeSuffix(";")
                break
            }
            args += t
        }
        if (args.none { it == "--headless" }) return null
        if (args.any { it in SKIPPED_ARGS || it.startsWith("--export") }) return null
        if (args.any { it.contains('$') || it.contains('`') }) return null
        val pathIdx = args.indexOf("--path")
        val project = if (pathIdx >= 0) normalize("$cwd/${args.getOrNull(pathIdx + 1) ?: return null}") else cwd
        return Check(
            workdir = cwd,
            args = args,
            project = project,
            engine = engine,
            timeoutSec = timeout.coerceIn(30, MAX_CHECK_TIMEOUT_SEC),
        )
    }

    /** Splits on whitespace, honouring single and double quotes (enough for workflow one-liners). */
    internal fun shellSplit(s: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        var any = false
        for (c in s) {
            when {
                quote != null && c == quote -> quote = null
                quote != null -> cur.append(c)
                c == '"' || c == '\'' -> {
                    quote = c
                    any = true
                }
                c.isWhitespace() -> {
                    if (cur.isNotEmpty() || any) out += cur.toString()
                    cur.clear()
                    any = false
                }
                else -> cur.append(c)
            }
        }
        if (cur.isNotEmpty() || any) out += cur.toString()
        return out
    }

    internal fun normalize(path: String): String {
        val parts = ArrayList<String>()
        for (p in path.replace('\\', '/').split('/')) {
            when (p) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
                else -> parts += p
            }
        }
        return if (parts.isEmpty()) "." else parts.joinToString("/")
    }

    // ------------------------------------------------------------------ install

    /** `TESSERA_GODOT_HOME`, else `~/.tessera/godot`. */
    fun home(envProvider: (String) -> String? = System::getenv): File =
        envProvider("TESSERA_GODOT_HOME")?.takeIf { it.isNotBlank() }?.let(::File)
            ?: File(System.getProperty("user.home"), ".tessera/godot")

    private val installLocks = ConcurrentHashMap<String, Any>()

    /**
     * The engine binary, downloaded and unpacked on first use. `TESSERA_GODOT_BIN` (an engine already on the VPS)
     * replaces every download. Returns null with the reason in [onLog] when the download fails.
     */
    fun ensureEngine(
        engine: Engine,
        envProvider: (String) -> String? = System::getenv,
        client: OkHttpClient = Http.client,
        onLog: (String) -> Unit = {},
    ): File? {
        envProvider("TESSERA_GODOT_BIN")?.takeIf { it.isNotBlank() }?.let { manual ->
            val f = File(manual)
            if (f.isFile && f.canExecute()) return f
            onLog("TESSERA_GODOT_BIN çalıştırılabilir değil: $manual")
        }
        val dir = File(home(envProvider), engine.tag)
        val bin = File(dir, "godot")
        if (bin.isFile && bin.canExecute()) return bin
        return synchronized(installLocks.getOrPut(engine.tag) { Any() }) {
            if (bin.isFile && bin.canExecute()) return@synchronized bin
            onLog("Godot ${engine.tag} indiriliyor (yalnızca ilk kez)…")
            runCatching {
                dir.mkdirs()
                val dl =
                    client
                        .newBuilder()
                        .followRedirects(true)
                        .readTimeout(5, TimeUnit.MINUTES)
                        .callTimeout(15, TimeUnit.MINUTES)
                        .build()
                val tmp = File(dir, "godot.part")
                dl.newCall(Request.Builder().url(engine.zipUrl).build()).execute().use { resp ->
                    check(resp.isSuccessful) { "HTTP ${resp.code}" }
                    val body = resp.body ?: error("boş yanıt")
                    var found = false
                    ZipInputStream(body.byteStream()).use { zip ->
                        while (true) {
                            val entry = zip.nextEntry ?: break
                            if (!entry.isDirectory && entry.name.substringAfterLast('/') == engine.binaryName) {
                                tmp.outputStream().use { zip.copyTo(it) }
                                found = true
                                break
                            }
                        }
                    }
                    check(found) { "zip içinde ${engine.binaryName} yok" }
                }
                tmp.setExecutable(true, false)
                check(tmp.renameTo(bin)) { "taşınamadı" }
                onLog("Godot ${engine.tag} kuruldu: ${bin.path}")
                bin
            }.getOrElse { e ->
                onLog("Godot ${engine.tag} kurulamadı: ${e.message}")
                File(dir, "godot.part").delete()
                null
            }
        }
    }

    /** What the worker cannot read in the files of a project: that the engine is here, and what runs before delivery. */
    fun describe(plan: Plan): String {
        val imports = plan.projects.map { it.first }.distinct().joinToString(" && ") { "godot --headless --path $it --import" }
        val checks = plan.checks.joinToString("\n") { "- " + (if (it.workdir == ".") "" else "cd ${it.workdir} && ") + it.label }
        return "Godot is installed as `godot`. Import before the first run and after a new class or asset, with a timeout_sec of 900: $imports\n" +
            "These checks run before your change is delivered. Run the one that covers it yourself:\n$checks"
    }

    // ------------------------------------------------------------------ run

    /** Gives every project without imports those that an earlier job of this repository kept. A first import can take minutes. */
    fun restoreImports(
        plan: Plan,
        root: File,
        repoKey: String,
        envProvider: (String) -> String? = System::getenv,
    ) = plan.projects.forEach { (project, engine) -> restoreImportCache(File(root, project), repoKey, project, engine, envProvider) }

    /**
     * Imports every project once (reusing a per-repo `.godot` cache), then runs the checks. Exit code is the first
     * failing check's, or 0. Files the engine itself creates or rewrites in the worktree (`.import`, `.uid`, …) are
     * restored afterwards, so the job's diff stays what the agent wrote.
     */
    fun run(
        plan: Plan,
        root: File,
        repoKey: String,
        envProvider: (String) -> String? = System::getenv,
        commandRunner: (args: List<String>, workdir: File, env: Map<String, String>, timeoutSec: Int) -> RunResult = ::defaultRun,
        onProgress: (String) -> Unit = {},
        installer: (Engine) -> File? = { ensureEngine(it, envProvider, onLog = onProgress) },
    ): RunResult {
        val before = gitDirtyPaths(root, commandRunner)
        val report = StringBuilder("Godot doğrulaması (${plan.source})\n")
        var firstFailure = 0
        try {
            val bins = HashMap<String, File>()
            for (engine in plan.checks.map { it.engine }.distinct()) {
                val bin = installer(engine)
                if (bin == null) {
                    report.append("HATA: Godot ${engine.tag} kurulamadı; Godot testleri çalıştırılamadı.\n")
                    return RunResult(1, report.toString())
                }
                bins[engine.tag] = bin
            }
            for ((project, engine) in plan.projects) {
                val projectDir = File(root, project)
                restoreImportCache(projectDir, repoKey, project, engine, envProvider)
                onProgress("Godot içe aktarma · $project")
                val imp =
                    withHeartbeat("Godot içe aktarma sürüyor · $project", onProgress) {
                        commandRunner(
                            listOf(bins.getValue(engine.tag).path, "--headless", "--path", projectDir.path, "--import"),
                            root,
                            engineEnv(bins.getValue(engine.tag)),
                            IMPORT_TIMEOUT_SEC,
                        )
                    }
                if (imp.exitCode == 124) {
                    // A big asset set can take longer than one job allows on the first run. Godot keeps what it
                    // imported, so the cache is saved and the next job continues; this job is not failed for it.
                    saveImportCache(projectDir, repoKey, project, engine, envProvider)
                    report.append(
                        "ATLANDI: $project içe aktarması ${IMPORT_TIMEOUT_SEC}s içinde bitmedi (ilk kurulumda büyük doku seti). " +
                            "İçe aktarılan kısım önbelleğe alındı; Godot kontrolleri bu işte çalıştırılmadı, doğrulama CI'da.\n",
                    )
                    return RunResult(0, report.toString(), skipped = true)
                }
                report.append("içe aktarma · $project · exit=${imp.exitCode}")
                if (imp.exitCode != 0) report.append(" (CI gibi yok sayıldı; derleme hataları kontrollerde çıkar)")
                report.append('\n')
                saveImportCache(projectDir, repoKey, project, engine, envProvider)
            }
            for (check in plan.checks) {
                onProgress("Godot · ${check.label}")
                val bin = bins.getValue(check.engine.tag)
                val res =
                    withHeartbeat("Godot · ${check.label} sürüyor", onProgress) {
                        commandRunner(
                            listOf(bin.path) + check.args,
                            File(root, check.workdir),
                            engineEnv(bin),
                            check.timeoutSec,
                        )
                    }
                val scriptError =
                    check.failOnScriptErrors &&
                        (res.output.contains("SCRIPT ERROR:") || res.output.contains("Parse Error:"))
                val exit = if (res.exitCode == 0 && scriptError) 1 else res.exitCode
                report.append("\n$ (${check.workdir}) ${check.label}\nexit=$exit")
                if (exit == 124) report.append(" (zaman aşımı ${check.timeoutSec}s)")
                if (scriptError) report.append(" (çıktıda betik hatası)")
                report.append('\n')
                if (exit != 0) {
                    report.append(res.output.takeLast(MAX_OUTPUT_PER_CHECK)).append('\n')
                    if (firstFailure == 0) firstFailure = exit
                } else {
                    report.append(res.output.lines().filter { it.isNotBlank() }.takeLast(5).joinToString("\n")).append('\n')
                }
            }
            report.append(if (firstFailure == 0) "\nGodot kontrolleri geçti (${plan.checks.size})." else "\nGodot kontrolleri başarısız.")
            return RunResult(firstFailure, report.toString())
        } finally {
            restoreEngineWrites(root, before, commandRunner)
        }
    }

    /** Long engine runs report progress every minute, so the job watchdog does not take them for a stall. */
    private fun <T> withHeartbeat(
        label: String,
        onProgress: (String) -> Unit,
        block: () -> T,
    ): T {
        val beat =
            Thread {
                try {
                    var minutes = 0
                    while (true) {
                        Thread.sleep(60_000L)
                        minutes++
                        runCatching { onProgress("$label · $minutes dk") }
                    }
                } catch (_: InterruptedException) {
                }
            }.apply {
                isDaemon = true
                name = "godot-heartbeat"
                start()
            }
        try {
            return block()
        } finally {
            beat.interrupt()
        }
    }

    private fun engineEnv(bin: File): Map<String, String> =
        mapOf(
            "GODOT_BIN" to bin.path,
            "PATH" to bin.parentFile.path + File.pathSeparator + (System.getenv("PATH") ?: "/usr/bin:/bin"),
        )

    /** [shellEnvironment] for [root] when its engine is already installed (no download); null otherwise. */
    fun installedShellEnvironment(
        root: File,
        envProvider: (String) -> String? = System::getenv,
    ): Map<String, String>? {
        envProvider("TESSERA_GODOT_BIN")?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.canExecute() }?.let {
            return shellEnvironment(it)
        }
        val engine = runCatching { planFor(root) }.getOrNull()?.checks?.firstOrNull()?.engine ?: return null
        val bin = File(File(home(envProvider), engine.tag), "godot")
        return if (bin.isFile && bin.canExecute()) shellEnvironment(bin) else null
    }

    /** Environment for `run_shell` in a Godot worktree, once an engine is installed: `godot` and `$GODOT_BIN` work. */
    fun shellEnvironment(bin: File): Map<String, String> = engineEnv(bin) + mapOf("GODOT_BIN" to bin.path)

    private fun cacheDir(
        repoKey: String,
        project: String,
        engine: Engine,
        envProvider: (String) -> String?,
    ): File {
        val safe = (repoKey + "__" + project + "__" + engine.tag).replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(home(envProvider), "import-cache/$safe")
    }

    private fun restoreImportCache(
        projectDir: File,
        repoKey: String,
        project: String,
        engine: Engine,
        envProvider: (String) -> String?,
    ) {
        val cache = cacheDir(repoKey, project, engine, envProvider)
        val target = File(projectDir, ".godot")
        if (!cache.isDirectory || target.exists()) return
        runCatching { cache.copyRecursively(target, overwrite = true) }
    }

    private fun saveImportCache(
        projectDir: File,
        repoKey: String,
        project: String,
        engine: Engine,
        envProvider: (String) -> String?,
    ) {
        val src = File(projectDir, ".godot")
        if (!src.isDirectory) return
        val size = src.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        if (size > MAX_IMPORT_CACHE_BYTES) return
        val cache = cacheDir(repoKey, project, engine, envProvider)
        val tmp = File(cache.parentFile, cache.name + ".tmp")
        runCatching {
            tmp.deleteRecursively()
            src.copyRecursively(tmp, overwrite = true)
            cache.deleteRecursively()
            check(tmp.renameTo(cache))
        }.onFailure { tmp.deleteRecursively() }
    }

    /** `git status --porcelain` paths (tracked changes and untracked, not ignored). */
    private fun gitDirtyPaths(
        root: File,
        runner: (List<String>, File, Map<String, String>, Int) -> RunResult,
    ): Set<String>? {
        val r = runner(listOf("git", "status", "--porcelain", "--untracked-files=all", "-z"), root, emptyMap(), 60)
        if (r.exitCode != 0) return null
        return r.output.split('\u0000').filter { it.length > 3 }.map { it.substring(3) }.toSet()
    }

    private fun restoreEngineWrites(
        root: File,
        before: Set<String>?,
        runner: (List<String>, File, Map<String, String>, Int) -> RunResult,
    ) {
        before ?: return
        val r = runner(listOf("git", "status", "--porcelain", "--untracked-files=all", "-z"), root, emptyMap(), 60)
        if (r.exitCode != 0) return
        val entries = r.output.split('\u0000').filter { it.length > 3 }
        val tracked = ArrayList<String>()
        for (e in entries) {
            val path = e.substring(3)
            if (path in before) continue
            if (e.startsWith("??")) {
                File(root, path).takeIf { it.canonicalPath.startsWith(root.canonicalPath) }?.delete()
            } else {
                tracked += path
            }
        }
        if (tracked.isNotEmpty()) runner(listOf("git", "checkout", "--") + tracked, root, emptyMap(), 60)
    }

    private fun defaultRun(
        args: List<String>,
        workdir: File,
        env: Map<String, String>,
        timeoutSec: Int,
    ): RunResult {
        val r = VpsLocalTools.runWithTimeout(args, workdir, env, timeoutSec)
        return RunResult(r.exitCode, r.output)
    }
}
