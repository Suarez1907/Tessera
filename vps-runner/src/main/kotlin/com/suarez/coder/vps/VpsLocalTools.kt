package com.suarez.coder.vps

import com.suarez.coder.harness.StagedTransaction
import com.suarez.coder.llm.Http
import com.suarez.coder.prompt.RtkOutputCompressor
import com.suarez.coder.security.SecretDetector
import com.suarez.coder.vps.conversation.PullRequestState
import com.suarez.coder.vps.core.Downloads
import com.suarez.coder.vps.core.TreeState
import com.suarez.coder.vps.edit.TolerantBlockMatcher
import com.suarez.coder.vps.sandbox.OsSandboxConfig
import com.suarez.coder.vps.sandbox.OsWorktreeSandbox
import com.suarez.coder.vps.verify.GradleTestTaskPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * İzole `git worktree` (`/opt/workspaces/worktrees/{jobId}`) sınırları içinde yerel SSD araçları:
 * `rg_search`, `read_file`, `patch_file`, `apply_patch`, `write_file`, `delete_file`,
 * `run_gradle`, `run_shell`, `list_files`, `git_inspect`, `verify_web_ui`.
 *
 * - Tüm yollar kök dizine göre çözülür; path traversal (`..`, mutlak yol, symlink kaçışı) engellenir.
 * - `run_shell` yalnızca worktree dizininde `bash -lc` çalıştırır. Engelleme listesi yalnızca
 *   konak kaçışı / yıkıcı komutlardır (`rm -rf /`, `sudo`, `main`'e push, …).
 * - İş sonunda `git commit` + feature dalına push + GitHub **Draft** PR
 *   (`draft=true`; `allowAutoMerge=false` sabit, merge asla çağrılmaz, `main` hedef dal olamaz).
 */
class VpsLocalTools(
    val root: File,
    private val commandRunner: CommandRunner = DefaultCommandRunner,
    private val gradleRunner: ((String) -> GradleResult)? = null,
    private val githubApiBase: String = "https://api.github.com",
    private val httpClient: OkHttpClient = Http.client,
    private val envProvider: (String) -> String? = System::getenv,
    private val shellRunner: ShellRunner = DefaultShellRunner,
    private val toolLookup: (String) -> Boolean = VpsToolkitProbe::onPath,
    private val lspClient: com.suarez.coder.vps.lsp.HotSandboxLspClient? = null,
) {
    data class CommandResult(
        val exitCode: Int,
        val output: String,
    )

    data class GradleResult(
        val exitCode: Int,
        val output: String,
    )

    data class PatchHunk(
        val oldBlock: String,
        val newBlock: String,
    )

    open class AdversarialDiffUnavailableException(
        message: String,
    ) : IOException(message)

    /**
     * Pre-PR Security & Lint Gate sonucu.
     * [feedback] ham sır içermez; sızıntı satırları `secret=***REDACTED***` ile yazılır.
     * [checklist] Draft PR gövdesindeki `Security & Lint Gate` bölümüdür.
     */
    data class SecurityLintGateResult(
        val blocked: Boolean,
        val feedback: String,
        val checklist: String,
        val findings: List<GateFinding> = emptyList(),
        val ktlintAutoFormatted: Boolean = false,
        val ktlintWarnOnly: Boolean = false,
    ) {
        val blockedOnlyByKtlint: Boolean
            get() =
                blocked &&
                    findings.any { it.tool == "ktlint" && it.status == "fail" } &&
                    findings.none { it.tool != "ktlint" && it.status == "fail" }
    }

    data class GateFinding(
        val tool: String,
        val status: String,
        val detail: String = "",
    )

    data class RebaseResult(
        val kind: Kind,
        val conflictingFiles: List<String> = emptyList(),
        val summary: String = "",
        val codeFilesChanged: Boolean = false,
        /** True when the base branch was merged and no commit was rewritten. After a conflict that merge is under way, with the conflicts in the files. */
        val merged: Boolean = false,
    ) {
        enum class Kind { UP_TO_DATE, CLEAN, CONFLICT, ERROR }
    }

    /** Sonuç: erken durma/HARD_STOP öncesi çalışma dalına alınan güvenli WIP checkpoint özeti. */
    data class WipCheckpointResult(
        val pushed: Boolean,
        val branch: String,
        val changedFiles: List<String> = emptyList(),
        val commitSha: String = "",
        val skippedReason: String = "",
        val committed: Boolean = pushed,
    )

    /** Squash auto-merge sonucu; sır içermez, hata mesajları redakte edilir. */
    data class MergePrResult(
        val merged: Boolean,
        val sha: String = "",
        val message: String = "",
        val httpCode: Int = 0,
    )

    /** GitHub Release yayınlama sonucu; sır içermez. */
    data class ReleasePublishResult(
        val published: Boolean,
        val tagName: String = "",
        val htmlUrl: String = "",
        val message: String = "",
        val httpCode: Int = 0,
    )

    /** `git diff --stat` captured by the latest commit attempt. */
    var lastDiffStat: String = ""
        private set

    /** What a delivered change did to one file. A binary file counts no lines. */
    data class FileCount(
        val path: String,
        val added: Int,
        val removed: Int,
    )

    /** The files behind [lastDiffStat], for clients that list them. */
    var lastChange: List<FileCount> = emptyList()
        private set

    /** `git rev-parse HEAD` after a successful push. Blank when the push did not happen. */
    var lastHeadSha: String = ""
        private set

    /** GraphQL node id of the PR created or reused by the latest delivery. */
    var lastPrNodeId: String = ""
        private set

    val rtkShellBytesSaved = AtomicLong(0L)
    val rtkShellTokensSaved = AtomicLong(0L)
    val rtkShellCalls = AtomicLong(0L)

    /** Paths whose whole content this instance has seen (a full read or its own write). write_file needs one. */
    private val fullyKnownPaths: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())

    private var isolatedToolRef: String? = null

    fun interface CommandRunner {
        fun run(
            args: List<String>,
            workdir: File,
        ): CommandResult

        fun run(
            args: List<String>,
            workdir: File,
            environment: Map<String, String>,
        ): CommandResult = run(args, workdir)
    }

    fun interface ShellRunner {
        fun run(
            command: String,
            workdir: File,
            timeoutSec: Int,
        ): CommandResult

        /** [environment] adds to the (secret-stripped) process environment, e.g. the Godot engine on `PATH`. */
        fun run(
            command: String,
            workdir: File,
            timeoutSec: Int,
            environment: Map<String, String>,
        ): CommandResult = run(command, workdir, timeoutSec)

        /** [onOutput] gets the output as it comes, from another thread. */
        fun run(
            command: String,
            workdir: File,
            timeoutSec: Int,
            environment: Map<String, String>,
            onOutput: ((String) -> Unit)?,
        ): CommandResult = run(command, workdir, timeoutSec, environment)
    }

    /** Godot repositories: runs the repo's headless CI checks; `run_gradle` uses it when there is no Gradle wrapper. */
    @Volatile
    var godotVerifier: (() -> GradleResult)? = null

    /** Extra `run_shell` environment for this worktree (set once a Godot engine is installed for it). */
    @Volatile
    var shellEnvironment: Map<String, String> = emptyMap()

    /**
     * True while the agent of an evaluation job works. Its answer is a commit of a public repository, and models do download
     * it from there. Programs that a command starts (git, curl, pip, ...) then get a proxy that does not exist, except for
     * package registries. Gradle does not read these variables, so builds still find their dependencies.
     */
    @Volatile
    var networkClosed: Boolean = false

    /** Everything the user wrote to this job. A large new file goes into a commit only when it is named here. */
    @Volatile
    internal var userWords: String = ""

    /** The sounds and pictures of a film are its own, however large they are. */
    internal fun isAskedFor(path: String): Boolean = studio != null || Downloads.isNamedIn(userWords, path)

    /** [newPaths] without what the job only downloaded. */
    internal fun withoutDownloads(newPaths: List<String>): List<String> =
        Downloads.among(root, newPaths, ::isAskedFor).let { found -> newPaths.filterNot { path -> found.any { it.holds(path) } } }

    private fun downloadsIn(worktree: File): List<Downloads.Found> {
        val runner = if (commandRunner === DefaultCommandRunner) FullOutputCommandRunner else commandRunner
        val tree = TreeState(worktree) { args -> runner.run(args, worktree).let { TreeState.Result(it.exitCode, it.output) } }
        return runCatching { tree.apply { wanted = ::isAskedFor }.downloads() }.getOrDefault(emptyList())
    }

    /** `git add -A` without what the job only downloaded. */
    private fun stageAllBut(
        downloads: List<Downloads.Found>,
        worktree: File,
        label: String,
    ) {
        checked(if (downloads.isEmpty()) GIT_ADD_ALL_ARGS else Downloads.addAllBut(downloads), worktree, label)
        if (downloads.isNotEmpty()) runCatching { commandRunner.run(Downloads.unstage(downloads), worktree) }
    }

    /** Programs that earlier jobs installed. Null for a job that has only what the machine brings. */
    @Volatile
    internal var toolbox: com.suarez.coder.vps.abilities.Toolbox? = null

    /** Set for a job that makes a film. */
    @Volatile
    internal var studio: com.suarez.coder.vps.film.FilmStudio? = null

    private fun commandEnvironment(): Map<String, String> {
        val chains = toolchains()
        val kept = toolbox?.let { runCatching { it.environment(chains.getValue("PATH")) }.getOrNull() }.orEmpty()
        val own = shellEnvironment + (if (networkClosed) NO_NETWORK else emptyMap()) + shellTmpEnvironment() + chains + kept
        return own + studio?.environment(own.getValue("PATH")).orEmpty()
    }

    /** Says why [command] may not run because of a path in it. The toolbox is outside the worktree, and still a job's to use. */
    internal fun pathBlockReason(command: String): String? = shellWorktreeBlockReason(command, root, listOfNotNull(toolbox?.home, studio?.tools))

    private fun toolchains(): Map<String, String> =
        Toolchains.environment(shellEnvironment["PATH"] ?: envProvider("PATH") ?: System.getenv("PATH") ?: "/usr/bin:/bin", env = envProvider)

    /** True when a shell command of this job finds the program [name]. */
    internal fun hasTool(name: String): Boolean = toolchains().getValue("PATH").split(File.pathSeparatorChar).any { File(it, name).canExecute() }

    /** The build folder of a Rust workspace, handed on from job to job. */
    @Volatile
    internal var cargoBuild: com.suarez.coder.vps.rust.KeptCargoBuild? = null

    /** Fetches the imports of a Godot project that an earlier job kept. */
    @Volatile
    internal var godotImports: Lazy<Unit>? = null

    /** What the first run of a build tool in a new worktree can take over from an earlier job. */
    private fun prepareFor(command: String) {
        if (CARGO_CALL.containsMatchIn(command)) cargoBuild?.take()
        if (GODOT_CALL.containsMatchIn(command)) godotImports?.value
    }

    /** Says why a command could not connect, so that the model does not look for the cause. */
    private fun networkNote(output: String): String = if (networkClosed && NO_CONNECTION.containsMatchIn(output)) "\n$NO_NETWORK_NOTE" else ""

    /** Optional CodeGraph index for this worktree. Inert unless [com.suarez.coder.vps.codegraph.CodeGraphCli.startIndexInBackground] runs. */
    val codeGraph: com.suarez.coder.vps.codegraph.CodeGraphCli by lazy {
        com.suarez.coder.vps.codegraph.CodeGraphCli.create(root, envProvider)
    }

    /**
     * `TMPDIR`, `TEMP` and `TMP` for `run_shell`: the worktree's `.tessera/tmp` directory, created on first use.
     * Tools that need a temp dir then never reach for `/tmp`, which the worktree guard blocks. `git status` does not show
     * the directory, nor what the command's own tools leave behind: a worker that saw such files spent turns on deleting them,
     * and those that the last check left behind were delivered. `pip install --user` puts packages there as well, where
     * Python finds them.
     */
    private fun shellTmpEnvironment(): Map<String, String> {
        val dir = File(root.canonicalFile, SHELL_TMP_RELATIVE_DIR)
        dir.mkdirs()
        GitExclude.add(root, listOf("/$SHELL_TMP_RELATIVE_DIR/") + GitExclude.GENERATED)
        val path = dir.path
        return mapOf("TMPDIR" to path, "TEMP" to path, "TMP" to path, "PYTHONUSERBASE" to "$path/python")
    }

    /** Commit öncesi SecretScanner / ProofCarryingPatchGate bu sahneyi doğrular. */
    val staged = StagedTransaction()

    // ---------------------------------------------------------------- yol güvenliği

    fun resolve(path: String): File {
        val clean = path.trim().replace('\\', '/')
        require(clean.isNotBlank()) { "Boş dosya yolu" }
        require(!clean.startsWith("/")) { "Mutlak yol yasak: $path" }
        require(clean.split('/').none { it == ".." }) { "Path traversal engellendi: $path" }
        val rootCanonical = root.canonicalFile
        val target = File(root, clean).canonicalFile
        if (target != rootCanonical && !target.path.startsWith(rootCanonical.path + File.separator)) {
            throw SecurityException("Worktree sınırı dışına çıkılamaz: $path")
        }
        return target
    }

    /**
     * Definition of the symbol at [path] `line` (1-based, as read_file shows it) and [character] (0-based column).
     * Sends the worker's current file text, so unsaved edits count. Never throws: failures are one-line messages.
     */
    fun findDefinition(
        path: String,
        line: Int,
        character: Int,
    ): String {
        val client = lspClient ?: return "LSP unavailable: HOT_SANDBOX_URL is not set; use rg_search instead."
        val f = runCatching { resolve(path) }.getOrNull()
        if (f == null || !f.isFile) return "LSP: no such file $path; use rg_search instead."
        val text = runCatching { f.readText() }.getOrNull() ?: return "LSP: $path is not readable; use rg_search instead."
        val content = text.takeIf { it.length <= LSP_MAX_CONTENT_CHARS }
        return when (
            val outcome =
                client.definition(relative(f), (line - 1).coerceAtLeast(0), character.coerceAtLeast(0), content)
        ) {
            is com.suarez.coder.vps.lsp.HotSandboxLspClient.Outcome.Found -> outcome.text.take(LSP_OUTPUT_MAX_CHARS)
            is com.suarez.coder.vps.lsp.HotSandboxLspClient.Outcome.Failed -> outcome.message
        }
    }

    /**
     * Usages of the symbol at [path] `line` (1-based) and [character] (0-based column), declaration excluded, capped at 200.
     * Same input handling as [findDefinition]. Never throws: failures are one-line messages.
     */
    fun findReferences(
        path: String,
        line: Int,
        character: Int,
    ): String {
        val client = lspClient ?: return "LSP unavailable: HOT_SANDBOX_URL is not set; use rg_search instead."
        val f = runCatching { resolve(path) }.getOrNull()
        if (f == null || !f.isFile) return "LSP: no such file $path; use rg_search instead."
        val text = runCatching { f.readText() }.getOrNull() ?: return "LSP: $path is not readable; use rg_search instead."
        val content = text.takeIf { it.length <= LSP_MAX_CONTENT_CHARS }
        return when (
            val outcome =
                client.references(relative(f), (line - 1).coerceAtLeast(0), character.coerceAtLeast(0), content)
        ) {
            is com.suarez.coder.vps.lsp.HotSandboxLspClient.Outcome.Found -> outcome.text.take(LSP_OUTPUT_MAX_CHARS)
            is com.suarez.coder.vps.lsp.HotSandboxLspClient.Outcome.Failed -> outcome.message
        }
    }

    /** Records that the model already has the whole of [path] in context (e.g. a swarm prefetch), so write_file may replace it. */
    fun markFullyKnown(path: String) {
        runCatching { relative(resolve(path)) }.getOrNull()?.let { fullyKnownPaths += it }
    }

    private fun relative(file: File): String =
        file.canonicalFile.path
            .removePrefix(root.canonicalFile.path + File.separator)
            .replace('\\', '/')

    // ---------------------------------------------------------------- worktree hazırlığı

    /**
     * İzole worktree: ayna klon + `git worktree add --detach`. Kimlik doğrulama URL'ye veya argv'ye yazılmaz.
     *
     * Ayna tek ağ isteğiyle güncellenir, [warmUp] az önce güncellediyse hiç istek gitmez. Uzak dal GitHub'da varsa
     * (ör. kırmızı bir PR dalı düzeltiliyorsa) worktree o dal üzerinden, yoksa [baseBranch] üzerinden açılır.
     */
    fun prepareWorktree(
        repo: String,
        baseBranch: String,
        githubToken: String,
        targetBranch: String = baseBranch,
    ) {
        // baseBranch=main güvenli: worktree detached main üzerinden açılır; newBranch ayrı bir
        // feat/evo/fix dalıdır. targetBranch (newBranch) main/master olamaz.
        require(!targetBranch.equals("main", ignoreCase = true)) { "KIRMIZI ÇİZGİ: main worktree'si açılamaz" }
        require(!targetBranch.equals("master", ignoreCase = true)) { "KIRMIZI ÇİZGİ: master worktree'si açılamaz" }
        require(baseBranch.isNotBlank()) { "baseBranch boş olamaz" }
        require(targetBranch.isNotBlank()) { "targetBranch boş olamaz" }
        val mirror = jobMirror(repo)
        withMirrorLock(mirror) {
            // Whoever wrote to GitHub since the warm-up is met again before delivery, so one job may start from it.
            if (!takeWarm(mirror, targetBranch)) updateMirror(mirror, repo, githubToken, setOf(baseBranch, targetBranch))
            // The worker may commit too, a merge for instance, and git refuses that on a machine that names no user.
            commandRunner.run(listOf("git", "-C", mirror.absolutePath, "config", "user.name", COMMITTER_NAME), mirror)
            commandRunner.run(listOf("git", "-C", mirror.absolutePath, "config", "user.email", COMMITTER_EMAIL), mirror)
            val isOnGitHub = hasBranch(mirror, targetBranch)
            checked(
                listOf("git", "-C", mirror.absolutePath, "worktree", "add", "--detach", root.absolutePath, if (isOnGitHub) targetBranch else baseBranch),
                mirror,
                "git worktree add",
            )
            seenOnGitHub = if (isOnGitHub) shaOf("HEAD") else ""
        }
    }

    /** A worktree for a film. The repository [repo] lives on this machine alone, and a new film begins with the files in [start]. */
    internal fun prepareFilmWorktree(
        repo: String,
        start: File,
    ) {
        val mirror = jobMirror(repo)
        start.mkdirs()
        withMirrorLock(mirror) {
            fun git(vararg args: String): String {
                val done = commandRunner.run(listOf("git", "--git-dir=${mirror.absolutePath}", "--work-tree=${start.absolutePath}") + args, start)
                if (done.exitCode != 0) throw IOException("git ${args.first()} başarısız (exit=${done.exitCode}): ${done.output.take(400)}")
                return done.output.trim()
            }

            if (!File(mirror, "HEAD").isFile) {
                checked(listOf("git", "init", "--bare", "-q", mirror.absolutePath), start, "git init")
                // An earlier version of a film is a set of files that no branch leads to.
                val settings = mapOf("gc.auto" to "0", "gc.pruneExpire" to "never", "user.name" to COMMITTER_NAME, "user.email" to COMMITTER_EMAIL)
                settings.forEach { (key, value) -> git("config", key, value) }
            }
            git("add", "-A", "-f", ".")
            val files = git("write-tree")
            val newest = commandRunner.run(listOf("git", "-C", mirror.absolutePath, "rev-parse", "-q", "--verify", "refs/heads/main^{tree}"), start)
            if (newest.output.trim() != files) {
                val before = if (newest.exitCode == 0) arrayOf("-p", "refs/heads/main") else emptyArray()
                git("update-ref", "refs/heads/main", git("commit-tree", files, *before, "-m", "What a film starts with"))
            }
            checked(listOf("git", "-C", mirror.absolutePath, "worktree", "add", "--detach", root.absolutePath, "main"), start, "git worktree add")
        }
    }

    /**
     * Brings the copy of [repo] up to date while the user still types. The next job then starts without asking GitHub. Nothing
     * else depends on it: a job that comes much later, or a second one, looks for itself.
     */
    fun warmUp(
        repo: String,
        baseBranch: String,
        githubToken: String,
    ) {
        val mirror = jobMirror(repo)
        withMirrorLock(mirror) {
            if (isWarm(mirror)) return
            updateMirror(mirror, repo, githubToken, setOf(baseBranch))
            WARMED_AT_NS[mirror.absolutePath] = System.nanoTime()
        }
    }

    private fun jobMirror(repo: String): File {
        val parent = root.parentFile ?: root
        parent.mkdirs()
        return File(parent, repo.substringAfterLast('/') + "-mirror.git")
    }

    private fun isWarm(mirror: File): Boolean = WARMED_AT_NS[mirror.absolutePath]?.let { System.nanoTime() - it < WARM_FOR_NS } == true

    /** False too when another worktree holds [branch], because an update leaves the branches of others alone. */
    private fun takeWarm(
        mirror: File,
        branch: String,
    ): Boolean = isWarm(mirror).also { WARMED_AT_NS.remove(mirror.absolutePath) } && "refs/heads/$branch" !in liveWorktreeBranchRefs(mirror)

    /** Afterwards the branches of [mirror] are the ones on GitHub, but for those that other jobs have checked out. */
    private fun updateMirror(
        mirror: File,
        repo: String,
        githubToken: String,
        mustUpdate: Set<String>,
    ) {
        val token = VpsJobSpec.resolveGithubToken(githubToken, envProvider)
        val environment = authenticatedGitEnvironment(token)
        val url = "https://github.com/$repo.git"
        if (mirror.exists()) {
            fetchMirrorKeepingLiveBranches(mirror, url, token, environment, mustUpdate)
        } else {
            checked(listOf("git", "clone", "--mirror", url, mirror.absolutePath), mirror.parentFile, "git clone --mirror", token, environment)
        }
    }

    private fun hasBranch(
        mirror: File,
        branch: String,
    ): Boolean =
        commandRunner.run(listOf("git", "-C", mirror.absolutePath, "rev-parse", "--quiet", "--verify", "refs/heads/$branch^{commit}"), mirror)
            .let { it.exitCode == 0 && it.output.isNotBlank() }

    /** Creates a disposable detached worktree for the authenticated tool endpoints. */
    fun prepareIsolatedToolWorktree(
        repo: String,
        branch: String,
        githubToken: String = "",
    ) {
        require(isSafeRepository(repo)) { "repo geçersiz" }
        require(isSafeBranch(branch)) { "branch geçersiz" }
        require(!root.exists() || root.list()?.isEmpty() == true) { "worktree hedefi boş değil" }
        val refCheck = commandRunner.run(listOf("git", "check-ref-format", "--branch", branch), root.parentFile ?: root)
        require(refCheck.exitCode == 0) { "branch geçersiz" }
        val mirrorParent = root.parentFile ?: root
        mirrorParent.mkdirs()
        val mirror = File(mirrorParent, mirrorName(repo))
        val effectiveToken = VpsJobSpec.resolveGithubToken(githubToken, envProvider)
        val url = "https://github.com/$repo.git"
        val gitEnvironment = authenticatedGitEnvironment(effectiveToken)
        val toolRef = "refs/tessera/tool-${UUID.randomUUID()}"
        withMirrorLock(mirror) {
            if (!mirror.exists()) {
                checked(
                    listOf("git", "clone", "--mirror", url, mirror.absolutePath),
                    mirrorParent,
                    "git clone --mirror",
                    effectiveToken,
                    gitEnvironment,
                )
            } else {
                fetchMirrorKeepingLiveBranches(mirror, url, effectiveToken, gitEnvironment, mustUpdate = setOf(branch))
            }
            val fetched =
                commandRunner.run(
                    listOf("git", "-C", mirror.absolutePath, "fetch", url, "$branch:$toolRef"),
                    mirror,
                    gitEnvironment,
                )
            if (fetched.exitCode != 0) throw IOException("GitHub dalı alınamadı (exit=${fetched.exitCode})")
            isolatedToolRef = toolRef
            try {
                checked(
                    listOf("git", "-C", mirror.absolutePath, "worktree", "add", "--detach", root.absolutePath, toolRef),
                    mirror,
                    "git worktree add",
                )
            } catch (t: Throwable) {
                commandRunner.run(listOf("git", "-C", mirror.absolutePath, "update-ref", "-d", toolRef), mirror)
                isolatedToolRef = null
                throw t
            }
        }
    }

    /** Removes an endpoint worktree while retaining its reusable mirror. */
    fun cleanupIsolatedToolWorktree(repo: String) {
        if (isSafeRepository(repo)) {
            val mirror = File(root.parentFile ?: root, mirrorName(repo))
            if (mirror.exists()) {
                withMirrorLock(mirror) {
                    runCatching {
                        commandRunner.run(
                            listOf("git", "-C", mirror.absolutePath, "worktree", "remove", "--force", root.absolutePath),
                            mirror,
                        )
                        commandRunner.run(listOf("git", "-C", mirror.absolutePath, "worktree", "prune"), mirror)
                        isolatedToolRef?.let { commandRunner.run(listOf("git", "-C", mirror.absolutePath, "update-ref", "-d", it), mirror) }
                    }
                }
            }
        }
        isolatedToolRef = null
        runCatching { root.deleteRecursively() }
    }

    /**
     * Resolves the exact bare mirror backing [root] (the integration worktree).
     * `prepareWorktree` clones `<repoName>-mirror.git` while sub-worktrees historically
     * used `<owner>-<repo>-mirror.git`; two mirrors made merge fail with
     * "not something we can merge". Prefer `git rev-parse --git-common-dir` from [root],
     * falling back to [resolveExistingJobMirror] / [mirrorName].
     */
    internal fun resolveRootMirror(
        mirrorParent: File,
        repo: String,
    ): File {
        if (root.isDirectory && File(root, ".git").exists()) {
            val commonDir =
                runCatching {
                    commandRunner.run(
                        listOf("git", "-C", root.absolutePath, "rev-parse", "--path-format=absolute", "--git-common-dir"),
                        root,
                    )
                }.getOrNull()
            if (commonDir != null && commonDir.exitCode == 0) {
                val path =
                    commonDir.output
                        .lineSequence()
                        .map { it.trim() }
                        .firstOrNull { it.isNotBlank() }
                if (!path.isNullOrBlank()) {
                    val resolved = runCatching { File(path).canonicalFile }.getOrElse { File(path) }
                    if (resolved.isDirectory) return resolved
                }
            }
        }
        resolveExistingJobMirror(mirrorParent, repo)?.let { return it }
        val rootParent = root.parentFile
        if (rootParent != null && rootParent.absolutePath != mirrorParent.absolutePath) {
            resolveExistingJobMirror(rootParent, repo)?.let { return it }
        }
        return File(mirrorParent, mirrorName(repo))
    }

    private fun resolveExistingJobMirror(
        parent: File,
        repo: String,
    ): File? {
        val candidates =
            buildList {
                if (repo.isNotBlank()) add(File(parent, repo.substringAfterLast('/') + "-mirror.git"))
                if (isSafeRepository(repo)) add(File(parent, mirrorName(repo)))
            }.distinctBy { it.absolutePath }
        return candidates.firstOrNull { it.exists() && it.isDirectory }
    }

    // ---------------------------------------------------------------- paralel swarm worktree'leri

    /** Yapılandırılmış swarm merge sonucu; sır içermez. */
    data class SwarmMergeResult(
        val success: Boolean,
        val mergedBranches: List<String> = emptyList(),
        val conflictFiles: List<String> = emptyList(),
        val errorOutput: String = "",
    )

    /** Alt worktree commit sonucu; boş değişiklikte commit atlanır (hata fırlatılmaz). */
    data class SwarmCommitResult(
        val committed: Boolean,
        val skippedReason: String = "",
        val commitSha: String = "",
        val changedFiles: List<String> = emptyList(),
    )

    /**
     * İzole alt worktree: ayna üzerinden `baseBranch`'ten yerel `<branchName>` dalıyla açılır.
     * Alt dal **asla remote'a push edilmez**; yalnızca entegrasyon dalına yerel merge edilir.
     * Tüm mirror işlemleri [mirrorLockFor] ile korunur (thread-safe).
     */
    fun prepareSubWorktree(
        repo: String,
        baseBranch: String,
        githubToken: String,
        branchName: String,
        worktreeDir: File,
        startRef: String = baseBranch,
    ) {
        require(isSafeRepository(repo)) { "repo geçersiz" }
        require(isSafeBranch(branchName)) { "branchName geçersiz" }
        require(!branchName.equals("main", ignoreCase = true)) { "KIRMIZI ÇİZGİ: main alt dalı açılamaz" }
        require(!branchName.equals("master", ignoreCase = true)) { "KIRMIZI ÇİZGİ: master alt dalı açılamaz" }
        require(baseBranch.isNotBlank()) { "baseBranch boş olamaz" }
        require(startRef.isNotBlank()) { "startRef boş olamaz" }
        require(isSafeBranch(startRef) || startRef == baseBranch || Regex("^[0-9a-fA-F]{40}$").matches(startRef)) { "startRef geçersiz" }
        require(worktreeDir.absolutePath != root.absolutePath) { "alt worktree ana worktree olamaz" }
        val effectiveToken = VpsJobSpec.resolveGithubToken(githubToken, envProvider)
        val gitEnvironment = authenticatedGitEnvironment(effectiveToken)
        val url = "https://github.com/$repo.git"
        val mirrorParent = worktreeDir.parentFile ?: root.parentFile ?: root
        mirrorParent.mkdirs()
        // Exact mirror backing the integration worktree (root) — never a second bare mirror.
        val mirror = resolveRootMirror(mirrorParent, repo)
        withMirrorLock(mirror) {
            // Swarm mirror prune düzeltmesi: mirror zaten varsa fetch --prune ÇALIŞTIRMA.
            // Mirror, iş başında prepareJobWorktree/prepareWorktree tarafından taze fetch'lenmiştir.
            // `fetch --prune` + `+refs/heads/*:refs/heads/*` refspec'i, GitHub'a henüz push
            // edilmemiş aktif yerel Swarm/entegrasyon dallarını (refs/heads/feat/vps-*) siler.
            // Bu yüzden yalnızca mirror yoksa clone yapılır; varsa dokunulmaz.
            if (!mirror.exists()) {
                checked(
                    listOf("git", "clone", "--mirror", url, mirror.absolutePath),
                    mirrorParent,
                    "git clone --mirror",
                    effectiveToken,
                    gitEnvironment,
                )
            }
            // Eski yerel alt dal kalıntısı varsa temizle (yeniden koşum güvenliği).
            // Yalnızca oluşturulan alt dal silinir; kardeş/entegrasyon ref'leri korunur.
            runCatching {
                commandRunner.run(listOf("git", "-C", mirror.absolutePath, "update-ref", "-d", "refs/heads/$branchName"), mirror)
            }
            // Stale worktree cleanup: remove any pre-existing dir registered in mirror.
            runCatching {
                commandRunner.run(
                    listOf("git", "-C", mirror.absolutePath, "worktree", "remove", "--force", worktreeDir.absolutePath),
                    mirror,
                )
            }
            if (worktreeDir.exists()) {
                runCatching { worktreeDir.deleteRecursively() }
            }
            runCatching {
                commandRunner.run(listOf("git", "-C", mirror.absolutePath, "worktree", "prune"), mirror)
            }
            worktreeDir.parentFile?.mkdirs()
            val effectiveStartRef = resolveSubWorktreeStartRef(mirror, startRef, baseBranch)
            checked(
                listOf("git", "-C", mirror.absolutePath, "worktree", "add", "-b", branchName, worktreeDir.absolutePath, effectiveStartRef),
                mirror,
                "git worktree add (swarm sub)",
            )
        }
    }

    /**
     * [startRef] mirror'da yerel dal olarak varsa onu, yoksa [baseBranch]'i döner.
     * Entegrasyon dalı (`spec.newBranch`) ana worktree'de yerel daldır; mirror fetch'i
     * onu `refs/heads/<newBranch>` olarak yansıtır. Bulunamazsa sessizce tabana düşülür.
     */
    internal fun resolveSubWorktreeStartRef(
        mirror: File,
        startRef: String,
        baseBranch: String,
    ): String {
        if (startRef.isBlank() || startRef == baseBranch) return baseBranch
        if (Regex("^[0-9a-fA-F]{40}$").matches(startRef)) {
            val shaCheck =
                runCatching {
                    commandRunner.run(
                        listOf("git", "-C", mirror.absolutePath, "rev-parse", "--verify", "--quiet", "$startRef^{commit}"),
                        mirror,
                    )
                }.getOrNull()
            if (shaCheck != null && shaCheck.exitCode == 0) return startRef
            return baseBranch
        }
        val local =
            runCatching {
                commandRunner.run(
                    listOf("git", "-C", mirror.absolutePath, "rev-parse", "--verify", "--quiet", "refs/heads/$startRef"),
                    mirror,
                )
            }.getOrNull()
        if (local != null && local.exitCode == 0) return startRef
        val remote =
            runCatching {
                commandRunner.run(
                    listOf("git", "-C", mirror.absolutePath, "rev-parse", "--verify", "--quiet", "refs/remotes/origin/$startRef"),
                    mirror,
                )
            }.getOrNull()
        return if (remote != null && remote.exitCode == 0) "origin/$startRef" else baseBranch
    }

    /**
     * Alt worktree'deki değişiklikleri güvenli staging ile commit'ler:
     * `git add -A` + ölümcül olmayan `git reset -q -- .local .gradle build .idea` +
     * `git diff --cached --quiet` guard'ı (boş commit asla hata vermez).
     */
    fun resolveHeadSha(dir: File): String {
        val r =
            runCatching {
                commandRunner.run(listOf("git", "-C", dir.absolutePath, "rev-parse", "--verify", "HEAD"), dir)
            }.getOrNull() ?: return ""
        if (r.exitCode != 0) return ""
        return normalizeHeadSha(r.output)
    }

    private fun committedFilesSince(
        worktreeDir: File,
        baseCommitSha: String,
    ): List<String> {
        if (baseCommitSha.isBlank()) return emptyList()
        return runCatching {
            commandRunner.run(listOf("git", "diff", "--name-only", "$baseCommitSha..HEAD"), worktreeDir)
        }.getOrNull()
            ?.takeIf { it.exitCode == 0 }
            ?.output
            ?.lineSequence()
            ?.map { normalizeChangedPath(it) }
            ?.filter { it.isNotBlank() && !isExcludedToolOrCachePath(it) }
            ?.distinct()
            ?.sorted()
            ?.toList()
            .orEmpty()
    }

    fun commitSubWorktreeChanges(
        worktreeDir: File,
        commitMessage: String,
        baseCommitSha: String = "",
    ): SwarmCommitResult {
        require(worktreeDir.isDirectory) { "alt worktree dizini yok: ${worktreeDir.name}" }
        val changed =
            runCatching {
                commandRunner.run(listOf("git", "status", "--porcelain", "-uall"), worktreeDir)
            }.getOrNull()
                ?.takeIf { it.exitCode == 0 }
                ?.output
                ?.lineSequence()
                ?.mapNotNull { line ->
                    if (line.length < 4) null else normalizeChangedPath(line.substring(3))
                }?.filter { it.isNotBlank() && !isExcludedToolOrCachePath(it) }
                ?.distinct()
                ?.sorted()
                ?.toList()
                .orEmpty()
        stageAllBut(downloadsIn(worktreeDir), worktreeDir, "git add (swarm sub)")
        runCatching { commandRunner.run(GIT_UNSTAGE_EXCLUDED_ARGS, worktreeDir) }
        val quiet = commandRunner.run(listOf("git", "diff", "--cached", "--quiet"), worktreeDir)
        if (quiet.exitCode == 0) {
            if (baseCommitSha.isNotBlank()) {
                val countResult =
                    runCatching {
                        commandRunner.run(listOf("git", "rev-list", "--count", "$baseCommitSha..HEAD"), worktreeDir)
                    }.getOrNull()
                val count = if (countResult != null && countResult.exitCode == 0) parseAheadCount(countResult.output) else 0
                if (count > 0) {
                    val committedFiles = committedFilesSince(worktreeDir, baseCommitSha)
                    val headSha = resolveHeadSha(worktreeDir)
                    return SwarmCommitResult(committed = true, commitSha = headSha, changedFiles = committedFiles)
                }
            }
            return SwarmCommitResult(committed = false, skippedReason = "değişiklik yok (boş commit atlandı)", changedFiles = changed)
        }
        checked(
            listOf("git", "-c", "user.name=Tessera VPS", "-c", "user.email=vps@tessera.local", "commit", "-m", commitMessage),
            worktreeDir,
            "git commit (swarm sub)",
        )
        val sha =
            normalizeHeadSha(
                runCatching { commandRunner.run(listOf("git", "rev-parse", "HEAD"), worktreeDir).output }.getOrDefault(""),
            )
        val union =
            (changed + committedFilesSince(worktreeDir, baseCommitSha))
                .filter { it.isNotBlank() && !isExcludedToolOrCachePath(it) }
                .distinct()
                .sorted()
        return SwarmCommitResult(committed = true, commitSha = sha, changedFiles = union)
    }

    /**
     * Alt dalları [subBranches] sırasında (çağıran topolojik sırayı verir) entegrasyon
     * worktree'sine `git merge --no-ff` ile birleştirir. Çatışmada `git merge --abort`
     * ile temiz geri alınır ve yapılandırılmış sonuç döner (istisna fırlatılmaz).
     */
    fun mergeSubBranchesIntoIntegration(
        integrationDir: File,
        subBranches: List<String>,
        /** Dal adı → birleştirilecek commit SHA'sı. Dal ref'i silinmiş olsa da commit birleştirilir. */
        commitShas: Map<String, String> = emptyMap(),
    ): SwarmMergeResult {
        require(integrationDir.isDirectory) { "entegrasyon worktree dizini yok" }
        val merged = ArrayList<String>()
        for (branch in subBranches) {
            val b = branch.trim()
            if (b.isBlank()) continue
            require(isSafeBranch(b)) { "alt dal adı geçersiz: $b" }
            val target =
                commitShas[b]?.trim()?.takeIf { Regex("^[0-9a-fA-F]{40}$").matches(it) } ?: b
            val merge =
                try {
                    commandRunner.run(
                        listOf(
                            "git",
                            "-c",
                            "user.name=Tessera VPS",
                            "-c",
                            "user.email=vps@tessera.local",
                            "merge",
                            "--no-ff",
                            "-m",
                            "merge(swarm): $b",
                            target,
                        ),
                        integrationDir,
                    )
                } catch (e: Exception) {
                    runCatching { commandRunner.run(listOf("git", "merge", "--abort"), integrationDir) }
                    throw e
                }
            if (merge.exitCode != 0) {
                val unmerged =
                    runCatching { commandRunner.run(listOf("git", "diff", "--name-only", "--diff-filter=U"), integrationDir) }
                        .getOrNull()
                        ?.takeIf { it.exitCode == 0 }
                        ?.output
                        .orEmpty()
                val conflicts = parseConflictPaths(merge.output, unmerged)
                runCatching { commandRunner.run(listOf("git", "merge", "--abort"), integrationDir) }
                return SwarmMergeResult(
                    success = false,
                    mergedBranches = merged.toList(),
                    conflictFiles = conflicts,
                    errorOutput = maskSecret(merge.output).take(2_000),
                )
            }
            merged += b
        }
        return SwarmMergeResult(success = true, mergedBranches = merged.toList())
    }

    /**
     * Alt worktree'yi ve yerel alt dalı kaldırır. Mirror kilidi altında çalışır;
     * alt dal remote'a hiç push edilmediği için silme yalnızca yereldir.
     */
    fun cleanupSubWorktree(
        repo: String,
        worktreeDir: File,
        branchName: String,
    ) {
        val mirrorParent = worktreeDir.parentFile ?: root.parentFile ?: root
        val mirror = resolveRootMirror(mirrorParent, repo)
        withMirrorLock(mirror) {
            runCatching {
                commandRunner.run(
                    listOf("git", "-C", mirror.absolutePath, "worktree", "remove", "--force", worktreeDir.absolutePath),
                    mirror,
                )
            }
            if (worktreeDir.exists()) {
                runCatching { worktreeDir.deleteRecursively() }
            }
            runCatching { commandRunner.run(listOf("git", "-C", mirror.absolutePath, "worktree", "prune"), mirror) }
            if (branchName.isNotBlank() && isSafeBranch(branchName)) {
                runCatching {
                    commandRunner.run(listOf("git", "-C", mirror.absolutePath, "update-ref", "-d", "refs/heads/$branchName"), mirror)
                }
            }
        }
    }

    /** Removes a completed job worktree via its mirror while keeping the mirror cache intact. */
    fun cleanupJobWorktree(repo: String) {
        val parent = root.parentFile ?: return
        val mirror = resolveExistingJobMirror(parent, repo) ?: return
        withMirrorLock(mirror) {
            runCatching {
                commandRunner.run(listOf("git", "-C", mirror.absolutePath, "worktree", "remove", "--force", root.absolutePath), mirror)
                commandRunner.run(listOf("git", "-C", mirror.absolutePath, "worktree", "prune"), mirror)
            }
        }
        if (root.exists()) {
            runCatching { root.deleteRecursively() }
        }
    }

    /** Prunes orphaned `job-*` worktrees older than [maxAgeMs] while retaining recent failed/active worktrees. */
    fun pruneOrphanedWorktrees(
        workspacesRoot: File,
        repo: String = "",
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = ORPHAN_WORKTREE_MAX_AGE_MS,
        excludeDir: File? = null,
    ): Int {
        if (!workspacesRoot.isDirectory) return 0
        val excludeCanon = excludeDir?.let { excl -> runCatching { excl.canonicalFile }.getOrElse { excl.absoluteFile } }
        val mirrors =
            buildList {
                resolveExistingJobMirror(workspacesRoot, repo)?.let(::add)
                workspacesRoot.listFiles { f -> f.isDirectory && f.name.endsWith("-mirror.git") }?.forEach { add(it) }
            }.distinctBy { it.absolutePath }
        val entries = workspacesRoot.listFiles() ?: return 0
        var pruned = 0
        for (dir in entries) {
            if (!dir.isDirectory || !dir.name.startsWith("job-")) continue
            val dirCanon = runCatching { dir.canonicalFile }.getOrElse { dir.absoluteFile }
            if (excludeCanon != null && dirCanon == excludeCanon) continue
            val ageMs = nowMs - dir.lastModified()
            if (ageMs < maxAgeMs) continue
            for (mirror in mirrors) {
                withMirrorLock(mirror) {
                    runCatching {
                        commandRunner.run(
                            listOf("git", "-C", mirror.absolutePath, "worktree", "remove", "--force", dir.absolutePath),
                            mirror,
                        )
                        commandRunner.run(listOf("git", "-C", mirror.absolutePath, "worktree", "prune"), mirror)
                    }
                }
            }
            if (dir.exists()) {
                runCatching { dir.deleteRecursively() }
            }
            pruned++
        }
        return pruned
    }

    // ---------------------------------------------------------------- araçlar

    fun rgSearch(
        query: String,
        subPath: String = ".",
    ): String {
        require(query.isNotBlank()) { "Boş arama sorgusu" }
        val base = resolve(subPath)
        if (!base.exists()) return "Dizin bulunamadı: $subPath"
        if (RIPGREP_AVAILABLE) rgSearchRipgrep(query, base)?.let { return it }
        return rgSearchKotlin(query, base)
    }

    /**
     * E6: real `rg` (ripgrep) when it is on PATH. Honors `.gitignore`, skips `.git`, caps at
     * [MAX_RG_SEARCH_HITS]. Returns null (caller falls back) on invalid regex, timeout or any launch failure.
     */
    internal fun rgSearchRipgrep(
        query: String,
        base: File,
    ): String? {
        val target = base.canonicalFile.relativeTo(root.canonicalFile).path
        val args =
            mutableListOf(
                "rg", "--line-number", "--no-heading", "--with-filename", "--color", "never",
                "--max-filesize", "512K", "--hidden", "--glob", "!.git", "--max-columns", "400",
                "--regexp", withoutJavaQuotes(query), "--",
            )
        // An explicit path matters: with none, rg reads stdin, which this process never closes.
        args += target.ifEmpty { "." }
        val proc =
            try {
                ProcessBuilder(args).directory(root).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            } catch (_: Exception) {
                return null
            }
        runCatching { proc.outputStream.close() }
        val hits = ArrayList<String>()
        var truncated = false
        proc.inputStream.bufferedReader().use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (hits.size >= MAX_RG_SEARCH_HITS) {
                    truncated = true
                    break
                }
                // rg prints `path:line:text`; text may hold colons, so split on the first two only.
                val parts = line.split(':', limit = 3)
                if (parts.size < 3) continue
                hits += "${parts[0].removePrefix("./")}:${parts[1]}: ${parts[2].trim().take(240)}"
            }
        }
        if (truncated) proc.destroyForcibly()
        val finished = proc.waitFor(RG_TIMEOUT_SEC, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            return null
        }
        if (!truncated && proc.exitValue() == 2 && hits.isEmpty()) return null
        if (!truncated && proc.exitValue() == 1 && hits.isEmpty()) return "Eşleşme bulunamadı: $query"
        val result = hits.joinToString("\n")
        return if (truncated) "$result\n$RG_SEARCH_TRUNCATED_MARKER" else result
    }

    /**
     * `Regex.escape` writes `\Q...\E`, which ripgrep refuses. Every search for callers then went to [rgSearchKotlin], and one
     * review of a middling change spent six minutes on that before the Critic had read a line.
     */
    private fun withoutJavaQuotes(query: String): String =
        JAVA_QUOTE.replace(query) { quoted -> quoted.groupValues[1].replace(RUST_META) { "\\${it.value}" } }

    private fun rgSearchKotlin(
        query: String,
        base: File,
    ): String {
        val regex = runCatching { Regex(query) }.getOrElse { Regex(Regex.escape(query)) }
        val hits = ArrayList<String>()
        var truncated = false
        val files =
            if (base.isFile) {
                listOf(base)
            } else {
                // Like list_files, build outputs and dependency folders are pruned. The searched folder itself is kept.
                base
                    .walkTopDown()
                    .onEnter { dir -> dir == base || !isSkippedDir(dir) }
                    .filter { it.isFile && !it.path.contains("${File.separator}.git${File.separator}") && it.length() <= 512_000 }
                    .toList()
            }
        for (f in files.sortedBy { it.path }) {
            val text =
                try {
                    // Binary files have no searchable lines, and their NUL-heavy bytes would only add noise hits.
                    if (isBinaryFile(f)) continue
                    f.readText()
                } catch (_: IOException) {
                    // One unreadable file (a dangling link, no permission) must not fail the whole search.
                    continue
                }
            for ((idx, line) in text.lineSequence().withIndex()) {
                if (!regex.containsMatchIn(line)) continue
                if (hits.size >= MAX_RG_SEARCH_HITS) {
                    truncated = true
                    break
                }
                hits += "${relative(f)}:${idx + 1}: ${line.trim().take(240)}"
            }
            if (truncated) break
        }
        val result = if (hits.isEmpty()) "Eşleşme bulunamadı: $query" else hits.joinToString("\n")
        return if (truncated) "$result\n$RG_SEARCH_TRUNCATED_MARKER" else result
    }

    fun readFile(
        path: String,
        startLine: Int? = null,
        endLine: Int? = null,
    ): String {
        val f = resolve(path)
        if (!f.isFile) throw IOException("Dosya bulunamadı: $path")
        // A binary file has no lines to show; returning the placeholder keeps the model from reading NUL-filled garbage.
        if (isBinaryFile(f)) return "Binary dosya metin olarak gösterilmez: $path (${f.length()} bayt)"
        val lines = f.readText().split('\n')
        val from = ((startLine ?: 1) - 1).coerceIn(0, (lines.size - 1).coerceAtLeast(0))
        val to = ((endLine ?: lines.size) - 1).coerceIn(from, (lines.size - 1).coerceAtLeast(0))
        if (from == 0 && to == lines.lastIndex) fullyKnownPaths += relative(f)
        val output = lines.subList(from, to + 1).mapIndexed { i, l -> "${from + i + 1}: $l" }.joinToString("\n")
        return if (to == lines.lastIndex) "$output\n[EOF - line ${to + 1} of ${lines.size}]" else output
    }

    /** Full current touched-file contents; deleted files fall back to their main/base version. */
    fun adversarialFileContents(
        path: String,
        baseBranch: String,
    ): String {
        require(isSafeBranch(baseBranch)) { "Adversarial review base branch is invalid." }
        val file = resolve(path)
        if (file.exists()) {
            if (!file.isFile) throw AdversarialDiffUnavailableException("Required Critic context file is not readable: $path")
            return try {
                readFile(path)
            } catch (t: Throwable) {
                throw AdversarialDiffUnavailableException("Required Critic context file could not be read: $path")
            }
        }
        val resolvedBase = resolveDiffBaseRef(baseBranch)
        if (resolvedBase == EMPTY_TREE_HASH) return ""
        val result = commandRunner.run(listOf("git", "show", "$resolvedBase:$path"), root)
        if (result.exitCode != 0) {
            val stagedEdit = staged.edit(normalizeChangedPath(path))
            if (stagedEdit != null && stagedEdit.after == null) return ""
            // Neither on disk nor in the base: a file the job created and then removed again (seen in a field run, a
            // test file rewritten via rm + write). There is nothing left to review, which is not a collection failure.
            if (!file.exists() && !existsInBase(resolvedBase, path)) return ""
            throw AdversarialDiffUnavailableException(
                "Required Critic context collection failed: base file $path (exit=${result.exitCode})",
            )
        }
        return if (result.output.isEmpty()) {
            ""
        } else {
            result.output
                .lineSequence()
                .mapIndexed { index, line -> "${index + 1}: $line" }
                .joinToString("\n")
        }
    }

    private fun existsInBase(
        baseBranch: String,
        path: String,
    ): Boolean = commandRunner.run(listOf("git", "cat-file", "-e", "$baseBranch:$path"), root).exitCode == 0

    /** Recoverable write guard rejection (shrink / symbol deletion); the dispatcher turns it into a tool result. */
    class WriteGuardRejectedException(
        message: String,
    ) : IOException(message)

    fun writeFile(
        path: String,
        content: String,
        allowDestructiveShrink: Boolean = false,
    ): String {
        val f = resolve(path)
        if (f.isDirectory) throw IOException("write_file: hedef bir dizin, dosya değil: $path")
        val before = if (f.isFile) f.readText() else null
        WriteFileShrinkGuard.rejectionReason(before, content, allowDestructiveShrink)?.let { throw WriteGuardRejectedException(it) }
        SymbolDeletionGuard.rejectionReason(path, before, content, allowDestructiveShrink)?.let { throw WriteGuardRejectedException(it) }
        val key = relative(f)
        if (before != null && key !in fullyKnownPaths) {
            throw WriteGuardRejectedException(
                "write_file rejected: $path was not read in full in this job, so its other lines would be lost. " +
                    "Read the whole file (read_file without start_line/end_line) first, or change it with patch_file.",
            )
        }
        f.parentFile?.mkdirs()
        f.writeText(content)
        fullyKnownPaths += key
        staged.stage(path.trim().removePrefix("./"), before, content)
        return "write_file OK: $path (${content.length} bayt)"
    }

    /** Exact search/replace: [oldBlock] dosyada tam olarak 1 kez bulunmalıdır. */
    fun patchFile(
        path: String,
        oldBlock: String,
        newBlock: String,
    ): String {
        require(oldBlock.isNotEmpty()) { "old_block boş olamaz" }
        val f = resolve(path)
        if (!f.isFile) throw IOException("Dosya bulunamadı: $path")
        // Reading and writing back a binary or non-UTF-8 file would silently rewrite its bytes.
        if (isBinaryOrNonUtf8(f)) throw IOException("patch_file: dosya ikili veya UTF-8 olmayan; metin olarak düzenlenmez ($path)")
        val before = f.readText()
        val after =
            when (val m = TolerantBlockMatcher.replaceOnce(before, oldBlock, newBlock)) {
                is TolerantBlockMatcher.Result.NotFound ->
                    throw IOException("patch_file: old_block bulunamadı ($path)" + nearbyContext(before, oldBlock))
                is TolerantBlockMatcher.Result.Ambiguous ->
                    throw IOException("patch_file: old_block ${m.count} kez geçiyor; benzersiz bağlam ekle ($path)")
                is TolerantBlockMatcher.Result.Applied -> m
            }
        f.writeText(after.text)
        staged.stage(path.trim().removePrefix("./"), before, after.text)
        return "patch_file OK: $path" + matchNote(after.strategy)
    }

    /**
     * E8: when a hunk does not match, shows the file lines around the closest anchor (the longest non-blank
     * line of [oldBlock] found verbatim after trimming), so the next `patch_file` call can be built from the real text.
     */
    internal fun nearbyContext(
        content: String,
        oldBlock: String,
        radius: Int = 3,
        maxChars: Int = 1_500,
    ): String {
        val fileLines = content.split('\n')
        val anchor =
            oldBlock.lines().map { it.trim() }.filter { it.length >= 3 }.maxByOrNull { it.length } ?: return ""
        val idx = fileLines.indexOfFirst { it.contains(anchor) }
        if (idx < 0) return ""
        val from = (idx - radius).coerceAtLeast(0)
        val to = (idx + oldBlock.lines().size + radius).coerceAtMost(fileLines.lastIndex)
        val shown = (from..to).joinToString("\n") { "${it + 1}: ${fileLines[it]}" }.take(maxChars)
        return "\nDosyadaki en yakın bağlam (satır ${from + 1}-${to + 1}):\n$shown"
    }

    fun deleteFile(path: String): String {
        val f = resolve(path)
        if (!f.exists()) throw IOException("Dosya bulunamadı: $path")
        require(f.isFile) { "Dizin silme desteklenmez: $path" }
        val before = f.readText()
        if (!f.delete()) throw IOException("Dosya silinemedi: $path")
        staged.stage(path.trim().removePrefix("./"), before, null)
        return "delete_file OK: $path"
    }

    /** False for repositories without a Gradle wrapper (Godot, web, Python …): there is nothing to run `./gradlew` on. */
    fun hasGradleWrapper(): Boolean =
        gradleRunner != null || BuildRootDetector.gradleRoot(root) != null || gradleExecutable != null

    /**
     * A `gradle` binary the runner provisioned for a repository with a Gradle build but no `gradlew` script
     * ([GradleDistribution]). When set, Gradle commands run with it instead of `./gradlew`.
     */
    @Volatile
    var gradleExecutable: String? = null

    /** E10: the background compile started with the worktree; a real Gradle run waits for it first. */
    @Volatile
    internal var gradlePrewarm: GradlePrewarm? = null

    /**
     * E10: starts the best-effort prewarm compile of [tasks]. Skipped when the repo has no `gradlew`. Never throws.
     * Returns true when a prewarm was started.
     */
    fun startGradlePrewarm(tasks: String = PREWARM_GRADLE_TASKS): Boolean =
        runCatching {
            if (tasks.isBlank()) return@runCatching false
            val buildRoot = BuildRootDetector.gradleRoot(root) ?: return@runCatching false
            if (!File(buildRoot, "gradlew").isFile) return@runCatching false
            val cmd = buildGradleCommand(tasks, GradleCacheConfig.buildArgs(enableConfigurationCache = null))
            gradlePrewarm = GradlePrewarm(cmd, buildRoot)
            true
        }.getOrDefault(false)

    /** E10: kills the prewarm if it is still running (the job ended or was cancelled). */
    fun cancelGradlePrewarm() {
        gradlePrewarm?.cancel()
    }

    fun runGradle(
        task: String,
        extraArgs: List<String> = emptyList(),
        tests: String? = null,
        enableConfigurationCache: Boolean? = null,
    ): GradleResult {
        // E10: never two Gradle builds in one worktree: the prewarm compile finishes (or is killed) first.
        gradlePrewarm?.awaitFinished()
        val (effTask, effTests) = GradleTestTaskPolicy.sanitize(task, tests)
        val existingTokens =
            (effTask.trim().split(Regex("\\s+")) + extraArgs.flatMap { it.trim().split(Regex("\\s+")) })
                .filter { it.isNotBlank() }
                .toSet()
        val cacheArgs =
            GradleCacheConfig.buildArgs(enableConfigurationCache = enableConfigurationCache).filterNot { arg ->
                arg in existingTokens ||
                    (arg == "--parallel" && "--no-parallel" in existingTokens) ||
                    (arg == "--build-cache" && "--no-build-cache" in existingTokens) ||
                    (arg == "--configuration-cache" && "--no-configuration-cache" in existingTokens)
            }
        val allExtraArgs = extraArgs + cacheArgs
        val buildRoot = BuildRootDetector.gradleRoot(root) ?: root
        // A rejected argument is a result the model can fix, never a crash that ends the job.
        val built =
            try {
                buildGradleCommand(effTask, allExtraArgs, effTests)
            } catch (e: IllegalArgumentException) {
                return GradleResult(2, "Gradle not run: ${e.message}. Use a task like :core:test and a --tests filter of class or method names (letters, digits, . _ - * $).")
            }
        val cmd = built.let { c ->
            val exe = gradleExecutable
            if (exe != null && buildRoot == root && !File(root, "gradlew").isFile) listOf(exe) + c.drop(1) else c
        }
        gradleRunner?.let {
            val effectiveTask =
                if (effTests.isNullOrBlank()) {
                    effTask
                } else {
                    "$effTask --tests ${effTests.trim()}"
                }
            return it(effectiveTask)
        }
        val startedMs = System.currentTimeMillis() - 2_000L
        val result = commandRunner.run(cmd, buildRoot)
        if (result.exitCode == 0) return GradleResult(result.exitCode, result.output)
        // E2: Gradle's console rarely names the failing test; the JUnit XML reports do.
        val failures = runCatching { com.suarez.coder.vps.verify.JUnitFailureReader.read(root, startedMs) }.getOrDefault(emptyList())
        if (failures.isEmpty()) return GradleResult(result.exitCode, result.output)
        val summary =
            failures.joinToString("\n", prefix = "JUnit failing tests:\n") { f ->
                "- ${f.testClass}.${f.test}: ${f.message.lineSequence().firstOrNull().orEmpty().take(300)}"
            }
        return GradleResult(result.exitCode, result.output + "\n" + summary)
    }

    /** Evolution replay: moves the prepared worktree to an exact commit (detached), so a scenario starts where it did. */
    fun checkoutDetached(sha: String): CommandResult {
        require(Regex("^[0-9a-fA-F]{7,40}$").matches(sha)) { "Geçersiz commit: $sha" }
        return commandRunner.run(listOf("git", "checkout", "--detach", "--force", sha), root)
    }

    /**
     * Evaluation runs: turns the checked-out worktree into a standalone one-commit repository, so the agent cannot
     * read later commits (the answer) with `git log --all` or `git show`. The mirror's worktree entry becomes
     * prunable; [cleanupJobWorktree] removes it as usual.
     */
    fun isolateHistoryForEval(): CommandResult {
        val dotGit = File(root, ".git")
        if (dotGit.isDirectory) dotGit.deleteRecursively() else dotGit.delete()
        val steps =
            listOf(
                listOf("git", "init", "-q"),
                listOf("git", "add", "-A"),
                listOf(
                    "git", "-c", "user.name=tessera-eval", "-c", "user.email=eval@localhost", "-c", "commit.gpgsign=false",
                    "commit", "-q", "--no-verify", "-m", "eval base",
                ),
            )
        for (cmd in steps) {
            val r = commandRunner.run(cmd, root)
            if (r.exitCode != 0) return r
        }
        return CommandResult(0, "isolated")
    }

    /**
     * `bash -lc` strictly inside the job worktree. Catastrophic host-escape commands are rejected
     * before the process starts. Stdout/stderr is secret-redacted and capped (head + tail).
     */
    fun runShell(
        command: String,
        timeoutSec: Int? = null,
    ): CommandResult {
        val original = command.trim()
        require(original.isNotBlank()) { "Boş komut" }
        // E1: a `cd /testbed` (or `/testbed/...`) prefix from a foreign prompt is meaningless in this worktree.
        val stripped = stripForeignTestbedPrefix(original, root.canonicalFile.path)
        val cmd = stripped.ifBlank { original }
        // E10: a `./gradlew` typed into run_shell must not overlap the prewarm compile either.
        if (cmd.contains("gradlew")) gradlePrewarm?.awaitFinished()
        prepareFor(cmd)
        val timeout = (timeoutSec ?: effectiveShellTimeoutSec(cmd)).coerceIn(1, MAX_SHELL_TIMEOUT_SEC)
        lastShellChangedWorkspace = false
        val cwdNote = if (cmd != original) "note: leading /testbed path removed; actual repo cwd is ${root.canonicalFile.path}\n" else ""
        val checkedOutBranches =
            if (GIT_FETCH_REFSPEC_HINT_REGEX.containsMatchIn(cmd)) {
                currentCheckedOutBranches()
            } else {
                emptySet()
            }
        shellBlockReason(cmd, checkedOutBranches, speaksOfPackages(userWords))?.let { reason ->
            return CommandResult(126, "exit=126 duration_ms=0\nENGELLENDİ: $reason")
        }
        pathBlockReason(cmd)?.let { reason ->
            return CommandResult(126, "exit=126 duration_ms=0\nENGELLENDİ: $reason")
        }
        val started = System.nanoTime()
        // Swarm sub-worktrees get no set-up step: an engine already installed for this repository is found here.
        if (shellEnvironment.isEmpty() && cmd.contains("godot", ignoreCase = true)) {
            GodotToolchain.installedShellEnvironment(root, envProvider)?.let { shellEnvironment = it }
        }
        // Temp files go to the worktree, because `/tmp` is outside it and the path guard rejects it. Added last, so no
        // extra environment entry can point the temp variables elsewhere.
        val fingerprintBefore = workspaceFingerprint()
        val raw = shellRunner.run(cmd, root, timeout, commandEnvironment())
        lastShellChangedWorkspace = fingerprintBefore != workspaceFingerprint()
        val elapsedMs = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L)
        val redacted = redactShellOutput(raw.output, configuredSecrets())
        val compressed =
            RtkOutputCompressor.compress(
                raw = redacted,
                command = cmd,
                exitCode = raw.exitCode,
                config = RtkOutputCompressor.Config(onEmpty = ""),
            )
        rtkShellBytesSaved.addAndGet(compressed.bytesSaved.toLong())
        rtkShellTokensSaved.addAndGet(compressed.estimatedTokensSaved.toLong())
        rtkShellCalls.incrementAndGet()
        val capped = capCombinedOutput(compressed.output)
        val hint = if (raw.exitCode == 126) shellExit126Hint(root.canonicalFile.path) else ""
        return CommandResult(raw.exitCode, "exit=${raw.exitCode} duration_ms=$elapsedMs\n$cwdNote$hint$capped${networkNote(raw.output)}")
    }

    /**
     * Runs a shell command inside the worktree without RTK output compression so compiler/test
     * failure lines stay intact for the minimal coding harness. Secrets are still redacted.
     */
    internal fun runRawShell(
        command: String,
        timeoutSec: Int = 300,
        /** Gets the output as it comes, before anything in it is hidden. */
        onOutput: ((String) -> Unit)? = null,
    ): CommandResult {
        val timeout = timeoutSec.coerceIn(5, 1_800)
        // Two Gradle builds at once would compile everything twice.
        if (GRADLE_CALL.containsMatchIn(command)) gradlePrewarm?.awaitFinished()
        prepareFor(command)
        val raw = shellRunner.run(command, root, timeout, commandEnvironment(), onOutput)
        val redacted = redactShellOutput(raw.output, configuredSecrets())
        return CommandResult(raw.exitCode, redacted + networkNote(raw.output))
    }

    /** True when the last `run_shell` call changed the worktree (git status / file stat fingerprint differs). */
    var lastShellChangedWorkspace: Boolean = false
        private set

    /**
     * E5: cheap pre/post snapshot of the worktree. Combines `git status --porcelain -z` with size and mtime of every
     * listed path, so edits made through the shell are seen even when the file was already dirty. Failures yield
     * a stable value, so they never count as a change.
     */
    internal fun workspaceFingerprint(): String =
        runCatching {
            val status = commandRunner.run(listOf("git", "status", "--porcelain", "-z"), root)
            if (status.exitCode != 0) return@runCatching "git:${status.exitCode}"
            val sb = StringBuilder(status.output)
            for (entry in status.output.split('\u0000')) {
                if (entry.length < 4) continue
                val f = File(root, entry.substring(3).trim())
                sb.append('|').append(f.path).append(':').append(f.length()).append(':').append(f.lastModified())
            }
            sb.toString().hashCode().toString()
        }.getOrDefault("unavailable")

    /** Fast worktree listing. Skips `.git`, `build`, `.gradle`, and `node_modules`. */
    fun listFiles(
        path: String = ".",
        glob: String = "",
        maxResults: Int = DEFAULT_LIST_MAX,
    ): String {
        val listPath = normalizeListPath(path)
        val base = resolve(listPath)
        if (!base.exists()) return "Dizin bulunamadı: $listPath"
        val cap = maxResults.coerceIn(1, 2_000)
        val matcher = glob.trim().takeIf { it.isNotBlank() }?.let { globToRegex(it) }
        val hits = ArrayList<String>(cap)

        fun accept(file: File) {
            if (hits.size >= cap) return
            val rel = relative(file)
            if (matcher != null && !matcher.matches(rel) && !matcher.matches(file.name)) return
            hits += rel
        }
        if (base.isFile) {
            accept(base)
        } else {
            base
                .walkTopDown()
                .onEnter { dir -> dir == base || !isSkippedDir(dir) }
                .filter { it.isFile && !isInsideSkippedDir(it) }
                .takeWhile { hits.size < cap }
                .forEach { accept(it) }
        }
        val shown = hits.sorted().take(cap)
        return if (shown.isEmpty()) "Dosya yok: $listPath" else shown.joinToString("\n")
    }

    /** `""`, `"."`, `"./"` and `"./src/"` become the workspace root or a clean relative path such as `"src"`. */
    internal fun normalizeListPath(path: String): String {
        val trimmed = path.trim().replace('\\', '/')
        // Absolute paths are left as-is so resolve() keeps rejecting them.
        if (trimmed.startsWith("/")) return trimmed
        var clean = trimmed.trimEnd('/')
        while (clean.startsWith("./")) clean = clean.removePrefix("./")
        return if (clean.isBlank() || clean == ".") "." else clean
    }

    /**
     * Applies every hunk to a single file in memory. If any [oldBlock] is missing or ambiguous,
     * the file is left untouched and the mismatch context is returned.
     */
    fun applyPatch(
        path: String,
        patches: List<PatchHunk>,
    ): String {
        require(patches.isNotEmpty()) { "patches boş olamaz" }
        val f = resolve(path)
        if (!f.isFile) return "apply_patch ROLLBACK: dosya bulunamadı ($path)"
        if (isBinaryOrNonUtf8(f)) return "apply_patch ROLLBACK: dosya ikili veya UTF-8 olmayan; dosya değişmedi ($path)"
        val original = f.readText()
        var current = original
        val tolerated = mutableListOf<String>()
        for ((index, hunk) in patches.withIndex()) {
            if (hunk.oldBlock.isEmpty()) {
                return "apply_patch ROLLBACK hunk#$index: old_block boş; dosya değişmedi ($path)"
            }
            when (val m = TolerantBlockMatcher.replaceOnce(current, hunk.oldBlock, hunk.newBlock)) {
                is TolerantBlockMatcher.Result.NotFound -> return mismatchContext(current, hunk.oldBlock, index, path, 0)
                is TolerantBlockMatcher.Result.Ambiguous -> return mismatchContext(current, hunk.oldBlock, index, path, m.count)
                is TolerantBlockMatcher.Result.Applied -> {
                    current = m.text
                    if (m.strategy != TolerantBlockMatcher.Strategy.EXACT) tolerated += "hunk#$index ${m.strategy.label}"
                }
            }
        }
        if (current != original) {
            f.writeText(current)
            staged.stage(path.trim().removePrefix("./"), original, current)
        }
        val note = if (tolerated.isEmpty()) "" else "; toleranslı eşleşme: ${tolerated.joinToString(", ")}"
        return "apply_patch OK: $path (${patches.size} hunk$note)"
    }

    /** `status` | `diff` | `log` | `show_stat` inside the worktree, for self-review before a Draft PR. */
    fun gitInspect(
        action: String,
        target: String = "",
    ): String {
        val act = action.trim().lowercase()
        val cleanTarget = target.trim().replace('\\', '/')
        if (cleanTarget.startsWith("/") || cleanTarget.split('/').any { it == ".." }) {
            return "exit=126\nENGELLENDİ: git_inspect hedefi worktree dışına çıkamaz"
        }
        val args =
            when (act) {
                "status" -> {
                    listOf("git", "status", "--porcelain=v1", "-b")
                }

                "diff" -> {
                    if (cleanTarget.isBlank()) listOf("git", "diff", "--") else listOf("git", "diff", "--", cleanTarget)
                }

                "log" -> {
                    buildList {
                        addAll(listOf("git", "log", "--oneline", "-n", "30"))
                        if (cleanTarget.isNotBlank()) {
                            add("--")
                            add(cleanTarget)
                        }
                    }
                }

                "show_stat" -> {
                    if (cleanTarget.isBlank()) {
                        listOf("git", "diff", "--stat")
                    } else {
                        listOf("git", "diff", "--stat", "--", cleanTarget)
                    }
                }

                else -> {
                    return "exit=2\nBilinmeyen git_inspect eylemi: $action (status|diff|log|show_stat)"
                }
            }
        val started = System.nanoTime()
        val raw = commandRunner.run(args, root)
        val elapsedMs = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L)
        val body = capCombinedOutput(redactShellOutput(raw.output, configuredSecrets()))
        return "exit=${raw.exitCode} duration_ms=$elapsedMs action=$act\n$body"
    }

    /** True when [verifyWebUi] has something to open pages with. */
    val hasBrowser: Boolean get() = toolLookup("playwright")

    /**
     * Headless Chromium (Playwright) ile worktree içindeki bir HTML dosyasını veya
     * `http://127.0.0.1` / `http://localhost` adresini açar.
     * Konsol hataları, yakalanmamış sayfa hataları, HTTP >= 400 ve yatay viewport taşması toplanır.
     * [captureOcr] true ise ekran görüntüsünde `tesseract` çalışır.
     * Playwright/Chromium yoksa istisna fırlatılmaz; [PLAYWRIGHT_ABSENT_MESSAGE] döner.
     */
    fun verifyWebUi(
        target: String,
        waitMs: Int = 1_500,
        captureOcr: Boolean = false,
        toolLookup: (String) -> Boolean = this.toolLookup,
        width: Int = 1_280,
        /** Gets the picture of the page, a PNG. */
        onShot: ((ByteArray) -> Unit)? = null,
    ): String {
        val normalized = normalizedVerifyTarget(target, waitMs)
        if (!toolLookup("playwright")) return PLAYWRIGHT_ABSENT_MESSAGE
        val tmp = Files.createTempDirectory("tessera-verify-").toFile()
        try {
            val script = File(tmp, "verify_web_ui.py")
            script.writeText(PLAYWRIGHT_SNIPPET)
            val shot = File(tmp, "shot.png")
            val result =
                try {
                    commandRunner.run(
                        listOf(
                            "python3",
                            script.absolutePath,
                            normalized,
                            waitMs.toString(),
                            if (captureOcr || onShot != null) shot.absolutePath else "",
                            width.toString(),
                        ),
                        root,
                    )
                } catch (t: Throwable) {
                    val msg = t.message.orEmpty()
                    if (isMissingExecutable(msg)) return PLAYWRIGHT_ABSENT_MESSAGE
                    return "verify_web_ui UNAVAILABLE: Playwright/Chromium çalışmadı. " +
                        redactShellOutput(msg, configuredSecrets()).take(300)
                }
            val output = result.output
            if (
                result.exitCode == 127 ||
                output.contains("PLAYWRIGHT_ABSENT") ||
                output.contains("ModuleNotFoundError") ||
                output.contains("Executable doesn't exist")
            ) {
                return PLAYWRIGHT_ABSENT_MESSAGE
            }
            if (result.exitCode != 0) {
                return "verify_web_ui UNAVAILABLE: Playwright/Chromium çalışmadı (exit=${result.exitCode}). " +
                    redactShellOutput(output, configuredSecrets()).take(400)
            }
            val report =
                extractJsonObject(output)
                    ?: return "verify_web_ui UNAVAILABLE: Playwright çıktısı okunamadı."
            if (onShot != null && shot.isFile) onShot(shot.readBytes())
            val ocr = captureOcrText(captureOcr, shot, toolLookup)
            return formatVerifyReport(target.trim(), waitMs, captureOcr, report, ocr)
        } finally {
            tmp.deleteRecursively()
        }
    }

    /**
     * Push öncesi güvenlik kapısı.
     * `gitleaks` PATH'teyse staged/branch diff ve değişen dosyalar taranır; gerçek sır push'u engeller.
     * `.github/workflows/` değiştiyse ve `actionlint` PATH'teyse workflow sözdizimi denetlenir.
     * Araç yoksa push engellenmez; checklist `skipped (not on PATH)` der.
     */
    fun runSecurityLintGate(
        gradleSummary: String = "",
        toolLookup: (String) -> Boolean = this.toolLookup,
        baselineBranch: String? = null,
        autoFormatKtlint: Boolean = true,
        allowKtlintWarnOnly: Boolean = false,
    ): SecurityLintGateResult {
        // Style the repo's own CI never checks must not hold a delivery back: in a field run the worker spent ~25 steps
        // reformatting and reverting files for ktlint while the repo had no ktlint at all. Report it, do not block.
        @Suppress("NAME_SHADOWING")
        val allowKtlintWarnOnly = allowKtlintWarnOnly || !repoEnforcesKtlint()
        val (committedPaths, committedDiff) = committedChangesAgainst(baselineBranch)
        val paths =
            (changedPaths() + committedPaths)
                .filter { isSafeChangedPath(it) && !isExcludedToolOrCachePath(it) }
                .distinct()
                .sorted()
        val workflows = paths.filter { isWorkflowPath(it) }
        val kotlinFiles =
            paths.filter {
                (it.endsWith(".kt", ignoreCase = true) || it.endsWith(".kts", ignoreCase = true)) &&
                    isSafeChangedPath(it) && !isExcludedToolOrCachePath(it)
            }

        data class KtlintOutcome(
            val status: String,
            val detail: String = "",
            val autoFormatted: Boolean = false,
            val warnCandidate: Boolean = false,
            val failCandidate: Boolean = false,
            val exitCode: Int = 0,
        )

        fun runGitleaks(): Pair<String, String?> {
            if (!toolLookup("gitleaks")) return "skipped (not on PATH)" to null
            val scan = scanWithGitleaks(paths, committedDiff)
            return when (scan.kind) {
                ScanKind.PASS -> {
                    "pass" to null
                }

                ScanKind.SKIPPED -> {
                    "skipped (not on PATH)" to null
                }

                ScanKind.INCONCLUSIVE -> {
                    "fail (inconclusive, exit=${scan.exitCode})" to
                        "Gitleaks inconclusive; scanner output could not be verified (exit=${scan.exitCode})."
                }

                ScanKind.BLOCKED -> {
                    "fail" to scan.detail
                }
            }
        }

        fun runActionlint(): Pair<String, String?> {
            if (workflows.isEmpty()) return "skipped (no workflow changes)" to null
            if (!toolLookup("actionlint")) return "skipped (not on PATH)" to null
            val lint = tryCommand(listOf("actionlint") + workflows.map(::toolPathArgument))
            if (lint == null || lint.exitCode == 127) return "skipped (not on PATH)" to null
            if (lint.exitCode != 0) {
                val safe = redactShellOutput(lint.output, configuredSecrets()).take(2_000)
                return "fail (exit=${lint.exitCode})" to "Actionlint BLOCKED exit=${lint.exitCode}\n$safe"
            }
            return "pass" to null
        }

        fun runKtlint(): KtlintOutcome {
            if (kotlinFiles.isEmpty()) return KtlintOutcome("skipped (no Kotlin changes)")
            if (!toolLookup("ktlint")) return KtlintOutcome("skipped (not on PATH)")
            val ktArgs = kotlinFiles.take(200).map(::toolPathArgument)
            val lint = tryCommand(listOf("ktlint") + ktArgs)
            if (lint == null || lint.exitCode == 127) return KtlintOutcome("skipped (not on PATH)")
            if (lint.exitCode == 0) return KtlintOutcome("pass")
            // Yalnızca işin eklediği satırlardaki ihlaller sayılır; önceden var olan dosyalar
            // baştan sona yeniden biçimlendirilmez (diff şişmesin, eleştirmen sınırı aşılmasın).
            val scope = ktlintChangeScope(kotlinFiles.take(200), baselineBranch)
            val relevant = ktlintRelevantViolations(lint.output, scope)
            if (relevant != null && relevant.isEmpty()) {
                return KtlintOutcome("pass (yalnızca değişmeyen satırlarda eski stil ihlalleri)")
            }
            val formatTargets =
                kotlinFiles.take(200).filter { f -> scope[f] == null }
            if (autoFormatKtlint && formatTargets.isNotEmpty()) {
                tryCommand(listOf("ktlint", "--format") + formatTargets.map(::toolPathArgument))
                val recheck = tryCommand(listOf("ktlint") + ktArgs)
                refreshStagedAfterFormat(formatTargets)
                if (recheck != null && recheck.exitCode == 0) {
                    return KtlintOutcome("pass (auto-formatted)", autoFormatted = true)
                }
                if (recheck != null && ktlintRelevantViolations(recheck.output, scope)?.isEmpty() == true) {
                    return KtlintOutcome("pass (auto-formatted)", autoFormatted = true)
                }
                val finalLint = recheck ?: lint
                val shown = ktlintRelevantViolations(finalLint.output, scope)?.joinToString("\n") ?: finalLint.output
                val safe = redactShellOutput(shown, configuredSecrets()).take(2_000)
                return if (allowKtlintWarnOnly) {
                    KtlintOutcome("warn (exit=${finalLint.exitCode})", safe, warnCandidate = true, exitCode = finalLint.exitCode)
                } else {
                    KtlintOutcome("fail (exit=${finalLint.exitCode})", safe, failCandidate = true, exitCode = finalLint.exitCode)
                }
            }
            val safe = redactShellOutput(relevant?.joinToString("\n") ?: lint.output, configuredSecrets()).take(2_000)
            return if (allowKtlintWarnOnly) {
                KtlintOutcome("warn (exit=${lint.exitCode})", safe, warnCandidate = true, exitCode = lint.exitCode)
            } else {
                KtlintOutcome("fail (exit=${lint.exitCode})", safe, failCandidate = true, exitCode = lint.exitCode)
            }
        }

        // Gitleaks and ktlint run concurrently (structured concurrency); actionlint
        // runs on this thread while both IO jobs are in flight. Merge below
        // preserves the original blocking priority and feedback order.
        val (gitleaksResult, actionlintResult, ktlintOutcome) =
            runBlocking {
                coroutineScope {
                    val gitleaksDeferred = async(Dispatchers.IO) { runGitleaks() }
                    val ktlintDeferred = async(Dispatchers.IO) { runKtlint() }
                    val actionlint = runActionlint()
                    Triple(gitleaksDeferred.await(), actionlint, ktlintDeferred.await())
                }
            }
        val (gitleaksStatus, gitleaksFeedback) = gitleaksResult
        val (actionlintStatus, actionlintFeedback) = actionlintResult

        val feedback = ArrayList<String>()
        var blocked = false
        if (gitleaksFeedback != null) {
            blocked = true
            feedback += gitleaksFeedback
        }
        if (actionlintFeedback != null) {
            blocked = true
            feedback += actionlintFeedback
        }
        var ktlintStatus = ktlintOutcome.status
        var ktlintWarnOnly = false
        if (ktlintOutcome.warnCandidate) {
            if (!blocked) {
                ktlintWarnOnly = true
            } else {
                blocked = true
                ktlintStatus = "fail (exit=${ktlintOutcome.exitCode})"
                feedback += "KtLint BLOCKED exit=${ktlintOutcome.exitCode}\n${ktlintOutcome.detail}"
            }
        } else if (ktlintOutcome.failCandidate) {
            blocked = true
            feedback += "KtLint BLOCKED exit=${ktlintOutcome.exitCode}\n${ktlintOutcome.detail}"
        }

        val findings =
            listOf(
                GateFinding(
                    "gitleaks",
                    findingStatus(gitleaksStatus),
                    if (gitleaksStatus.startsWith("fail")) redactShellOutput(gitleaksFeedback.orEmpty(), configuredSecrets()) else "",
                ),
                GateFinding(
                    "actionlint",
                    findingStatus(actionlintStatus),
                    if (actionlintStatus.startsWith("fail")) {
                        redactShellOutput(actionlintFeedback.orEmpty(), configuredSecrets())
                    } else {
                        ""
                    },
                ),
                GateFinding(
                    "ktlint",
                    findingStatus(ktlintStatus),
                    if (ktlintStatus.startsWith("fail") || ktlintStatus.startsWith("warn")) ktlintOutcome.detail else "",
                ),
            )

        val checklist =
            renderSecurityChecklist(
                gitleaks = gitleaksStatus,
                actionlint = actionlintStatus,
                gradle =
                    gradleSummary
                        .lineSequence()
                        .firstOrNull()
                        ?.trim()
                        .orEmpty(),
                ktlint = ktlintStatus,
            )
        val safeFeedback = redactShellOutput(feedback.joinToString("\n"), configuredSecrets()).take(4_000)
        return SecurityLintGateResult(
            blocked = blocked,
            feedback = if (blocked) safeFeedback else "",
            checklist = redactShellOutput(checklist, configuredSecrets()),
            findings = findings,
            ktlintAutoFormatted = ktlintOutcome.autoFormatted,
            ktlintWarnOnly = ktlintWarnOnly,
        )
    }

    private fun refreshStagedAfterFormat(paths: List<String>) {
        for (rel in paths) {
            val existing = staged.edit(rel) ?: continue
            if (existing.after == null) continue
            val file = runCatching { resolve(rel) }.getOrNull() ?: continue
            val nio = file.toPath()
            if (Files.isRegularFile(nio, LinkOption.NOFOLLOW_LINKS) && Files.isReadable(nio)) {
                runCatching { file.readText() }.getOrNull()?.let { updated ->
                    staged.stage(rel, existing.before, updated)
                }
            }
        }
    }

    /** `target` worktree içi `.html`/`.htm` veya loopback http URL'sine çözülür. Aksi halde fırlatır. */
    fun normalizedVerifyTarget(
        target: String,
        waitMs: Int = 1_500,
    ): String {
        require(waitMs in 0..MAX_VERIFY_WAIT_MS) {
            "verify_web_ui: wait_ms 0..$MAX_VERIFY_WAIT_MS olmalı"
        }
        val trimmed = target.trim()
        require(trimmed.isNotBlank()) { "verify_web_ui: target boş" }
        require(trimmed.length <= 2_048) { "verify_web_ui: target çok uzun" }
        require(!trimmed.any { it.isISOControl() || it.isWhitespace() || it == '\\' }) {
            "verify_web_ui: target geçersiz karakter içeriyor"
        }
        val lower = trimmed.lowercase()
        if (lower.contains("://") || trimmed.startsWith("//")) {
            return normalizeLoopbackUrl(trimmed)
        }
        require(!lower.startsWith("file:")) {
            "verify_web_ui: file URL yasak; worktree içi göreli yol kullan"
        }
        val file = resolve(trimmed)
        require(file.isFile) { "verify_web_ui: HTML dosyası bulunamadı: $trimmed" }
        val name = file.name.lowercase()
        require(name.endsWith(".html") || name.endsWith(".htm") || name.endsWith(".svg")) {
            "verify_web_ui: yalnızca .html/.htm/.svg dosyaları açılır"
        }
        return file.canonicalFile.toURI().toASCIIString()
    }

    internal fun runCommand(args: List<String>): CommandResult = commandRunner.run(args, root)

    /** Like [runCommand] with all of the output, for lists that a program reads and no model, such as every file of the repository. */
    internal fun runCommandInFull(args: List<String>): CommandResult =
        (if (commandRunner === DefaultCommandRunner) FullOutputCommandRunner else commandRunner).run(args, root, toolchains())

    internal fun runCommandAt(args: List<String>, directory: File): CommandResult = commandRunner.run(args, directory)

    /**
     * Resolves a usable git base ref for Critic diff and changed-path inspection.
     *
     * Checks [baseBranch] (and `origin/<baseBranch>` when unqualified) via `git rev-parse --verify`.
     * When the configured ref does not exist (e.g. `evalOnly` detached, shallow, or history-isolated worktrees),
     * gracefully falls back in order: `HEAD~1` -> initial root commit (`git rev-list --max-parents=0 HEAD`) ->
     * [EMPTY_TREE_HASH].
     */
    fun resolveDiffBaseRef(baseBranch: String): String {
        require(isSafeBranch(baseBranch)) { "Adversarial review base branch is invalid." }
        if (fetchedBase.isNotEmpty()) return fetchedBase
        val candidates =
            buildList {
                add(baseBranch)
                if (!baseBranch.startsWith("origin/")) add("origin/$baseBranch")
            }
        for (candidate in candidates) {
            if (gitRefResolves(candidate)) return candidate
        }
        if (gitRefResolves("HEAD~1")) return "HEAD~1"
        val rootCommit =
            runCatching {
                val res = commandRunner.run(listOf("git", "rev-list", "--max-parents=0", "HEAD"), root)
                if (res.exitCode == 0) {
                    res.output
                        .lineSequence()
                        .map { it.trim() }
                        .firstOrNull { it.isNotBlank() && Regex("^[0-9a-fA-F]{7,64}$").matches(it) }
                } else {
                    null
                }
            }.getOrNull()
        if (rootCommit != null) return rootCommit
        return EMPTY_TREE_HASH
    }

    private fun gitRefResolves(ref: String): Boolean =
        runCatching {
            commandRunner.run(listOf("git", "rev-parse", "--verify", "--quiet", "$ref^{commit}"), root).exitCode == 0
        }.getOrDefault(false)

    private fun baseDiffCommand(
        resolvedBase: String,
        extraArgs: List<String> = emptyList(),
    ): Pair<String, List<String>> =
        if (resolvedBase == EMPTY_TREE_HASH) {
            if (gitRefResolves("HEAD")) {
                "$resolvedBase HEAD" to (listOf("git", "diff") + extraArgs + listOf(resolvedBase, "HEAD", "--"))
            } else {
                resolvedBase to (listOf("git", "diff") + extraArgs + listOf(resolvedBase, "--"))
            }
        } else {
            "$resolvedBase...HEAD" to (listOf("git", "diff") + extraArgs + listOf("$resolvedBase...HEAD", "--"))
        }

    /** Read-only full diff package for the independent pre-PR reviewer. */
    fun adversarialDiff(baseBranch: String): String {
        val resolvedBase = resolveDiffBaseRef(baseBranch)
        val (baseRangeLabel, baseRangeArgs) = baseDiffCommand(resolvedBase)
        val commands =
            listOf(
                "git diff $baseRangeLabel" to baseRangeArgs,
                "git diff --cached" to listOf("git", "diff", "--cached", "--"),
                "git diff (worktree)" to listOf("git", "diff", "--"),
            )
        val failedCommands = ArrayList<String>()
        val raw =
            buildString {
                for ((label, args) in commands) {
                    // The default runner keeps only the first 64k characters: a big diff reached the critic cut.
                    val runner = if (commandRunner === DefaultCommandRunner) FullDiffCommandRunner else commandRunner
                    val result =
                        runCatching { runner.run(args, root) }
                            .getOrElse { CommandResult(1, it.message.orEmpty()) }
                    if (result.exitCode != 0) failedCommands += "$label (exit=${result.exitCode})"
                    append("### ")
                        .append(label)
                        .append(" (exit=")
                        .append(result.exitCode)
                        .appendLine(")")
                    appendLine(result.output)
                }
            }
        if (failedCommands.isNotEmpty()) {
            throw AdversarialDiffUnavailableException(
                "Required Critic diff collection failed: ${failedCommands.joinToString(", ")}",
            )
        }
        // Never cut silently: a diff with its middle dropped looked complete to the critic. Up to the hard limit the
        // reviewer splits it into parts; beyond it the review is reported incomplete.
        if (raw.length > MAX_ADVERSARIAL_DIFF_CHARS) {
            throw AdversarialDiffUnavailableException(
                "Required Critic diff is ${raw.length} characters (limit $MAX_ADVERSARIAL_DIFF_CHARS); incomplete review blocked.",
            )
        }
        return redactSensitiveText(raw)
    }

    /**
     * The change the Critic reviews, as raw unified diff text: committed branch work plus uncommitted edits.
     * Input for [PreCriticStaticGuard]. Not redacted: the guard reports file, line and kind, never the matched text.
     */
    fun staticGuardDiff(baseBranch: String): String {
        val resolvedBase = resolveDiffBaseRef(baseBranch)
        val commands = listOf(baseDiffCommand(resolvedBase).second, listOf("git", "diff", "HEAD", "--"))
        val failedCommands = ArrayList<String>()
        val raw =
            buildString {
                for (args in commands) {
                    val runner = if (commandRunner === DefaultCommandRunner) FullDiffCommandRunner else commandRunner
                    val result =
                        runCatching { runner.run(args, root) }
                            .getOrElse { CommandResult(1, it.message.orEmpty()) }
                    if (result.exitCode != 0) failedCommands += args.joinToString(" ")
                    appendLine(result.output)
                }
            }
        if (failedCommands.isNotEmpty()) {
            throw AdversarialDiffUnavailableException(
                "Pre-Critic static guard diff failed: ${failedCommands.joinToString(", ")}",
            )
        }
        // A truncated diff would let the guard miss a secret in the cut part. The Critic reports such a diff as incomplete.
        if (raw.length > MAX_ADVERSARIAL_DIFF_CHARS) {
            throw AdversarialDiffUnavailableException(
                "Pre-Critic static guard skipped: diff is ${raw.length} characters (limit $MAX_ADVERSARIAL_DIFF_CHARS).",
            )
        }
        return raw
    }

    /** Redacts environment credentials, configured binding keys, and common API-key patterns. */
    fun redactSensitiveText(
        text: String,
        additionalSecrets: Collection<String> = emptyList(),
    ): String = redactShellOutput(text, (configuredSecrets() + additionalSecrets).filter { it.isNotBlank() }.distinct())

    /** The newest commit of the base branch that [rebaseOntoBase] fetched. The repository's own branch of that name may be older. */
    internal var fetchedBase: String = ""
        private set

    /** The base branch as far as this worktree knows it, for ranges such as `<base>...HEAD`. */
    internal fun baseRef(baseBranch: String): String = fetchedBase.ifEmpty { baseBranch }

    /**
     * Fetches `<baseBranch>` (using authenticated GitHub URL when configured) and, when FETCH_HEAD has
     * commits not in HEAD, runs `git rebase FETCH_HEAD`.
     * Conflicts abort the rebase and return the conflicting paths. A feature branch may rebase on main.
     *
     * With [leaveConflicts] the base branch is merged after a conflict, and the conflicts stay in the files for the worker to
     * solve; the next call ends that merge first. Work with a merge in it is never rebased, which would bring back the
     * conflicts that were solved there. A merge needs the work as a commit, and [commitWorkAs] is its message.
     */
    fun rebaseOntoBase(
        baseBranch: String,
        repo: String = "",
        githubToken: String = "",
        leaveConflicts: Boolean = false,
        commitWorkAs: String = WIP_CHECKPOINT_COMMIT_MESSAGE,
    ): RebaseResult {
        val base = baseBranch.trim()
        if (base.isBlank() || base.equals("master", ignoreCase = true)) {
            return RebaseResult(RebaseResult.Kind.ERROR, summary = "KIRMIZI ÇİZGİ: boş/master taban dalı geçersiz")
        }
        val merge = BaseMerge(root, ::runCommandInFull, ::isAskedFor)
        if (merge.isUnderWay()) {
            val open = merge.open()
            if (open.isNotEmpty()) {
                if (!leaveConflicts) merge.abort()
                return RebaseResult(RebaseResult.Kind.CONFLICT, open, "These files still have conflict markers.", merged = leaveConflicts)
            }
            if (!merge.conclude()) return RebaseResult(RebaseResult.Kind.ERROR, summary = "$base birleştirmesi commit edilemedi")
        }
        val effectiveToken = VpsJobSpec.resolveGithubToken(githubToken, envProvider)
        val gitEnvironment = authenticatedGitEnvironment(effectiveToken)
        val fetchTarget =
            if (effectiveToken.isNotBlank() && repo.isNotBlank() && isSafeRepository(repo)) {
                "https://github.com/$repo.git"
            } else {
                "origin"
            }
        val fetch = commandRunner.run(listOf("git", "fetch", fetchTarget, base), root, gitEnvironment)
        if (fetch.exitCode != 0) {
            return RebaseResult(
                RebaseResult.Kind.ERROR,
                summary = "git fetch $base başarısız (exit=${fetch.exitCode}): ${maskSecret(fetch.output, effectiveToken).take(500)}",
            )
        }
        val listed = commandRunner.run(listOf("git", "rev-list", "--count", "HEAD..FETCH_HEAD"), root)
        if (listed.exitCode != 0) {
            return RebaseResult(
                RebaseResult.Kind.ERROR,
                summary = "git rev-list başarısız (exit=${listed.exitCode}): ${listed.output.take(400)}",
            )
        }
        fetchedBase = shaOf("FETCH_HEAD")
        if (parseAheadCount(listed.output) <= 0) {
            return RebaseResult(RebaseResult.Kind.UP_TO_DATE, summary = "FETCH_HEAD ($base) HEAD içinde; rebase gerekmedi")
        }
        // As a commit the work is safe, and a conflict with it is one like any other. To git a stash that no longer fits is none:
        // `--autostash` alone ends with exit 0 then and leaves conflict markers in the files.
        val parked = parkWork()
        if (commandRunner.run(listOf("git", "log", "--merges", "-1", "--format=%H", "FETCH_HEAD..HEAD"), root).output.isNotBlank()) {
            return mergeFetchedBase(merge, base, parked, commitWorkAs, leaveConflicts)
        }
        // --autostash stashes edits that could not be put into a commit and re-applies them after the rebase.
        val rebase = commandRunner.run(listOf("git", "rebase", "--autostash", "FETCH_HEAD"), root, COMMITTER)
        if (rebase.exitCode != 0) {
            if (isDirtyTreeRebaseOutput(rebase.output)) {
                if (parked) unparkWork()
                // Git refused before touching anything: this is not a conflict and there are no conflict files.
                return RebaseResult(
                    RebaseResult.Kind.ERROR,
                    summary =
                        "git rebase FETCH_HEAD ($base) başlatılamadı: çalışma ağacında commit edilmemiş değişiklikler " +
                            "var ve otomatik stash uygulanamadı. Çatışma yok; değişiklikler korundu.\n" +
                            rebase.output.trim().take(1_000),
                )
            }
            val unmerged = commandRunner.run(listOf("git", "diff", "--name-only", "--diff-filter=U"), root)
            commandRunner.run(listOf("git", "rebase", "--abort"), root)
            val restoredStash = if (parked) null else popLeftoverAutostash()
            if (leaveConflicts && fetchedBase.isNotEmpty()) return mergeFetchedBase(merge, base, parked, commitWorkAs, leaveConflicts = true)
            if (parked) unparkWork()
            val files = parseConflictPaths(rebase.output, unmerged.output)
            val summary =
                buildString {
                    append("git rebase FETCH_HEAD ($base) çatıştı (exit=${rebase.exitCode}); git rebase --abort uygulandı.")
                    if (files.isNotEmpty()) {
                        append("\nÇatışan dosyalar: ")
                        append(files.joinToString(", "))
                    }
                    if (restoredStash != null) {
                        append("\n")
                        append(restoredStash)
                    }
                    val tail = rebase.output.trim()
                    if (tail.isNotBlank()) {
                        append("\n")
                        append(tail.take(1_500))
                    }
                }
            return RebaseResult(RebaseResult.Kind.CONFLICT, files, summary)
        }
        val codeChanged = codeChangedSince("ORIG_HEAD")
        // Git leaves a commit out when the base branch has the same change already.
        if (parked && commandRunner.run(listOf("git", "log", "-1", "--format=%s"), root).output.trim() == PARKED_WORK) unparkWork()
        return RebaseResult(
            RebaseResult.Kind.CLEAN,
            summary = "rebase FETCH_HEAD ($base) temiz",
            codeFilesChanged = codeChanged,
        )
    }

    /** Merges [fetchedBase] into the work. [parked] says that the newest commit holds work that was not committed before. */
    private fun mergeFetchedBase(
        merge: BaseMerge,
        base: String,
        parked: Boolean,
        commitWorkAs: String,
        leaveConflicts: Boolean,
    ): RebaseResult {
        if (parked) checked(listOf("git") + GIT_IDENTITY + listOf("commit", "-q", "--amend", "--no-verify", "-m", commitWorkAs), root, "git commit")
        val started = merge.start(fetchedBase, base)
        if (!started.refused && started.conflicts.isEmpty()) {
            return RebaseResult(RebaseResult.Kind.CLEAN, summary = "$base birleştirildi", codeFilesChanged = codeChangedSince("ORIG_HEAD"), merged = true)
        }
        val said = started.output.lines()
        if (started.conflicts.isNotEmpty() && leaveConflicts) {
            return RebaseResult(RebaseResult.Kind.CONFLICT, started.conflicts, said.filter { it.startsWith("CONFLICT") }.take(MAX_CONFLICT_LINES).joinToString("\n"), merged = true)
        }
        if (started.conflicts.isNotEmpty()) merge.abort()
        if (parked) unparkWork()
        val kind = if (started.refused) RebaseResult.Kind.ERROR else RebaseResult.Kind.CONFLICT
        return RebaseResult(kind, started.conflicts, "git merge $base:\n${said.joinToString("\n").trim().take(1_500)}")
    }

    /** Puts the uncommitted work into a commit of its own. Returns false when there is none, or when that did not work. */
    private fun parkWork(): Boolean {
        if (commandRunner.run(listOf("git", "status", "--porcelain"), root).output.isBlank()) return false
        return runCatching {
            stageAllExcludingCaches()
            hasStagedChangesToCommit() &&
                commandRunner.run(listOf("git") + GIT_IDENTITY + listOf("commit", "-q", "--no-verify", "--no-gpg-sign", "-m", PARKED_WORK), root).exitCode == 0
        }.getOrDefault(false)
    }

    /** Makes the work in the newest commit uncommitted again. */
    private fun unparkWork() {
        commandRunner.run(listOf("git", "reset", "-q", "HEAD~1"), root)
    }

    private fun shaOf(ref: String): String =
        commandRunner.run(listOf("git", "rev-parse", "--verify", "$ref^{commit}"), root).let { if (it.exitCode == 0) normalizeHeadSha(it.output) else "" }

    private fun codeChangedSince(ref: String): Boolean {
        val names = commandRunner.run(listOf("git", "diff", "--name-only", ref, "HEAD"), root)
        return names.exitCode != 0 || names.output.lineSequence().map { it.trim() }.any { it.isNotBlank() && isCodePath(it) }
    }

    /** True when git refused the rebase because the working tree has uncommitted changes (not a real conflict). */
    internal fun isDirtyTreeRebaseOutput(output: String): Boolean {
        val text = output.lowercase()
        return text.contains("unstaged changes") ||
            text.contains("uncommitted changes") ||
            text.contains("please commit or stash")
    }

    /**
     * After a failed autostash rebase and `git rebase --abort`, a leftover "autostash" entry at stash@{0} means the
     * worker's edits were not re-applied. Pops it back so the edits return to the working tree. Returns a summary
     * line when something was restored or could not be restored, or null when there was nothing to do.
     * Only stash@{0} is touched, and only when its message is "autostash", so other stashes are never popped.
     */
    private fun popLeftoverAutostash(): String? {
        val top =
            commandRunner.run(listOf("git", "stash", "list", "--format=%gs"), root)
                .output
                .lineSequence()
                .firstOrNull()
                ?.trim()
                .orEmpty()
        if (top.isEmpty() || !top.contains("autostash", ignoreCase = true)) return null
        val pop = commandRunner.run(listOf("git", "stash", "pop", "stash@{0}"), root)
        return if (pop.exitCode == 0) {
            "Otomatik stash geri uygulandı (git stash pop); yerel düzenlemeler korundu."
        } else {
            "UYARI: otomatik stash geri uygulanamadı (git stash pop exit=${pop.exitCode}); stash listede bırakıldı. " +
                pop.output.trim().take(400)
        }
    }

    // ---------------------------------------------------------------- commit + push + draft PR

    /** Includes committed base...HEAD changes as well as cached, worktree, staged, and untracked files. */
    fun adversarialChangedPaths(baseBranch: String): List<String> {
        val resolvedBase = resolveDiffBaseRef(baseBranch)
        val (_, baseChangedArgs) = baseDiffCommand(resolvedBase, extraArgs = listOf("--name-only", "-z"))
        val paths = LinkedHashSet<String>()
        val diffCommands =
            listOf(
                "base...HEAD" to baseChangedArgs,
                "index" to listOf("git", "diff", "--cached", "--name-only", "-z", "--"),
                "worktree" to listOf("git", "diff", "--name-only", "-z", "--"),
            )
        for ((label, args) in diffCommands) {
            val result = runAdversarialCommand("changed paths ($label)", args)
            result.output
                .split('\u0000')
                .filter { isReviewableChangedPath(it, allowMissingOnDisk = true) }
                .forEach(paths::add)
        }
        for (entry in statusEntries(runAdversarialCommand("untracked/status paths", GIT_STATUS_ARGS).output)) {
            if (isReviewableChangedPath(entry.path, allowMissingOnDisk = entry.code != "??")) paths += entry.path
            entry.before?.takeIf { isReviewableChangedPath(it, allowMissingOnDisk = true) }?.let(paths::add)
        }
        return (staged.paths() + paths)
            .filter { isReviewableChangedPath(it, allowMissingOnDisk = true) }
            .distinct()
            .sorted()
    }

    private class StatusEntry(
        val code: String,
        val path: String,
        /** The name before a rename, null for all else. */
        val before: String? = null,
    )

    /**
     * What `git status` says, the files of a new folder one by one: by itself git names only the folder. A job that wrote a
     * presentation into a new `docs/` with a script delivered nothing, because its only change was a folder.
     */
    private fun statusEntries(output: String): List<StatusEntry> {
        val isByZero = '\u0000' in output
        val lines = if (isByZero) output.split('\u0000') else output.lines()
        val found = ArrayList<StatusEntry>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i++]
            if (line.length < 4) continue
            val code = line.substring(0, 2)
            val isMoved = 'R' in code || 'C' in code
            val path = line.substring(3)
            found += if (isByZero) StatusEntry(code, path, if (isMoved) lines.getOrNull(i++) else null) else StatusEntry(code, path.trim().substringAfterLast(" -> ").removeSurrounding("\""))
        }
        return found
    }

    /** New files (`??`) reported by `git status`. */
    fun untrackedPaths(): Set<String> =
        runCatching {
            val res = commandRunner.run(GIT_STATUS_ARGS, root)
            if (res.exitCode != 0) return@runCatching emptySet()
            statusEntries(res.output).filter { it.code == "??" }.map { normalizeChangedPath(it.path) }.filterTo(LinkedHashSet()) { it.isNotBlank() }
        }.getOrDefault(emptySet())

    internal fun isNonRegularOrUnreadableOnDisk(rawPath: String): Boolean {
        val clean = normalizeChangedPath(rawPath)
        if (clean.isBlank() || !isSafeChangedPath(clean)) return true
        val resolved = runCatching { resolve(clean) }.getOrNull() ?: return true
        val nio = resolved.toPath()
        return Files.exists(nio, LinkOption.NOFOLLOW_LINKS) &&
            (!Files.isRegularFile(nio, LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(nio))
    }

    fun changedPaths(): List<String> {
        val fromGit =
            runCatching {
                val status = commandRunner.run(GIT_STATUS_ARGS, root)
                if (status.exitCode != 0) return@runCatching emptyList()
                val (new, tracked) =
                    statusEntries(status.output)
                        .filter { isReviewableChangedPath(it.path, allowMissingOnDisk = it.code != "??") }
                        .partition { it.code == "??" }
                tracked.map { it.path } + withoutDownloads(new.map { it.path })
            }.getOrDefault(emptyList())
        return (staged.paths() + fromGit)
            .filter { isReviewableChangedPath(it, allowMissingOnDisk = true) }
            .distinct()
            .sorted()
    }

    /**
     * Filters out directory entries (e.g. `.local/`), excluded tool/cache directories
     * (`.local`, `.gradle`, `build`, `.idea`, `node_modules`), symlinks, and non-regular or
     * unreadable files on disk while keeping tracked deletions when [allowMissingOnDisk] is true.
     */
    internal fun isReviewableChangedPath(
        rawPath: String,
        allowMissingOnDisk: Boolean = true,
    ): Boolean {
        val trimmed =
            rawPath
                .trim()
                .removeSurrounding("\"")
                .substringAfterLast(" -> ")
                .trim()
        if (trimmed.isBlank() || trimmed.endsWith("/") || trimmed.endsWith("\\")) return false
        if (!isSafeChangedPath(trimmed) || isExcludedToolOrCachePath(trimmed)) return false
        val resolved = runCatching { resolve(trimmed) }.getOrNull() ?: return false
        val nio = resolved.toPath()
        return if (Files.exists(nio, LinkOption.NOFOLLOW_LINKS)) {
            Files.isRegularFile(nio, LinkOption.NOFOLLOW_LINKS) && Files.isReadable(nio)
        } else {
            allowMissingOnDisk
        }
    }

    private fun currentCheckedOutBranches(): Set<String> {
        val out = LinkedHashSet<String>()
        runCatching {
            val head = commandRunner.run(listOf("git", "symbolic-ref", "--short", "-q", "HEAD"), root)
            if (head.exitCode == 0) {
                val branch = head.output.trim()
                if (branch.isNotBlank()) out += branch
            }
        }
        runCatching {
            val worktrees = commandRunner.run(listOf("git", "worktree", "list", "--porcelain"), root)
            if (worktrees.exitCode == 0) {
                for (line in worktrees.output.lineSequence()) {
                    val trimmed = line.trim()
                    if (trimmed.startsWith("branch refs/heads/")) {
                        val b = trimmed.removePrefix("branch refs/heads/").trim()
                        if (b.isNotBlank()) out += b
                    }
                }
            }
        }
        return out
    }

    private fun runAdversarialCommand(
        label: String,
        args: List<String>,
    ): CommandResult {
        val result =
            try {
                commandRunner.run(args, root)
            } catch (t: Throwable) {
                throw AdversarialDiffUnavailableException("Required Critic context collection failed: $label")
            }
        if (result.exitCode != 0) {
            throw AdversarialDiffUnavailableException(
                "Required Critic context collection failed: $label (exit=${result.exitCode})",
            )
        }
        return result
    }

    /**
     * Dosya → işin değiştirdiği satır numaraları. `null`: dosyanın tamamı işin (yeni dosya ya da
     * satır bilgisi alınamadı); bu dosyalar eskisi gibi baştan sona denetlenir/biçimlendirilir.
     */
    /**
     * True when the repository itself enforces Kotlin style: ktlint, Spotless or Kotlinter appears in its workflows,
     * Gradle build files, version catalog or pre-commit config. Only then is a ktlint finding a CI failure in waiting.
     */
    internal fun repoEnforcesKtlint(): Boolean {
        val marker = Regex("ktlint|spotless|kotlinter", RegexOption.IGNORE_CASE)
        val candidates = ArrayList<File>()
        File(root, ".github/workflows").listFiles()?.filterTo(candidates) { it.isFile && (it.name.endsWith(".yml") || it.name.endsWith(".yaml")) }
        listOf("build.gradle.kts", "build.gradle", "settings.gradle.kts", "settings.gradle", "gradle/libs.versions.toml", ".pre-commit-config.yaml")
            .map { File(root, it) }
            .filterTo(candidates) { it.isFile }
        root.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.forEach { module ->
            listOf("build.gradle.kts", "build.gradle").map { File(module, it) }.filterTo(candidates) { it.isFile }
        }
        return candidates.any { f -> runCatching { f.length() < 512_000 && marker.containsMatchIn(f.readText()) }.getOrDefault(false) }
    }

    internal fun ktlintChangeScope(
        files: List<String>,
        baselineBranch: String?,
    ): Map<String, Set<Int>?> {
        val baseline = baselineBranch?.trim()?.takeIf { it.isNotBlank() && isSafeBranch(it) }
        val candidates =
            when {
                baseline == null -> emptyList()
                fetchedBase.isNotEmpty() -> listOf(fetchedBase)
                baseline.equals("main", true) -> listOf("main", "master")
                else -> listOf(baseline)
            }
        val baseRef =
            candidates.firstNotNullOfOrNull { cand ->
                runCatching { commandRunner.run(listOf("git", "merge-base", cand, "HEAD"), root) }
                    .getOrNull()
                    ?.takeIf { it.exitCode == 0 }
                    ?.output
                    ?.trim()
                    ?.takeIf { Regex("^[0-9a-fA-F]{40}$").matches(it) }
            } ?: "HEAD"
        val out = LinkedHashMap<String, Set<Int>?>()
        for (f in files) {
            val existed =
                runCatching { commandRunner.run(listOf("git", "cat-file", "-e", "$baseRef:$f"), root) }
                    .getOrNull()
                    ?.exitCode == 0
            if (!existed) {
                out[f] = null
                continue
            }
            val diff =
                runCatching { commandRunner.run(listOf("git", "diff", "-U0", baseRef, "--", f), root) }
                    .getOrNull()
                    ?.takeIf { it.exitCode == 0 }
                    ?.output
                    .orEmpty()
            out[f] = parseAddedLineNumbers(diff)
        }
        return out
    }

    /**
     * ktlint çıktısından işin satırlarına düşen ihlaller. Çıktı ayrıştırılamazsa null döner
     * (çağıran tüm çıktıyı ihlal sayar, eski davranış).
     */
    internal fun ktlintRelevantViolations(
        output: String,
        scope: Map<String, Set<Int>?>,
    ): List<String>? {
        val pattern = Regex("""^(.+?):(\d+):(\d+):""")
        val violations = output.lineSequence().map { it.trim() }.filter { pattern.containsMatchIn(it) }.toList()
        if (violations.isEmpty()) return null
        return violations.filter { line ->
            val m = pattern.find(line) ?: return@filter true
            val path = m.groupValues[1].replace('\\', '/')
            val lineNo = m.groupValues[2].toIntOrNull() ?: return@filter true
            val file = scope.keys.firstOrNull { path == it || path.endsWith("/$it") } ?: return@filter true
            val lines = scope[file] ?: return@filter true
            lineNo in lines
        }
    }

    private fun committedChangesAgainst(baselineBranch: String?): Pair<List<String>, String> {
        val baseline = baselineBranch?.trim()?.takeIf { it.isNotBlank() } ?: return emptyList<String>() to ""
        require(isSafeBranch(baseline)) { "Security gate baseline branch is invalid." }
        val candidates = if (fetchedBase.isNotEmpty()) listOf(fetchedBase) else if (baseline.equals("main", true)) listOf("main", "master") else listOf(baseline)
        for (candidate in candidates) {
            val range = "$candidate...HEAD"
            val names =
                runCatching {
                    commandRunner.run(listOf("git", "diff", "--name-only", range, "--"), root)
                }.getOrNull() ?: continue
            if (names.exitCode != 0) continue
            val diff =
                runCatching { commandRunner.run(listOf("git", "diff", range, "--"), root) }
                    .getOrNull()
                    ?.takeIf { it.exitCode == 0 }
                    ?.output
                    .orEmpty()
            val paths =
                names.output
                    .lineSequence()
                    .map { it.trim() }
                    .filter(::isSafeChangedPath)
                    .toList()
            return paths to diff
        }
        throw IOException("Security gate baseline branch is unavailable: $baseline")
    }

    fun stagedChanges(): List<Triple<String, String?, String?>> = staged.edits().map { Triple(it.path, it.before, it.after) }

    /** Where the job's own branch stood on GitHub when this job last saw it, "" when it did not exist. Null when nobody looked. */
    private var seenOnGitHub: String? = null

    /** Merges what others pushed to [branch] while the job ran. The push that follows would throw it away. */
    private fun keepOthersWork(
        onGitHub: String,
        branch: String,
        pushTarget: String,
        gitEnvironment: Map<String, String>,
    ) {
        if (seenOnGitHub == null || onGitHub.isBlank() || onGitHub == seenOnGitHub) return
        if (commandRunner.run(listOf("git", "merge-base", "--is-ancestor", onGitHub, "HEAD"), root).exitCode == 0) return
        val fetch = commandRunner.run(listOf("git", "fetch", pushTarget, "refs/heads/$branch"), root, gitEnvironment)
        val merge = BaseMerge(root, ::runCommandInFull, ::isAskedFor)
        val started = if (fetch.exitCode == 0) merge.start(FETCH_HEAD, branch) else null
        if (started != null && !started.refused && started.conflicts.isEmpty()) return
        val files = started?.conflicts.orEmpty()
        if (files.isNotEmpty()) merge.abort()
        throw IOException(
            "Bu iş sürerken $branch dalına başka commit'ler gönderildi (${onGitHub.take(SHORT_SHA)}) ve birleştirilemedi" +
                (if (files.isEmpty()) "" else "; çakışan dosyalar: ${files.joinToString(", ")}") + ". Üzerlerine yazılmadı.",
        )
    }

    /** Değişiklik varsa commit + feature dalına push + GitHub Draft PR; PR URL'sini döner. */
    suspend fun commitPushAndDraftPr(
        message: String,
        newBranch: String,
        baseBranch: String,
        repo: String,
        githubToken: String,
        proofSummary: String,
        gradleSummary: String = "",
        selfReview: String = "",
        adversarialReviewSummary: String = "",
        securityChecklist: String = "",
        securityGate: SecurityLintGateResult? = null,
        forceWithLease: Boolean = false,
        branchPrefix: String = "",
        readOnly: Boolean = false,
        mutationSummary: String = "",
        visualProofMarkdown: String = "",
        draftPr: Boolean = true,
        localVerifiedMarker: Boolean = false,
        gradleOutputCapChars: Int = com.suarez.coder.policy.HarnessThresholds.DEFAULT.gradleOutputCapChars,
        /** True for a further message of a chat: its open pull request keeps its title, and the text about the earlier work stays. */
        addsToPr: Boolean = false,
    ): String? {
        require(!readOnly) { "readOnly=true: commit, push, and Draft PR delivery are forbidden" }
        if (securityGate != null && securityGate.blocked) {
            val safe = redactShellOutput(securityGate.feedback)
            throw SecurityException("PRE-PR SECURITY GATE: push engellendi\n$safe")
        }
        require(!newBranch.equals("main", ignoreCase = true)) { "KIRMIZI ÇİZGİ: main dalına push yasak" }
        require(!newBranch.equals("master", ignoreCase = true)) { "KIRMIZI ÇİZGİ: master dalına push yasak" }
        require(!baseBranch.equals("master", ignoreCase = true)) { "KIRMIZI ÇİZGİ: master tabanlı PR açılamaz" }
        require(!newBranch.equals(baseBranch, ignoreCase = true)) {
            "KIRMIZI ÇİZGİ: taban dalına force-push yasak ($baseBranch)"
        }
        require(baseBranch == "main") {
            "KIRMIZI ÇİZGİ: Draft PR yalnızca main tabanlı açılabilir ($baseBranch)"
        }
        if (forceWithLease) {
            require(isForceWithLeaseAllowed(newBranch, baseBranch, branchPrefix)) {
                "KIRMIZI ÇİZGİ: --force-with-lease yalnızca feat/, evo/, fix/ veya bot dalında kullanılabilir ($newBranch)"
            }
        }
        val dirtyPaths = changedPaths()
        val hasCommittedAhead = hasCommitsAheadOf(baseBranch)
        if (dirtyPaths.isEmpty() && !hasCommittedAhead) return null
        val reviewableDirty = dirtyPaths.filterNot { PrHygiene.shouldExcludeFromStaging(it) }
        val junkVerdict = DiffGuard.inspect(root, reviewableDirty)
        if (junkVerdict.blocked) {
            throw IllegalStateException(junkVerdict.message())
        }
        val diffStat =
            if (dirtyPaths.isNotEmpty()) {
                val unstagedStat =
                    runCatching {
                        commandRunner.run(listOf("git", "diff", "--stat"), root).output
                    }.getOrDefault("")
                stageAllExcludingCaches()
                if (hasStagedChangesToCommit()) {
                    val stagedStat =
                        runCatching {
                            commandRunner.run(listOf("git", "diff", "--cached", "--stat"), root).output
                        }.getOrDefault("")
                    // The staged change has everything the unstaged one had, and the new files too.
                    val computed = stagedStat.trim().ifBlank { unstagedStat.trim() }.ifBlank { "(git diff --stat boş)" }
                    lastDiffStat = computed
                    lastChange = countedFiles("--cached")
                    checked(
                        listOf("git", "-c", "user.name=Tessera VPS", "-c", "user.email=vps@tessera.local", "commit", "-m", message),
                        root,
                        "git commit",
                    )
                    computed
                } else {
                    if (!hasCommittedAhead) return null
                    val committedStat = statOfBranch(baseBranch)
                    lastDiffStat = committedStat
                    lastChange = countedFiles("${baseRef(baseBranch)}...HEAD")
                    committedStat
                }
            } else {
                val committedStat = statOfBranch(baseBranch)
                lastDiffStat = committedStat
                lastChange = countedFiles("${baseRef(baseBranch)}...HEAD")
                committedStat
            }
        runCatching {
            commandRunner.run(listOf("git", "config", "--unset-all", "remote.origin.mirror"), root)
        }
        val effectiveToken = VpsJobSpec.resolveGithubToken(githubToken, envProvider)
        val gitEnvironment = authenticatedGitEnvironment(effectiveToken)
        val pushTarget =
            if (effectiveToken.isBlank()) {
                "origin"
            } else {
                "https://github.com/$repo.git"
            }
        // Overwriting history is only ever allowed on a branch this runner owns (feat/, evo/, fix/, bot prefix), and
        // then only with a lease; on any other branch (develop, release/x, gh-pages...) the push must fast-forward.
        val pushFlag: String? =
            if (forceWithLease || isForceWithLeaseAllowed(newBranch, baseBranch, branchPrefix)) {
                // Lease = "overwrite only if the remote is still where we saw it". If the remote cannot be read, push
                // without any force (fails safely on a non-fast-forward) instead of forcing blind.
                val onGitHub =
                    runCatching {
                        resolveRemoteBranchSha(
                            pushTarget = pushTarget,
                            branch = newBranch,
                            effectiveToken = effectiveToken,
                            gitEnvironment = gitEnvironment,
                        )
                    }.getOrNull()
                if (onGitHub != null) keepOthersWork(onGitHub, newBranch, pushTarget, gitEnvironment)
                onGitHub?.let { expectedSha -> "--force-with-lease=refs/heads/$newBranch:$expectedSha" }
            } else {
                null
            }
        checked(
            listOfNotNull("git", "push", pushTarget, "HEAD:refs/heads/$newBranch", pushFlag),
            root,
            "git push",
            effectiveToken,
            gitEnvironment,
        )
        lastHeadSha = normalizeHeadSha(commandRunner.run(listOf("git", "rev-parse", "HEAD"), root).output)
        seenOnGitHub = lastHeadSha
        if (effectiveToken.isBlank()) return null
        val prTitle = PrHygiene.sanitizeTitle(message)
        val prDescription =
            buildString {
                appendLine(message.take(4_000))
                appendLine()
                appendLine(proofSummary)
                appendLine()
                appendLine(PullRequestText.DIFF_STAT)
                appendLine((if (addsToPr) statOfBranch(baseBranch) else diffStat).take(4_000))
                appendLine()
                appendLine(if (hasGradleWrapper() && !gradleSummary.startsWith("Cargo")) "## Gradle" else "## Tests")
                appendLine(gradleSummary.ifBlank { "Gradle doğrulaması bu çağrıda ayrıca özetlenmedi." }.take(gradleOutputCapChars))
                appendLine()
                appendLine(
                    securityChecklist.trim().ifBlank {
                        renderSecurityChecklist(
                            gitleaks = "not run",
                            actionlint = "not run",
                            gradle = gradleSummary.ifBlank { "not run" },
                        )
                    },
                )
                appendLine()
                appendLine(PullRequestText.SUMMARY)
                appendLine(selfReview.ifBlank { "İşçi özeti yok; diff ve Gradle çıktısı incelendi." }.take(4_000))
                appendLine()
                appendLine(PullRequestText.CRITIC)
                appendLine(adversarialReviewSummary.ifBlank { "Critic incelemesi devre dışı veya uygun bağımsız binding yok." }.take(6_000))
                if (mutationSummary.isNotBlank()) {
                    appendLine()
                    appendLine("## Mutation Kill Score")
                    appendLine(mutationSummary.take(6_000))
                }
                appendLine()
                if (localVerifiedMarker) {
                    appendLine(
                        "Yerel doğrulama bu repoda CI ile tutarlı ölçüldü: ağır CI adımları taslakta atlanabilir, " +
                            "PR incelemeye hazır işaretlenince çalışır.",
                    )
                    appendLine(CiParityLedger.LOCAL_VERIFIED_MARKER)
                    appendLine()
                }
                if (draftPr) {
                    appendLine("${PullRequestText.RULES}false · blockMain=true · Draft PR (merge edilmez)")
                } else {
                    appendLine("${PullRequestText.RULES}true · blockMain=true · Ready PR (5 kapı sonrası squash auto-merge)")
                }
                appendLine()
                appendLine(PullRequestText.mark(lastHeadSha))
            }
        val prDescriptionFinal =
            if (visualProofMarkdown.isNotBlank()) {
                com.suarez.coder.proof.VisualProofReport
                    .mergeIntoPrBody(prDescription, visualProofMarkdown)
            } else {
                prDescription
            }
        val prBody =
            JSONObject()
                .put("title", prTitle)
                .put("head", newBranch)
                .put("base", baseBranch)
                .put("draft", draftPr) // draftPr=false yalnızca opt-in auto-merge etkinse; varsayılan Draft.
                .put("body", prDescriptionFinal)
        val req =
            Request
                .Builder()
                .url("$githubApiBase/repos/$repo/pulls")
                .header("Authorization", "Bearer $effectiveToken")
                .header("Accept", "application/vnd.github+json")
                .post(prBody.toString().toRequestBody(Http.JSON))
                .build()
        val res = Http.execute(req, httpClient)
        if (res.code == 422) {
            findOpenPullRequestInfo(repo, newBranch, effectiveToken)?.let { existing ->
                if (addsToPr) {
                    updateOpenPullRequestBody(repo, existing.number, existing.title.ifBlank { prTitle }, PullRequestText.withEarlierWork(prDescriptionFinal, existing.body), effectiveToken)
                } else {
                    updateOpenPullRequestBody(repo, existing.number, prTitle, prDescriptionFinal, effectiveToken)
                }
                lastPrNodeId = existing.nodeId
                return existing.htmlUrl
            }
        }
        if (res.code !in 200..299) {
            throw IOException("GitHub Draft PR hatası (${res.code}): ${maskSecret(res.body, effectiveToken).take(200)}")
        }
        val created = runCatching { JSONObject(res.body) }.getOrNull()
        lastPrNodeId = created?.optString("node_id").orEmpty()
        return created?.optString("html_url")?.ifBlank { null }
    }

    /** Marks a locally verified Draft PR ready so a subsequent squash merge cannot fail with HTTP 405. */
    suspend fun markPullRequestReadyForReview(
        pullRequestNodeId: String,
        githubToken: String,
    ): Boolean {
        val nodeId = pullRequestNodeId.trim()
        val effectiveToken = VpsJobSpec.resolveGithubToken(githubToken, envProvider)
        if (nodeId.isBlank() || effectiveToken.isBlank()) return false
        val payload =
            JSONObject()
                .put(
                    "query",
                    "mutation(\$pullRequestId: ID!) { " +
                        "markPullRequestReadyForReview(input: {pullRequestId: \$pullRequestId}) { " +
                        "pullRequest { id isDraft } } }",
                ).put("variables", JSONObject().put("pullRequestId", nodeId))
        val request =
            Request
                .Builder()
                .url("$githubApiBase/graphql")
                .header("Authorization", "Bearer $effectiveToken")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .post(payload.toString().toRequestBody(Http.JSON))
                .build()
        val response = runCatching { Http.execute(request, httpClient) }.getOrNull() ?: return false
        if (response.code !in 200..299) return false
        val body = runCatching { JSONObject(response.body) }.getOrNull() ?: return false
        if (body.optJSONArray("errors")?.length()?.let { it > 0 } == true) return false
        val pullRequest =
            body.optJSONObject("data")
                ?.optJSONObject("markPullRequestReadyForReview")
                ?.optJSONObject("pullRequest")
        return pullRequest != null && !pullRequest.optBoolean("isDraft", true)
    }

    /**
     * Erken durma (`HARD_STOP`, zaman aşımı, maksimum tur) anında izole çalışma dalındaki
     * (`feat/`, `evo/`, `fix/` önekli) değişiklikleri kaybetmemek için güvenlik taramasından geçirip
     * yerel WIP commit alır; [pushToRemote] true olarak açıkça istendiyse uzak dala da push yapar.
     * `main`/`master` ve `readOnly=true` işlerde kesinlikle engellenir.
     */
    fun commitAndPushWipCheckpoint(
        newBranch: String,
        baseBranch: String,
        repo: String,
        githubToken: String,
        branchPrefix: String = "",
        readOnly: Boolean = false,
        toolLookup: (String) -> Boolean = this.toolLookup,
        pushToRemote: Boolean = false,
        commitMessage: String = WIP_CHECKPOINT_COMMIT_MESSAGE,
    ): WipCheckpointResult {
        if (readOnly) {
            return WipCheckpointResult(pushed = false, branch = newBranch, skippedReason = "readOnly=true", committed = false)
        }
        if (!isWipCheckpointBranchAllowed(newBranch, baseBranch, branchPrefix)) {
            return WipCheckpointResult(
                pushed = false,
                branch = newBranch,
                skippedReason = "KIRMIZI ÇİZGİ: '$newBranch' dalına WIP checkpoint push yasak",
                committed = false,
            )
        }
        if (!root.isDirectory) {
            return WipCheckpointResult(pushed = false, branch = newBranch, skippedReason = "worktree dizini yok", committed = false)
        }
        // A commit now would end the merge, with the conflicts still in the files. The work itself is committed already.
        if (BaseMerge(root, ::runCommandInFull, ::isAskedFor).isUnderWay()) {
            return WipCheckpointResult(pushed = false, branch = newBranch, skippedReason = "birleştirme sürüyor", committed = false)
        }
        val files = changedPaths()
        if (files.isEmpty()) {
            return WipCheckpointResult(pushed = false, branch = newBranch, skippedReason = "değişiklik yok", committed = false)
        }
        for (raw in files) {
            val rel =
                raw
                    .substringAfterLast(" -> ")
                    .trim()
                    .removePrefix("./")
                    .replace('\\', '/')
            if (!isSafeChangedPath(rel)) continue
            val lower = rel.lowercase()
            if (lower.endsWith(".keystore") || lower.endsWith(".jks") || lower.endsWith(".pfx")) continue
            val f = runCatching { resolve(rel) }.getOrNull() ?: continue
            if (!f.isFile || f.length() > 1_000_000L) continue
            val text = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            if (text.indexOf('\u0000') >= 0) continue
            if (com.suarez.coder.orchestrator.SecretScanner
                    .blocking(text, rel)
                    .isNotEmpty()
            ) {
                return WipCheckpointResult(
                    pushed = false,
                    branch = newBranch,
                    changedFiles = files,
                    skippedReason = "SecretScanner sır tespit etti; WIP checkpoint push engellendi",
                    committed = false,
                )
            }
        }
        if (toolLookup("gitleaks")) {
            val scan = scanWithGitleaks(files, "")
            if (scan.kind == ScanKind.BLOCKED || scan.kind == ScanKind.INCONCLUSIVE) {
                return WipCheckpointResult(
                    pushed = false,
                    branch = newBranch,
                    changedFiles = files,
                    skippedReason = "Gitleaks güvenlik kapısı WIP checkpoint push'u engelledi (${scan.kind})",
                    committed = false,
                )
            }
        }
        stageAllExcludingCaches()
        if (!hasStagedChangesToCommit()) {
            return WipCheckpointResult(
                pushed = false,
                branch = newBranch,
                changedFiles = emptyList(),
                skippedReason = "staging sonrası commitlenecek değişiklik yok",
                committed = false,
            )
        }
        checked(
            listOf(
                "git",
                "-c",
                "user.name=Tessera VPS",
                "-c",
                "user.email=vps@tessera.local",
                "commit",
                "-m",
                commitMessage.ifBlank { WIP_CHECKPOINT_COMMIT_MESSAGE },
            ),
            root,
            "git commit",
        )
        if (pushToRemote) {
            runCatching {
                commandRunner.run(listOf("git", "config", "--unset-all", "remote.origin.mirror"), root)
            }
            val effectiveToken = VpsJobSpec.resolveGithubToken(githubToken, envProvider)
            val gitEnvironment = authenticatedGitEnvironment(effectiveToken)
            val pushTarget = if (effectiveToken.isBlank()) "origin" else "https://github.com/$repo.git"
            checked(
                listOf("git", "push", pushTarget, "HEAD:refs/heads/$newBranch"),
                root,
                "git push",
                effectiveToken,
                gitEnvironment,
            )
        }
        val sha =
            normalizeHeadSha(
                runCatching { commandRunner.run(listOf("git", "rev-parse", "HEAD"), root).output }.getOrDefault(""),
            )
        return WipCheckpointResult(
            pushed = pushToRemote,
            branch = newBranch,
            changedFiles = files,
            commitSha = sha,
            committed = true,
        )
    }

    /**
     * Stages all worktree changes (`git add -A`) without failing when `.gitignore` already ignores `.gradle`
     * or `build`, then unstages excluded tool/cache paths non-fatally so caches are never committed.
     */
    private fun stageAllExcludingCaches() {
        stageAllBut(downloadsIn(root), root, "git add")
        runCatching { commandRunner.run(GIT_UNSTAGE_EXCLUDED_ARGS, root) }
        val extra = PrHygiene.extraUnstageArgs(changedPaths())
        if (extra.isNotEmpty()) {
            runCatching { commandRunner.run(listOf("git", "reset", "-q", "--") + extra, root) }
        }
    }

    /**
     * Returns true when staged index changes exist (`git diff --cached --quiet` exits != 0),
     * avoiding `nothing to commit (exit=1)` after unstaging `.local`/`.gradle`/`build`/`.idea`.
     */
    private fun hasStagedChangesToCommit(): Boolean {
        val quiet = commandRunner.run(listOf("git", "diff", "--cached", "--quiet"), root)
        if (quiet.exitCode != 0) return true
        return !File(root, ".git").exists()
    }

    /**
     * Runs `git worktree prune` and detaches/removes any stale non-active mirror worktree whose
     * checked-out branch would make `git fetch --prune` fail with `refusing to fetch into branch ... checked out`.
     */
    /**
     * Mirror'ı günceller ama başka işlerin canlı worktree'lerindeki dallara dokunmaz.
     * `fetch --prune` ile tüm dalları yansıtan refspec, GitHub'a henüz push edilmemiş yerel dalları
     * (eşzamanlı işin swarm alt dalları, entegrasyon dalı) siler; bu yüzden canlı worktree dalları
     * negatif refspec ile hariç tutulur ve worktree'ler detach edilmez. Negatif refspec
     * desteklenmiyorsa (git < 2.29) eski yola (detach + tam fetch) düşülür.
     */
    internal fun fetchMirrorKeepingLiveBranches(
        mirror: File,
        url: String,
        effectiveToken: String,
        gitEnvironment: Map<String, String>,
        /** Bu işin taze olması gereken dalları (taban/hedef); main ve master her zaman dahildir. */
        mustUpdate: Set<String> = emptySet(),
    ) {
        runCatching { commandRunner.run(listOf("git", "-C", mirror.absolutePath, "worktree", "prune"), mirror) }
        val needFresh = (mustUpdate + setOf("main", "master")).map { "refs/heads/${it.trim()}" }.toSet()
        val worktrees = liveWorktrees(mirror)
        val rootCanon = runCatching { root.canonicalFile }.getOrElse { root.absoluteFile }
        // Taze olması gereken dalı tutan worktree'ler (ör. eski bir main checkout'u) yalnızca ayrılır;
        // diğer işlerin dallarına dokunulmaz.
        for ((path, ref) in worktrees) {
            if (ref !in needFresh) continue
            val dir = File(path)
            if (runCatching { dir.canonicalFile }.getOrElse { dir.absoluteFile } == rootCanon) continue
            val detached =
                runCatching { commandRunner.run(listOf("git", "-C", dir.absolutePath, "checkout", "--detach", "HEAD"), dir) }
                    .getOrNull()
                    ?.exitCode == 0
            if (!detached) {
                runCatching {
                    commandRunner.run(listOf("git", "-C", mirror.absolutePath, "worktree", "remove", "--force", path), mirror)
                }
            }
        }
        val live = worktrees.map { it.second }.filter { it !in needFresh }.distinct()
        if (live.isNotEmpty()) {
            val protectedFetch =
                runCatching {
                    commandRunner.run(
                        listOf("git", "-C", mirror.absolutePath, "fetch", "--prune", url) + MIRROR_FETCH_REFSPECS + live.map { "^$it" },
                        mirror,
                        gitEnvironment,
                    )
                }.getOrNull()
            if (protectedFetch != null && protectedFetch.exitCode == 0) return
        }
        pruneBlockingWorktreesBeforeFetch(mirror)
        checked(
            listOf("git", "-C", mirror.absolutePath, "fetch", "--prune", url) + MIRROR_FETCH_REFSPECS,
            mirror,
            "git fetch",
            effectiveToken,
            gitEnvironment,
        )
    }

    /** Diskte duran (prunable olmayan) worktree'lerin checkout edilmiş dalları: `refs/heads/...`. */
    internal fun liveWorktreeBranchRefs(mirror: File): List<String> = liveWorktrees(mirror).map { it.second }.distinct()

    /** (worktree yolu, `refs/heads/...`) çiftleri; yalnızca diskte duran, prunable olmayanlar. */
    private fun liveWorktrees(mirror: File): List<Pair<String, String>> {
        val listed =
            runCatching {
                commandRunner.run(listOf("git", "-C", mirror.absolutePath, "worktree", "list", "--porcelain"), mirror)
            }.getOrNull() ?: return emptyList()
        if (listed.exitCode != 0) return emptyList()
        val refs = ArrayList<Pair<String, String>>()
        var path: String? = null
        var branch: String? = null
        var prunable = false
        fun flush() {
            val p = path
            val b = branch
            if (p != null && b != null && !prunable && b.startsWith("refs/heads/") && File(p).exists()) refs += p to b
            path = null
            branch = null
            prunable = false
        }
        for (raw in listed.output.lineSequence()) {
            val t = raw.trim()
            when {
                t.isEmpty() -> flush()
                t.startsWith("worktree ") -> path = t.removePrefix("worktree ").trim()
                t.startsWith("branch ") -> branch = t.removePrefix("branch ").trim()
                t.startsWith("prunable") -> prunable = true
            }
        }
        flush()
        return refs.filter { (_, r) -> Regex("^refs/heads/[A-Za-z0-9._/-]+$").matches(r) && !r.contains("..") }
    }

    private fun pruneBlockingWorktreesBeforeFetch(mirror: File) {
        runCatching { commandRunner.run(listOf("git", "-C", mirror.absolutePath, "worktree", "prune"), mirror) }
        val listed =
            runCatching {
                commandRunner.run(listOf("git", "-C", mirror.absolutePath, "worktree", "list", "--porcelain"), mirror)
            }.getOrNull() ?: return
        if (listed.exitCode != 0 || listed.output.isBlank()) return

        val mirrorCanon = runCatching { mirror.canonicalFile }.getOrElse { mirror.absoluteFile }
        val currentRootCanon = runCatching { root.canonicalFile }.getOrElse { root.absoluteFile }

        data class Stanza(
            val path: String,
            val branchRef: String?,
            val bare: Boolean,
            val prunable: Boolean,
        )

        val stanzas = ArrayList<Stanza>()
        var curPath: String? = null
        var curBranch: String? = null
        var curBare = false
        var curPrunable = false

        fun flush() {
            val p = curPath?.takeIf { it.isNotBlank() }
            if (p != null) {
                stanzas += Stanza(p, curBranch, curBare, curPrunable)
            }
            curPath = null
            curBranch = null
            curBare = false
            curPrunable = false
        }
        for (line in listed.output.lineSequence()) {
            val t = line.trim()
            if (t.isEmpty()) {
                flush()
            } else if (t.startsWith("worktree ")) {
                curPath = t.removePrefix("worktree ").trim()
            } else if (t.startsWith("branch ")) {
                curBranch = t.removePrefix("branch ").trim()
            } else if (t == "bare") {
                curBare = true
            } else if (t.startsWith("prunable")) {
                curPrunable = true
            }
        }
        flush()

        var cleanedAny = false
        for (wt in stanzas) {
            if (wt.bare) continue
            val wtDir = File(wt.path)
            val wtCanon = runCatching { wtDir.canonicalFile }.getOrElse { wtDir.absoluteFile }
            if (wtCanon == mirrorCanon || wtCanon == currentRootCanon) continue
            if (wt.branchRef == null && !wt.prunable && wtDir.exists()) continue

            var detachedOk = false
            if (!wt.prunable && wtDir.exists() && wt.branchRef != null) {
                val detach =
                    runCatching {
                        commandRunner.run(listOf("git", "-C", wtDir.absolutePath, "checkout", "--detach", "HEAD"), wtDir)
                    }.getOrNull()
                detachedOk = detach?.exitCode == 0
            }
            if (!detachedOk) {
                runCatching {
                    commandRunner.run(listOf("git", "-C", mirror.absolutePath, "worktree", "remove", "--force", wt.path), mirror)
                }
            }
            cleanedAny = true
        }
        if (cleanedAny) {
            runCatching { commandRunner.run(listOf("git", "-C", mirror.absolutePath, "worktree", "prune"), mirror) }
        }
    }

    private data class OpenPullRequest(
        val number: Int,
        val htmlUrl: String,
        val nodeId: String,
        val title: String = "",
        val body: String = "",
    )

    /** Counts the changed lines of every file in [range], which is what `git diff` takes. */
    private fun countedFiles(range: String): List<FileCount> =
        runCatching { commandRunner.run(listOf("git", "diff", "--numstat", "--no-renames", "-z", range, "--"), root) }
            .getOrNull()
            ?.takeIf { it.exitCode == 0 }
            ?.output
            .orEmpty()
            .split('\u0000')
            .mapNotNull { row ->
                val cells = row.trim('\n').split('\t', limit = 3)
                if (cells.size < 3) null else FileCount(cells[2], cells[0].toIntOrNull() ?: 0, cells[1].toIntOrNull() ?: 0)
            }

    /** `git diff --stat` of everything the branch brings to [baseBranch]. */
    private fun statOfBranch(baseBranch: String): String =
        runCatching {
            val r = commandRunner.run(listOf("git", "diff", "--stat", "${baseRef(baseBranch)}...HEAD", "--"), root)
            if (r.exitCode == 0) r.output.trim() else ""
        }.getOrDefault("").ifBlank { "(git diff --stat boş)" }

    /** How a pull request stands. [head] is its newest commit. */
    internal class PullRequest(
        val state: PullRequestState,
        val head: String,
    )

    /** What GitHub says about the pull request at [url]; null when it says nothing within [patienceMs]. */
    internal suspend fun pullRequest(
        repo: String,
        url: String,
        githubToken: String,
        patienceMs: Long = GITHUB_PATIENCE_MS,
    ): PullRequest? {
        val token = VpsJobSpec.resolveGithubToken(githubToken, envProvider)
        val number = prNumberFromUrl(url)
        if (token.isBlank() || number <= 0) return null
        val request =
            Request
                .Builder()
                .url("$githubApiBase/repos/$repo/pulls/$number")
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .get()
                .build()
        val response = withTimeoutOrNull(patienceMs) { runCatching { Http.execute(request, httpClient) }.getOrNull() }?.takeIf { it.code in 200..299 } ?: return null
        val pr = runCatching { JSONObject(response.body) }.getOrNull() ?: return null
        val state =
            when {
                pr.optBoolean("merged") -> PullRequestState.MERGED
                pr.optString("state") == "open" -> PullRequestState.OPEN
                pr.optString("state") == "closed" -> PullRequestState.CLOSED
                else -> return null
            }
        return PullRequest(state, pr.optJSONObject("head")?.optString("sha").orEmpty())
    }

    /** Closes the pull request at [url] without merging it, or [open]s it again. False when GitHub did not do it. */
    internal suspend fun setPullRequestOpen(
        repo: String,
        url: String,
        open: Boolean,
        githubToken: String,
    ): Boolean {
        val token = VpsJobSpec.resolveGithubToken(githubToken, envProvider)
        val number = prNumberFromUrl(url)
        if (token.isBlank() || number <= 0) return false
        val request =
            Request
                .Builder()
                .url("$githubApiBase/repos/$repo/pulls/$number")
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .patch(JSONObject().put("state", if (open) "open" else "closed").toString().toRequestBody(Http.JSON))
                .build()
        val response =
            try {
                withTimeoutOrNull(GITHUB_PATIENCE_MS) { Http.execute(request, httpClient) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        return response != null && response.code in 200..299
    }

    /**
     * Sends HEAD to the [branch] of an open pull request. Its files are those that the pull request had at its commit [then],
     * so its text goes back to what it said at that time too. The branch only moves forward: false when GitHub has a commit
     * there that HEAD does not have.
     */
    internal suspend fun pushEarlierState(
        repo: String,
        branch: String,
        then: String,
        githubToken: String,
    ): Boolean {
        require(isSafeBranch(branch) && !branch.equals("main", ignoreCase = true) && !branch.equals("master", ignoreCase = true)) { "KIRMIZI ÇİZGİ: $branch dalına push yasak" }
        val token = VpsJobSpec.resolveGithubToken(githubToken, envProvider)
        commandRunner.run(listOf("git", "config", "--unset-all", "remote.origin.mirror"), root)
        val target = if (token.isBlank()) "origin" else "https://github.com/$repo.git"
        val push = commandRunner.run(listOf("git", "push", target, "HEAD:refs/heads/$branch"), root, authenticatedGitEnvironment(token))
        if (push.exitCode != 0) return false
        val now = shaOf("HEAD")
        seenOnGitHub = now
        withTimeoutOrNull(GITHUB_PATIENCE_MS) {
            val pr = findOpenPullRequestInfo(repo, branch, token)
            val text = pr?.let { PullRequestText.backTo(then, now, it.body) }
            if (text != null) updateOpenPullRequestBody(repo, pr.number, pr.title, text, token)
        }
        return true
    }

    fun hasCommitsAheadOf(baseBranch: String): Boolean {
        val base = baseBranch.trim()
        if (base.isBlank() || !isSafeBranch(base)) return false
        for (range in if (fetchedBase.isEmpty()) listOf("$base..HEAD", "origin/$base..HEAD") else listOf("$fetchedBase..HEAD")) {
            val r =
                runCatching { commandRunner.run(listOf("git", "rev-list", "--count", range), root) }.getOrNull()
                    ?: continue
            if (r.exitCode == 0 && parseAheadCount(r.output) > 0) return true
        }
        return false
    }

    /** Açık bir PR zaten varsa yeni bir tane açılmaz; mevcut Draft/PR bilgisi döner. Merge çağrılmaz. */
    private suspend fun findOpenPullRequestInfo(
        repo: String,
        headBranch: String,
        token: String,
    ): OpenPullRequest? {
        val owner = repo.substringBefore('/').trim()
        if (owner.isBlank() || token.isBlank()) return null
        val head = java.net.URLEncoder.encode("$owner:$headBranch", "UTF-8")
        val req =
            Request
                .Builder()
                .url("$githubApiBase/repos/$repo/pulls?head=$head&state=open")
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .get()
                .build()
        val res = runCatching { Http.execute(req, httpClient) }.getOrNull()
        if (res != null && res.code in 200..299) {
            val arr = runCatching { org.json.JSONArray(res.body) }.getOrNull()
            if (arr != null && arr.length() > 0) {
                val first = arr.optJSONObject(0)
                val url = first?.optString("html_url")?.ifBlank { null }
                val num = first?.optInt("number", 0) ?: 0
                if (url != null) {
                    return OpenPullRequest(number = num, htmlUrl = url, nodeId = first.optString("node_id"), title = first.optString("title"), body = first.optString("body"))
                }
            }
        }
        // Fallback: owner casing or fork head mismatch — inspect open PR list by head.ref
        val listReq =
            Request
                .Builder()
                .url("$githubApiBase/repos/$repo/pulls?state=open&per_page=50")
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .get()
                .build()
        val listRes = runCatching { Http.execute(listReq, httpClient) }.getOrNull() ?: return null
        if (listRes.code !in 200..299) return null
        val listArr = runCatching { org.json.JSONArray(listRes.body) }.getOrNull() ?: return null
        for (i in 0 until listArr.length()) {
            val item = listArr.optJSONObject(i) ?: continue
            val ref = item.optJSONObject("head")?.optString("ref").orEmpty()
            if (ref == headBranch) {
                val url = item.optString("html_url").ifBlank { null } ?: continue
                return OpenPullRequest(
                    number = item.optInt("number", 0),
                    htmlUrl = url,
                    nodeId = item.optString("node_id"),
                    title = item.optString("title"),
                    body = item.optString("body"),
                )
            }
        }
        return null
    }

    /**
     * GitHub squash merge: `PUT /repos/{repo}/pulls/{prNumber}/merge`.
     * Token yalnızca Authorization başlığında gider; hata mesajları redakte edilir.
     */
    suspend fun squashMergePullRequest(
        repo: String,
        prNumber: Int,
        commitTitle: String,
        githubToken: String,
    ): MergePrResult {
        val cleanRepo = repo.trim()
        val effectiveToken = VpsJobSpec.resolveGithubToken(githubToken, envProvider)
        if (!isSafeRepository(cleanRepo)) {
            return MergePrResult(false, message = "repo geçersiz", httpCode = 422)
        }
        if (prNumber <= 0) return MergePrResult(false, message = "prNumber geçersiz", httpCode = 422)
        if (effectiveToken.isBlank()) return MergePrResult(false, message = "githubToken yok", httpCode = 401)
        val payload =
            JSONObject()
                .put("merge_method", "squash")
                .put("commit_title", commitTitle.trim().take(256))
        val req =
            Request
                .Builder()
                .url("$githubApiBase/repos/$cleanRepo/pulls/$prNumber/merge")
                .header("Authorization", "Bearer $effectiveToken")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .put(payload.toString().toRequestBody(Http.JSON))
                .build()
        val res =
            try {
                Http.execute(req, httpClient)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                return MergePrResult(
                    false,
                    message = redactShellOutput(t.message ?: t.javaClass.simpleName, listOf(effectiveToken)).take(500),
                )
            }
        val bodyObj = runCatching { JSONObject(res.body) }.getOrNull()
        val sha = bodyObj?.optString("sha").orEmpty()
        val merged = res.code in 200..299 && bodyObj?.optBoolean("merged", false) == true
        val message =
            when {
                merged -> "squash merge tamamlandı"
                res.code in 200..299 -> bodyObj?.optString("message").orEmpty().ifBlank { "merge yanıtı merged=true değil" }
                else -> bodyObj?.optString("message").orEmpty().ifBlank { "HTTP ${res.code}" }
            }
        return MergePrResult(
            merged = merged,
            sha = sha,
            message = redactShellOutput(message, listOf(effectiveToken)).take(500),
            httpCode = res.code,
        )
    }

    /**
     * GitHub Release yayınlama: `POST /repos/{repo}/releases`.
     * [requestedTag] boşsa en son release etiketi okunup [computeNextPatchTag] uygulanır;
     * okunamazsa `v0.1.0` kullanılır. `generate_release_notes=true` her zaman gönderilir.
     */
    suspend fun publishGitHubRelease(
        repo: String,
        targetBranch: String = "main",
        requestedTag: String = "",
        releaseName: String = "",
        body: String = "",
        githubToken: String,
    ): ReleasePublishResult {
        val cleanRepo = repo.trim()
        val effectiveToken = VpsJobSpec.resolveGithubToken(githubToken, envProvider)
        if (!isSafeRepository(cleanRepo)) {
            return ReleasePublishResult(false, message = "repo geçersiz", httpCode = 422)
        }
        if (effectiveToken.isBlank()) return ReleasePublishResult(false, message = "githubToken yok", httpCode = 401)
        val branch = targetBranch.trim().ifBlank { "main" }
        val tag =
            requestedTag.trim().ifBlank {
                computeNextPatchTag(fetchLatestReleaseTag(cleanRepo, effectiveToken))
            }
        val name = releaseName.trim().ifBlank { tag }
        val payload =
            JSONObject()
                .put("tag_name", tag)
                .put("target_commitish", branch)
                .put("name", name)
                .put("body", body.take(10_000))
                .put("draft", false)
                .put("prerelease", false)
                .put("generate_release_notes", true)
        val req =
            Request
                .Builder()
                .url("$githubApiBase/repos/$cleanRepo/releases")
                .header("Authorization", "Bearer $effectiveToken")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .post(payload.toString().toRequestBody(Http.JSON))
                .build()
        val res =
            try {
                Http.execute(req, httpClient)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                return ReleasePublishResult(
                    false,
                    tagName = tag,
                    message = redactShellOutput(t.message ?: t.javaClass.simpleName, listOf(effectiveToken)).take(500),
                )
            }
        val bodyObj = runCatching { JSONObject(res.body) }.getOrNull()
        val published = res.code in 200..299
        val message =
            if (published) {
                "release yayınlandı"
            } else {
                bodyObj?.optString("message").orEmpty().ifBlank { "HTTP ${res.code}" }
            }
        return ReleasePublishResult(
            published = published,
            tagName = bodyObj?.optString("tag_name")?.ifBlank { tag } ?: tag,
            htmlUrl = bodyObj?.optString("html_url").orEmpty(),
            message = redactShellOutput(message, listOf(effectiveToken)).take(500),
            httpCode = res.code,
        )
    }

    private suspend fun fetchLatestReleaseTag(
        repo: String,
        token: String,
    ): String? {
        val req =
            Request
                .Builder()
                .url("$githubApiBase/repos/$repo/releases/latest")
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .get()
                .build()
        val res =
            try {
                Http.execute(req, httpClient)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (_: Throwable) {
                return null
            }
        if (res.code !in 200..299) return null
        return runCatching { JSONObject(res.body).optString("tag_name") }.getOrNull()?.trim()?.takeIf { it.isNotBlank() }
    }

    private suspend fun updateOpenPullRequestBody(
        repo: String,
        prNumber: Int,
        title: String,
        body: String,
        token: String,
    ) {
        if (prNumber <= 0 || token.isBlank()) return
        val patchPayload =
            JSONObject()
                .put("title", title)
                .put("body", body)
        val patchReq =
            Request
                .Builder()
                .url("$githubApiBase/repos/$repo/pulls/$prNumber")
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .patch(patchPayload.toString().toRequestBody(Http.JSON))
                .build()
        runCatching { Http.execute(patchReq, httpClient) }
    }

    private fun configuredSecrets(): List<String> =
        listOfNotNull(
            envProvider("GITHUB_TOKEN")?.trim()?.takeIf { it.isNotBlank() },
            envProvider("GH_TOKEN")?.trim()?.takeIf { it.isNotBlank() },
            envProvider("OPENAI_API_KEY")?.trim()?.takeIf { it.isNotBlank() },
            envProvider("ANTHROPIC_API_KEY")?.trim()?.takeIf { it.isNotBlank() },
            envProvider("GEMINI_API_KEY")?.trim()?.takeIf { it.isNotBlank() },
            envProvider("XAI_API_KEY")?.trim()?.takeIf { it.isNotBlank() },
        ).distinct()

    private fun mismatchContext(
        text: String,
        oldBlock: String,
        index: Int,
        path: String,
        count: Int,
    ): String {
        if (count > 1) {
            return "apply_patch ROLLBACK hunk#$index: old_block $count kez geçiyor; dosya değişmedi ($path)"
        }
        val needle =
            oldBlock
                .lineSequence()
                .map { it.trim() }
                .firstOrNull { it.length >= 6 }
                .orEmpty()
        val at = if (needle.isNotBlank()) text.indexOf(needle) else -1
        val window =
            if (at >= 0) {
                text.substring((at - 180).coerceAtLeast(0), (at + needle.length + 220).coerceAtMost(text.length))
            } else {
                text.take(500)
            }
        val expected =
            oldBlock
                .lineSequence()
                .firstOrNull()
                ?.take(160)
                .orEmpty()
        return "apply_patch ROLLBACK hunk#$index: old_block eşleşmedi (0 kez); dosya değişmedi ($path)\n" +
            "Beklenen: $expected\nBağlam:\n$window"
    }

    private fun isSkippedDir(dir: File): Boolean = dir.name in SKIPPED_DIR_NAMES

    private fun isInsideSkippedDir(file: File): Boolean {
        var cur: File? = file.parentFile
        val rootCanonical = root.canonicalFile
        while (cur != null && cur != rootCanonical) {
            if (cur.name in SKIPPED_DIR_NAMES) return true
            cur = cur.parentFile
        }
        return false
    }

    private enum class ScanKind { PASS, BLOCKED, SKIPPED, INCONCLUSIVE }

    private data class ScanOutcome(
        val kind: ScanKind,
        val detail: String,
        val exitCode: Int,
    )

    private fun scanWithGitleaks(
        paths: List<String> = changedPaths(),
        committedDiff: String = "",
    ): ScanOutcome {
        val tmp = Files.createTempDirectory("tessera-gitleaks-").toFile()
        val scanRoot = File(tmp, "src").apply { mkdirs() }
        val report = File(tmp, "report.json")
        try {
            materializeSecurityScan(scanRoot, paths, committedDiff)
            val result =
                tryCommand(
                    listOf(
                        "gitleaks",
                        "detect",
                        "--no-git",
                        "--source",
                        scanRoot.absolutePath,
                        "--redact",
                        "--report-format",
                        "json",
                        "--report-path",
                        report.absolutePath,
                        "--exit-code",
                        "1",
                    ),
                ) ?: return ScanOutcome(ScanKind.SKIPPED, "", 127)
            if (result.exitCode == 127) {
                return ScanOutcome(ScanKind.SKIPPED, "", result.exitCode)
            }
            val raw =
                when {
                    report.isFile && report.length() > 0L -> report.readText()
                    else -> result.output
                }
            report.delete()
            val leaks = parseGitleaksFindings(raw, scanRoot)
            if (!leaks.isNullOrEmpty()) {
                return ScanOutcome(ScanKind.BLOCKED, leaks.joinToString("\n"), result.exitCode)
            }
            if (result.exitCode == 0 || leaks != null) {
                return ScanOutcome(ScanKind.PASS, "", 0)
            }
            if (result.exitCode == 1 && looksLikeLeakSignal(result.output)) {
                return ScanOutcome(
                    ScanKind.BLOCKED,
                    "Gitleaks BLOCKED: staged/branch diff içinde sır tespit edildi secret=***REDACTED***",
                    1,
                )
            }
            return ScanOutcome(ScanKind.INCONCLUSIVE, "", result.exitCode)
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun materializeSecurityScan(
        scanRoot: File,
        paths: List<String>,
        committedDiff: String,
    ) {
        val unstaged = gitCapture(listOf("git", "diff", "--"))
        val stagedDiff = gitCapture(listOf("git", "diff", "--cached", "--"))
        if (committedDiff.isNotBlank()) {
            File(scanRoot, "committed.diff").writeText(filterDiffAddedLinesOnly(committedDiff).take(MAX_SCAN_CHARS))
        }
        if (unstaged.isNotBlank()) {
            File(scanRoot, "unstaged.diff").writeText(filterDiffAddedLinesOnly(unstaged).take(MAX_SCAN_CHARS))
        }
        if (stagedDiff.isNotBlank()) {
            File(scanRoot, "staged.diff").writeText(filterDiffAddedLinesOnly(stagedDiff).take(MAX_SCAN_CHARS))
        }
        var copied = 0
        for (raw in paths) {
            if (copied >= 500) break
            val rel =
                raw
                    .substringAfterLast(" -> ")
                    .trim()
                    .removePrefix("./")
                    .replace('\\', '/')
            if (rel.isBlank() || rel.startsWith("/") || rel.split('/').any { it == ".." }) continue
            val lower = rel.lowercase()
            if (lower.endsWith(".keystore") || lower.endsWith(".jks") || lower.endsWith(".pfx")) continue
            val file = runCatching { resolve(rel) }.getOrNull() ?: continue
            if (!file.isFile || file.length() > 1_000_000L) continue
            val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            if (text.indexOf('\u0000') >= 0) continue
            val dest = File(scanRoot, "paths/$rel")
            val rootCanon = scanRoot.canonicalFile
            val destCanon = dest.canonicalFile
            if (destCanon != rootCanon && !destCanon.path.startsWith(rootCanon.path + File.separator)) continue
            dest.parentFile?.mkdirs()
            dest.writeText(onlyLinesNewSinceHead(rel, text).take(MAX_SCAN_CHARS))
            copied++
        }
    }

    /**
     * A file the job edited is scanned only for lines that are not already in the last commit. Scanning the whole
     * file blocked a field run on an untouched line: a localStorage slot name assigned to a constant whose name ends
     * in KEY, which the generic-api-key rule matches. Old lines become empty, so reported line numbers stay right; a file
     * the commit does not have yet is scanned whole.
     */
    internal fun onlyLinesNewSinceHead(
        rel: String,
        text: String,
    ): String {
        val headText = gitCapture(listOf("git", "show", "HEAD:$rel"))
        if (headText.isEmpty()) return text
        val old = headText.lineSequence().toHashSet()
        return text.lineSequence().joinToString("\n") { line -> if (line in old) "" else line }
    }

    private fun gitCapture(args: List<String>): String =
        runCatching { commandRunner.run(args, root) }
            .getOrNull()
            ?.takeIf { it.exitCode == 0 }
            ?.output
            .orEmpty()

    private fun tryCommand(args: List<String>): CommandResult? {
        val result =
            try {
                commandRunner.run(args, root)
            } catch (t: Throwable) {
                if (isMissingExecutable(t.message.orEmpty())) return null
                throw t
            }
        return result
    }

    private fun captureOcrText(
        captureOcr: Boolean,
        shot: File,
        lookup: (String) -> Boolean,
    ): String? {
        if (!captureOcr) return null
        if (!lookup("tesseract")) return "skipped (tesseract not on PATH)"
        if (!shot.isFile) return "skipped (screenshot yok)"
        val ocr =
            tryCommand(listOf("tesseract", shot.absolutePath, "stdout", "-l", "eng"))
                ?: return "skipped (tesseract not on PATH)"
        if (ocr.exitCode == 127) return "skipped (tesseract not on PATH)"
        if (ocr.exitCode != 0) return "tesseract exit=${ocr.exitCode}"
        return ocr.output
    }

    private fun formatVerifyReport(
        displayTarget: String,
        waitMs: Int,
        captureOcr: Boolean,
        report: JSONObject,
        ocr: String?,
    ): String {
        val console = jsonStrings(report.optJSONArray("consoleErrors"))
        val pages = jsonStrings(report.optJSONArray("pageErrors"))
        val http = ArrayList<String>()
        val httpArr = report.optJSONArray("httpFailures")
        if (httpArr != null) {
            for (i in 0 until httpArr.length()) {
                val item = httpArr.optJSONObject(i) ?: continue
                val status = item.optInt("status", 0)
                if (status < 400) continue
                http += "$status ${redactShellOutput(item.optString("url")).take(200)}"
            }
        }
        val overflowX = report.optBoolean("overflowX", false)
        val overflowY = report.optBoolean("overflowY", false)
        val offenders = jsonStrings(report.optJSONArray("offenders"))
        val failed = console.isNotEmpty() || pages.isNotEmpty() || http.isNotEmpty() || overflowX || offenders.isNotEmpty()
        val shown = displayTarget.take(300)
        return buildString {
            append("verify_web_ui ").append(if (failed) "FAIL" else "OK")
            append(" target=").append(shown)
            append(" wait_ms=").append(waitMs)
            append(" capture_ocr=").append(captureOcr)
            append('\n')
            append("console_errors=").append(console.size).append('\n')
            console.forEach { append("- ").append(it).append('\n') }
            append("page_errors=").append(pages.size).append('\n')
            pages.forEach { append("- ").append(it).append('\n') }
            append("http_ge_400=").append(http.size).append('\n')
            http.forEach { append("- ").append(it).append('\n') }
            append("overflow_x=").append(overflowX)
            append(" overflow_y=").append(overflowY)
            if (offenders.isNotEmpty()) {
                append("\noffenders=").append(offenders.joinToString(","))
            }
            if (ocr != null) {
                append("\nocr:\n").append(redactShellOutput(ocr).take(2_000))
            }
        }.let { redactShellOutput(it.trimEnd(), configuredSecrets()) }
    }

    private fun normalizeLoopbackUrl(raw: String): String {
        require(!raw.contains('@') && !raw.contains("%40", ignoreCase = true)) {
            "verify_web_ui: kimlik bilgili URL yasak"
        }
        val uri =
            try {
                URI(raw)
            } catch (_: Exception) {
                throw IllegalArgumentException("verify_web_ui: yalnızca http://127.0.0.1 veya http://localhost kabul edilir")
            }
        require(uri.scheme?.equals("http", ignoreCase = true) == true) {
            "verify_web_ui: yalnızca http://127.0.0.1 veya http://localhost kabul edilir"
        }
        require(uri.userInfo == null) { "verify_web_ui: kimlik bilgili URL yasak" }
        val host = uri.host?.lowercase()
        require(host == "127.0.0.1" || host == "localhost") {
            "verify_web_ui: host yasak (${host ?: "yok"}). Yalnızca 127.0.0.1 ve localhost"
        }
        val rawHost =
            uri.rawAuthority
                ?.substringBefore(':')
                ?.trim()
                ?.lowercase()
                .orEmpty()
        require(rawHost == "127.0.0.1" || rawHost == "localhost") {
            "verify_web_ui: host yasak ($rawHost). Yalnızca 127.0.0.1 ve localhost"
        }
        require(uri.port == -1 || uri.port in 1..65535) { "verify_web_ui: port geçersiz" }
        val path = uri.rawPath ?: ""
        require(!path.contains('@')) { "verify_web_ui: path geçersiz" }
        val query = uri.rawQuery
        require(query == null || !query.contains('@')) { "verify_web_ui: query geçersiz" }
        val fragment = uri.rawFragment
        require(fragment == null || (!fragment.contains("://") && !fragment.contains('@'))) {
            "verify_web_ui: fragment yasak"
        }
        val portPart = if (uri.port == -1) "" else ":${uri.port}"
        val queryPart = query?.let { "?$it" } ?: ""
        val fragPart = fragment?.let { "#$it" } ?: ""
        return "http://$host$portPart$path$queryPart$fragPart"
    }

    private fun authenticatedGitEnvironment(token: String): Map<String, String> {
        if (token.isBlank()) return emptyMap()
        val encoded = Base64.getEncoder().encodeToString("x-access-token:$token".toByteArray(Charsets.UTF_8))
        return mapOf(
            "GIT_CONFIG_COUNT" to "1",
            "GIT_CONFIG_KEY_0" to "http.https://github.com/.extraheader",
            "GIT_CONFIG_VALUE_0" to "AUTHORIZATION: basic $encoded",
        )
    }

    private fun checked(
        args: List<String>,
        workdir: File,
        label: String,
        secretToMask: String = "",
        environment: Map<String, String> = emptyMap(),
    ) {
        val r = commandRunner.run(args, workdir, environment)
        if (r.exitCode != 0) {
            val safeOutput = maskSecret(r.output, secretToMask).take(400)
            throw IOException("$label başarısız (exit=${r.exitCode}): $safeOutput")
        }
    }

    internal fun resolveRemoteBranchSha(
        pushTarget: String,
        branch: String,
        effectiveToken: String,
        gitEnvironment: Map<String, String>,
    ): String {
        val ref = "refs/heads/$branch"
        val res = commandRunner.run(listOf("git", "ls-remote", pushTarget, ref), root, gitEnvironment)
        if (res.exitCode != 0) {
            val safeOutput = maskSecret(res.output, effectiveToken).take(400)
            throw IOException("git ls-remote başarısız (exit=${res.exitCode}): $safeOutput")
        }
        return parseLsRemoteSha(res.output, ref)
    }

    /** Tells the model its old_block only matched loosely, so it copies the file's exact text next time. */
    private fun matchNote(strategy: TolerantBlockMatcher.Strategy): String =
        if (strategy == TolerantBlockMatcher.Strategy.EXACT) "" else " (toleranslı eşleşme: ${strategy.label})"

    companion object {
        private val X_ACCESS_TOKEN_REGEX = Regex("""(x-access-token:)([^@\s]+)@""")
        private val AUTH_HEADER_REGEX = Regex("""(?i)(authorization\s*:\s*(?:basic|bearer)\s+)(\S+)""")
        private val BEARER_REGEX = Regex("""(?i)\bBearer\s+[A-Za-z0-9._\-]{8,}""")
        private val API_KEY_REGEX = Regex("""(?i)\b(?:sk|ghp|gho|github_pat|xai|nvapi|AIza)[_-][A-Za-z0-9_\-]{8,}""")
        private val INLINE_ENV_SECRET_REGEX =
            Regex(
                """(?i)\b([A-Z0-9_]*(?:TOKEN|SECRET|API_KEY|APIKEY|PASSWORD|PASSWD|AUTH)[A-Z0-9_]*)=([^\s"'`]+|"[^"]*"|'[^']*')""",
            )
        private val GRADLE_ARG_REGEX = Regex("[A-Za-z0-9:._=-]+")
        private val GRADLE_TEST_FILTER_REGEX = Regex("[A-Za-z0-9:._=*$-]+")
        private const val REDACTED = "***REDACTED***"
        const val WIP_CHECKPOINT_COMMIT_MESSAGE = "wip(vps): checkpoint before stop"

        /** Stands in the place of the message while uncommitted work is a commit for a short time. */
        private const val PARKED_WORK = "tessera: work that is not committed yet"
        private const val MAX_CONFLICT_LINES = 10
        private const val FETCH_HEAD = "FETCH_HEAD"
        private const val SHORT_SHA = 12
        private const val COMMITTER_NAME = "Tessera VPS"
        internal const val COMMITTER_EMAIL = "vps@tessera.local"
        internal val GIT_IDENTITY = listOf("-c", "user.name=$COMMITTER_NAME", "-c", "user.email=$COMMITTER_EMAIL")
        private val COMMITTER = mapOf("GIT_COMMITTER_NAME" to COMMITTER_NAME, "GIT_COMMITTER_EMAIL" to COMMITTER_EMAIL)
        const val DEFAULT_SHELL_TIMEOUT_SEC = 60
        const val MAX_SHELL_TIMEOUT_SEC = 600
        const val DEFAULT_LIST_MAX = 200
        const val MAX_RG_SEARCH_HITS = 200

        /** The user waits for the first word of the reply. */
        private const val GITHUB_PATIENCE_MS = 15_000L
        const val RG_SEARCH_TRUNCATED_MARKER = "RG_SEARCH_TRUNCATED: more than 200 matches"
        private const val RG_TIMEOUT_SEC = 30L
        /** True when a real `rg` binary answers `--version` on PATH (checked once per JVM). */
        private val JAVA_QUOTE = Regex("""\\Q(.*?)\\E""")
        private val RUST_META = Regex("""[\\.+*?()|\[\]{}^$#&~-]""")

        internal val RIPGREP_AVAILABLE: Boolean by lazy {
            runCatching {
                val p = ProcessBuilder("rg", "--version").redirectErrorStream(true).start()
                p.inputStream.readBytes()
                p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0
            }.getOrDefault(false)
        }
        /** Whole diff the critic may review (split into parts of one context each); bigger is "incomplete review". */
        const val MAX_ADVERSARIAL_DIFF_CHARS = 400_000
        const val OUTPUT_CAP = 16_000
        const val OUTPUT_HEAD = 4_000
        const val OUTPUT_TAIL = 12_000
        /** Chars kept from the cut middle for compiler `e:` lines and assertion/FAILED lines (E2). */
        const val OMITTED_KEY_LINES_RESERVE = 1_000
        /** Head budget reserved for the omission marker plus [OMITTED_KEY_LINES_RESERVE]. */
        private const val OMITTED_MARKER_BUDGET = 1_200
        private val LONG_BUILD_RUNNER_REGEX =
            Regex("""(?:^|[\s;&|(`/])(?:gradlew|gradle|cargo|pytest|mvnw?)(?![\w.-])|\bgo\s+test\b|\b(?:npm|pnpm|yarn)\s+(?:run\s+)?test\b""")
        private val TESTBED_CD_PREFIX_REGEX = Regex("""^\s*cd\s+["']?/testbed(?:/[^\s;&"']*)?["']?\s*&&\s*""")
        private val TESTBED_PATH_PREFIX_REGEX = Regex("""^/testbed/(?=\S)""")
        const val MAX_VERIFY_WAIT_MS = 30_000
        private const val MAX_SCAN_CHARS = 500_000
        private val SKIPPED_DIR_NAMES = setOf(".git", "build", ".gradle", "node_modules")

        /** Leading bytes checked for a NUL. Git uses the same heuristic to call a file binary. */
        private const val BINARY_SNIFF_BYTES = 8_000

        /** True when the first [BINARY_SNIFF_BYTES] bytes of [file] contain a NUL byte. */
        internal fun isBinaryFile(file: File): Boolean =
            file.inputStream().use { it.readNBytes(BINARY_SNIFF_BYTES) }.any { it == 0.toByte() }

        /** True for binary files and for text that is not valid UTF-8, because a read/write round trip would corrupt it. */
        internal fun isBinaryOrNonUtf8(file: File): Boolean {
            if (isBinaryFile(file)) return true
            return try {
                Charsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(file.readBytes()))
                false
            } catch (_: CharacterCodingException) {
                true
            }
        }
        val EXCLUDED_TOOL_CACHE_SEGMENTS: Set<String> = setOf(".local", ".gradle", "build", ".idea", "node_modules", ".git", ".kotlin")
        /** When [warmUp] last brought a mirror up to date, by its path. */
        private val WARMED_AT_NS = java.util.concurrent.ConcurrentHashMap<String, Long>()
        private const val WARM_FOR_NS = 60_000_000_000L
        internal val MIRROR_FETCH_REFSPECS: List<String> = listOf("+refs/heads/*:refs/heads/*", "+refs/tags/*:refs/tags/*")

        /**
         * `git diff -U0` hunk başlıklarından eklenen/değişen satır numaraları. Hunk yoksa null
         * (satır bilgisi yok: dosyanın tamamı kapsama girer).
         */
        internal fun parseAddedLineNumbers(diff: String): Set<Int>? {
            val hunk = Regex("""^@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@""")
            val lines = LinkedHashSet<Int>()
            var sawHunk = false
            for (l in diff.lineSequence()) {
                val m = hunk.find(l) ?: continue
                sawHunk = true
                val start = m.groupValues[1].toInt()
                val count = m.groupValues[2].ifBlank { "1" }.toInt()
                for (i in 0 until count) lines += start + i
            }
            return if (sawHunk) lines else null
        }
        /** Per-worktree temp directory, relative to the worktree root. Its files are never committed. */
        internal const val SHELL_TMP_RELATIVE_DIR = ".tessera/tmp"
        private val SHARED_TMP_PREFIXES = listOf("/tmp", "/var/tmp")
        internal val GIT_ADD_ALL_ARGS: List<String> = listOf("git", "add", "-A")
        // Kotlin 2.x leaves daemon session files in `.kotlin/` (and Gradle in nested `.gradle/`); a repo whose
        // .gitignore predates that got them committed into a job's PR (seen in a field run). Nested copies count too.
        internal val GIT_STATUS_ARGS: List<String> = listOf("git", "status", "--porcelain", "-uall", "-z")

        internal val GIT_UNSTAGE_EXCLUDED_ARGS: List<String> =
            listOf(
                "git", "reset", "-q", "--", ".local", ".gradle", "build", ".idea", ".kotlin",
                ":(glob)**/.kotlin/**", ":(glob)**/.gradle/**",
                "pr-body.md", ":(glob)**/pr-body.md",
                ":(glob)**/*.tmp", ":(glob)**/.tessera-tmp*", ":(glob).tessera-tmp*",
                ":(glob).local/state/gh/**", ":(glob)**/.tessera/tmp/**",
            )
        internal const val ORPHAN_WORKTREE_MAX_AGE_MS: Long = 24L * 60L * 60L * 1000L
        internal val DEFAULT_COMMAND_TIMEOUT_MS: Long = TimeUnit.MINUTES.toMillis(20)
        private val mirrorLocks = ConcurrentHashMap<String, ReentrantLock>()

        internal fun mirrorLockFor(mirror: File): ReentrantLock {
            val key = runCatching { mirror.canonicalPath }.getOrElse { mirror.absolutePath }
            return mirrorLocks.computeIfAbsent(key) { ReentrantLock() }
        }

        internal inline fun <T> withMirrorLock(
            mirror: File,
            block: () -> T,
        ): T {
            val lock = mirrorLockFor(mirror)
            lock.lock()
            try {
                return block()
            } finally {
                lock.unlock()
            }
        }

        internal fun parseLsRemoteSha(
            output: String,
            expectedRef: String,
        ): String {
            for (line in output.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isBlank()) continue
                val parts = trimmed.split(Regex("\\s+"), limit = 2)
                if (parts.size < 2) continue
                if (parts[1].trim() == expectedRef) {
                    val sha = normalizeHeadSha(parts[0])
                    if (sha.isNotBlank()) return sha
                }
            }
            return ""
        }

        const val BLOCKED_MANUAL_PUSH_OR_PR_MESSAGE =
            "Blocked: Do not push or create PRs manually via run_shell. Finish edits and let Tessera's built-in Gradle, Security & Lint Gate, Adversarial Critic, and PR publisher finalize the branch."

        /**
         * Saf etiket hesabı: `v1.4.2` -> `v1.4.3`; null/boş/geçersiz -> `v0.1.0`.
         * `v` öneki korunur; önek yoksa da `v` eklenir.
         */
        fun computeNextPatchTag(latestTag: String?): String {
            val clean = latestTag?.trim().orEmpty()
            if (clean.isBlank()) return "v0.1.0"
            val match = Regex("""^v?(\d+)\.(\d+)\.(\d+)$""").matchEntire(clean) ?: return "v0.1.0"
            val major = match.groupValues[1].toIntOrNull() ?: return "v0.1.0"
            val minor = match.groupValues[2].toIntOrNull() ?: return "v0.1.0"
            val patch = match.groupValues[3].toIntOrNull() ?: return "v0.1.0"
            return "v$major.$minor.${patch + 1}"
        }

        /** PR URL'sinden PR numarasını çıkarır (`.../pull/123`); bulunamazsa 0. */
        fun prNumberFromUrl(prUrl: String?): Int {
            val clean = prUrl?.trim().orEmpty()
            if (clean.isBlank()) return 0
            return Regex("""/pull/(\d+)""")
                .find(clean)
                ?.groupValues
                ?.getOrNull(1)
                ?.toIntOrNull() ?: 0
        }

        fun normalizeChangedPath(rawPath: String): String =
            rawPath
                .trim()
                .removeSurrounding("\"")
                .substringAfterLast(" -> ")
                .trim()
                .removePrefix("./")
                .replace('\\', '/')
                .trimEnd('/')

        fun isExcludedToolOrCachePath(rawPath: String): Boolean {
            val clean = normalizeChangedPath(rawPath)
            if (clean.isBlank()) return false
            if (clean.startsWith("$SHELL_TMP_RELATIVE_DIR/") || clean.contains("/$SHELL_TMP_RELATIVE_DIR/")) return true
            return clean.split('/').any { seg ->
                seg.isNotBlank() && seg.lowercase(Locale.ROOT) in EXCLUDED_TOOL_CACHE_SEGMENTS
            }
        }

        const val EMPTY_TREE_HASH = "4b825dc642cb6eb9a060e54bf8d69288fbee4904"

        const val PLAYWRIGHT_ABSENT_MESSAGE =
            "verify_web_ui UNAVAILABLE: Playwright/Chromium yok. Headless Chromium (playwright) PATH'te değil " +
                "veya PLAYWRIGHT_BROWSERS_PATH altında tarayıcı bulunamadı. UI doğrulaması atlandı."

        /** Draft PR gövdesine yazılan sabit başlıklı kontrol listesi. */
        fun renderSecurityChecklist(
            gitleaks: String,
            actionlint: String,
            gradle: String,
            ktlint: String = "not run",
        ): String =
            buildString {
                appendLine("## Security & Lint Gate")
                append("- Gitleaks: ").appendLine(gitleaks.ifBlank { "not run" })
                append("- Actionlint: ").appendLine(actionlint.ifBlank { "not run" })
                append("- KtLint: ").appendLine(ktlint.ifBlank { "not run" })
                append(if (gradle.startsWith("Cargo") || gradle.startsWith("Godot")) "- Tests: " else "- Gradle: ").append(gradle.ifBlank { "not run" })
            }

        private val SECRET_ENV = Regex("TOKEN|SECRET|PASSWORD|PASSWD|CREDENTIAL|API_KEY|APIKEY|PRIVATE_KEY|_KEY$", RegexOption.IGNORE_CASE)

        /** Environment names that carry credentials and are stripped from child processes. */
        fun isSecretEnvName(name: String): Boolean = SECRET_ENV.containsMatchIn(name)

        fun isSafeRepository(repo: String): Boolean =
            Regex("^[A-Za-z0-9][A-Za-z0-9_.-]{0,99}/[A-Za-z0-9][A-Za-z0-9_.-]{0,99}$")
                .matches(repo) && repo.split('/').none { it.endsWith('.') || it.endsWith(".lock") }

        fun isSafeBranch(branch: String): Boolean =
            Regex("^[A-Za-z0-9][A-Za-z0-9._/+@-]{0,239}$").matches(branch) && !branch.startsWith('-') &&
                !branch.startsWith("refs/") && branch.none { it.isISOControl() || it.isWhitespace() || it == '\\' } &&
                !branch.contains("..") && !branch.contains("@{") && !branch.contains("//") &&
                !branch.endsWith('/') && !branch.endsWith('.') && !branch.endsWith(".lock") &&
                branch.split('/').none { it.isBlank() || it.startsWith('.') }

        private fun isSafeChangedPath(path: String): Boolean {
            val clean = path.removePrefix("./").replace('\\', '/')
            return clean.isNotBlank() && !clean.startsWith('/') && clean.split('/').none { it == ".." }
        }

        private fun toolPathArgument(path: String): String = if (path.startsWith('-')) "./$path" else path

        private fun findingStatus(status: String): String =
            when {
                status.startsWith("fail") -> "fail"
                status.startsWith("warn") -> "warn"
                status.startsWith("inconclusive") -> "inconclusive"
                status.startsWith("skipped") -> "skipped"
                status.startsWith("pass") -> "pass"
                else -> "unknown"
            }

        private fun mirrorName(repo: String): String = repo.replace('/', '-') + "-mirror.git"

        fun isWorkflowPath(path: String): Boolean {
            val clean =
                path
                    .substringAfterLast(" -> ")
                    .trim()
                    .removePrefix("./")
                    .replace('\\', '/')
                    .lowercase()
            return clean.startsWith(".github/workflows/") && (clean.endsWith(".yml") || clean.endsWith(".yaml"))
        }

        private fun isMissingExecutable(text: String): Boolean {
            val t = text.lowercase()
            return t.contains("cannot run program") ||
                t.contains("no such file or directory") ||
                t.contains("command not found") ||
                t.contains("error=2")
        }

        private fun looksLikeLeakSignal(output: String): Boolean {
            val t = output.lowercase()
            if (t.contains("unknown flag") || t.contains("usage:") || t.contains("error:")) return false
            return t.contains("leak")
        }

        private fun isGitleaksRedactedToken(value: String): Boolean {
            val v = value.trim()
            if (v.isBlank()) return true
            if (v.equals("REDACTED", ignoreCase = true)) return true
            if (v.contains("***REDACTED***")) return true
            return false
        }

        /**
         * Gitleaks JSON raporundan yalnızca dosya/satır/kural/açıklama alır.
         * `Secret` ve `Match` alanları çıktıya hiç kopyalanmaz.
         * Placeholder değerler (example, changeme, …) gerçek sır sayılmaz.
         */
        internal fun parseGitleaksFindings(
            raw: String,
            scanRoot: File? = null,
        ): List<String>? {
            val body = extractJsonArrayOrObject(raw) ?: return null
            val arr =
                when {
                    body.trimStart().startsWith("[") -> {
                        runCatching { JSONArray(body) }.getOrNull() ?: return null
                    }

                    else -> {
                        val obj = runCatching { JSONObject(body) }.getOrNull() ?: return null
                        obj.optJSONArray("findings") ?: obj.optJSONArray("Leaks") ?: return null
                    }
                }
            val rootPrefix = scanRoot?.canonicalFile?.path?.replace('\\', '/')
            val lines = ArrayList<String>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val secretValue = obj.optString("Secret").ifBlank { obj.optString("Match") }
                if (!isGitleaksRedactedToken(secretValue) &&
                    com.suarez.coder.orchestrator.SecretScanner
                        .isPlaceholder(secretValue)
                ) {
                    continue
                }
                val file = relativizeScanPath(obj.optString("File"), rootPrefix)
                val line = obj.optInt("StartLine", 0)
                val rule = redactShellOutput(obj.optString("RuleID")).take(80).ifBlank { "unknown" }
                val desc = redactShellOutput(obj.optString("Description")).take(160).ifBlank { "secret" }
                lines += "Gitleaks BLOCKED $file:$line rule=$rule desc=$desc secret=***REDACTED***"
            }
            return lines
        }

        private fun relativizeScanPath(
            file: String,
            rootPrefix: String?,
        ): String {
            var rel = file.replace('\\', '/')
            if (!rootPrefix.isNullOrBlank() && rel.startsWith(rootPrefix)) {
                rel = rel.removePrefix(rootPrefix).removePrefix("/")
            }
            rel = rel.removePrefix("paths/")
            rel = redactShellOutput(rel).take(200)
            return rel.ifBlank { "(diff)" }
        }

        private fun extractJsonObject(raw: String): JSONObject? {
            val start = raw.indexOf('{')
            val end = raw.lastIndexOf('}')
            if (start < 0 || end <= start) return null
            return runCatching { JSONObject(raw.substring(start, end + 1)) }.getOrNull()
        }

        private fun extractJsonArrayOrObject(raw: String): String? {
            val arr = raw.indexOf('[')
            val obj = raw.indexOf('{')
            val start =
                when {
                    arr >= 0 && (obj < 0 || arr < obj) -> arr
                    obj >= 0 -> obj
                    else -> return null
                }
            val end = if (raw[start] == '[') raw.lastIndexOf(']') else raw.lastIndexOf('}')
            if (end <= start) return null
            return raw.substring(start, end + 1)
        }

        private fun jsonStrings(arr: JSONArray?): List<String> {
            if (arr == null || arr.length() == 0) return emptyList()
            val out = ArrayList<String>()
            for (i in 0 until arr.length().coerceAtMost(20)) {
                val v = arr.opt(i) ?: continue
                val text =
                    when (v) {
                        is String -> v
                        is JSONObject -> v.optString("text").ifBlank { v.toString() }
                        else -> v.toString()
                    }
                if (text.isBlank()) continue
                out += redactShellOutput(text).take(300)
            }
            return out
        }

        internal val PLAYWRIGHT_SNIPPET =
            """
            import json, sys

            def host_ok(url):
                try:
                    from urllib.parse import urlparse
                    parsed = urlparse(url)
                    if parsed.scheme == "file":
                        return True
                    if parsed.scheme != "http":
                        return False
                    host = (parsed.hostname or "").lower()
                    return host in ("127.0.0.1", "localhost")
                except Exception:
                    return False

            def main():
                target = sys.argv[1]
                wait_ms = int(sys.argv[2]) if len(sys.argv) > 2 else 1500
                shot = sys.argv[3] if len(sys.argv) > 3 else ""
                width = int(sys.argv[4]) if len(sys.argv) > 4 else 1280
                try:
                    from playwright.sync_api import sync_playwright
                except Exception as exc:
                    sys.stdout.write("PLAYWRIGHT_ABSENT: " + type(exc).__name__)
                    return 2
                console_errors = []
                page_errors = []
                http_failures = []
                try:
                    with sync_playwright() as p:
                        browser = p.chromium.launch(headless=True)
                        try:
                            page = browser.new_page(viewport={"width": width, "height": 844 if width < 600 else 720})
                            page.on("console", lambda msg: console_errors.append(str(getattr(msg, "text", msg))[:300]) if getattr(msg, "type", "") == "error" else None)
                            page.on("pageerror", lambda err: page_errors.append(str(err)[:300]))
                            def on_response(resp):
                                try:
                                    if resp.status >= 400:
                                        http_failures.append({"url": str(resp.url)[:300], "status": int(resp.status)})
                                except Exception:
                                    pass
                            page.on("response", on_response)
                            def on_route(route):
                                if host_ok(route.request.url):
                                    route.continue_()
                                else:
                                    route.abort()
                            page.route("**/*", on_route)
                            page.goto(target, wait_until="load", timeout=max(wait_ms + 4000, 8000))
                            if wait_ms > 0:
                                page.wait_for_timeout(wait_ms)
                            overflow = page.evaluate(
                                "() => {"
                                "const doc = document.documentElement;"
                                "const overflowX = doc.scrollWidth > window.innerWidth + 1;"
                                "const overflowY = doc.scrollHeight > window.innerHeight + 1;"
                                "const offenders = [];"
                                "const nodes = document.body ? document.body.querySelectorAll('*') : [];"
                                "for (const el of nodes) {"
                                "const r = el.getBoundingClientRect();"
                                "if (r.right > window.innerWidth + 1 || r.left < -1) {"
                                "offenders.push(el.id ? ('#' + el.id) : el.tagName.toLowerCase());"
                                "if (offenders.length >= 8) break;"
                                "}"
                                "}"
                                "return {overflowX: overflowX, overflowY: overflowY, offenders: offenders};"
                                "}"
                            ) or {}
                            if shot:
                                page.screenshot(path=shot, full_page=False)
                        finally:
                            browser.close()
                    sys.stdout.write(json.dumps({
                        "ok": True,
                        "consoleErrors": console_errors[:20],
                        "pageErrors": page_errors[:20],
                        "httpFailures": http_failures[:20],
                        "overflowX": bool(overflow.get("overflowX")),
                        "overflowY": bool(overflow.get("overflowY")),
                        "offenders": (overflow.get("offenders") or [])[:8],
                    }))
                    return 0
                except Exception as exc:
                    msg = str(exc)
                    lowered = msg.lower()
                    if "executable doesn't exist" in lowered or "playwright" in lowered or "browsertype.launch" in lowered:
                        sys.stdout.write("PLAYWRIGHT_ABSENT: " + msg[:240])
                        return 2
                    sys.stdout.write("PLAYWRIGHT_ERROR: " + msg[:400])
                    return 1

            if __name__ == "__main__":
                sys.exit(main())
            """.trimIndent()

        private val GIT_FETCH_REFSPEC_HINT_REGEX =
            Regex(
                """\bgit\b.*\bfetch\b.*:""",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
            )
        private val ENV_ASSIGN_REGEX = Regex("""^[A-Za-z_][A-Za-z0-9_]*=.*$""")

        /**
         * Seen in a job: `python3 -m pip install --break-system-packages torch`, for one small script. It also took the
         * system's own setuptools away, because torch wanted a newer one.
         */
        private fun changesServerPython(
            tokens: List<String>,
            asWritten: List<String>,
        ): Boolean =
            SERVER_PYTHON.matches(tokens.first()) &&
                "install" in tokens &&
                asWritten.any { it == "--break-system-packages" || it.startsWith("PIP_BREAK_SYSTEM_PACKAGES=") } &&
                tokens.none { PIP_PLACE.containsMatchIn(it) }

        /**
         * True for a command that adds or removes packages of the server itself. Seen in a job that made slides:
         * `apt-get install -y libreoffice-impress`, 106 packages on a machine that other programs share.
         * Looking, `apt-get download` and unpacking with `dpkg -x` change nothing there.
         */
        private fun changesServerPackages(tokens: List<String>): Boolean {
            val rest = tokens.drop(1)
            return when (tokens.first().substringAfterLast('/').lowercase()) {
                "apt", "apt-get", "aptitude", "snap" -> rest.any { it in PACKAGE_CHANGES } && rest.none { it in DRY_RUNS }
                "dpkg" -> rest.any { it in DPKG_CHANGES }
                else -> false
            }
        }

        private val PACKAGE_CHANGES = setOf("install", "reinstall", "remove", "purge", "autoremove", "autopurge", "upgrade", "full-upgrade", "dist-upgrade", "safe-upgrade", "build-dep", "refresh")
        private val DRY_RUNS = setOf("-s", "--simulate", "--dry-run", "--just-print", "--download-only", "-d")
        private val DPKG_CHANGES = setOf("-i", "--install", "-r", "--remove", "-P", "--purge", "--unpack", "--configure")
        private val PACKAGES_BY_NAME = Regex("""\b(?:apt|apt-get|aptitude|dpkg|snap)\b""", RegexOption.IGNORE_CASE)

        /** True when the user speaks of the server's packages themselves, as in "apt ile kur". */
        internal fun speaksOfPackages(words: String): Boolean = PACKAGES_BY_NAME.containsMatchIn(words)

        private val SERVER_PYTHON = Regex("""(?:/usr/(?:local/)?bin/)?(?:pip|python)[\d.]*""")
        private val PIP_PLACE = Regex("""^(?:--user|-t|--target|--prefix|--root)(?:=|$)""")

        /**
         * Returns a rejection reason for host-escape / destructive shell commands,
         * direct push / PR creation bypassing Security & Lint Gate and Critic, or
         * checked-out branch fetch refspecs that fail with exit=128.
         * Normal dev commands (git status/diff/log, rg, gradle, python3, …) return null.
         */
        fun shellBlockReason(
            command: String,
            checkedOutBranches: Collection<String> = emptySet(),
            mayChangePackages: Boolean = false,
        ): String? {
            val collapsed =
                command
                    .replace(Regex("[\\t\\r\\n]+"), " ")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                    .lowercase()
            if (collapsed.isBlank()) return null
            if (isCatastrophicRm(collapsed)) return "rm -rf / veya ~ yasak"
            if (Regex("""(?:^|[;&|`(])\s*sudo\s+""").containsMatchIn(collapsed)) return "sudo yasak"
            if (Regex("""(?:^|[;&|`(])\s*systemctl\s+""").containsMatchIn(collapsed)) return "systemctl yasak"
            if (Regex("""(?:^|[;&|`(])\s*shutdown\b""").containsMatchIn(collapsed)) return "shutdown yasak"
            if (Regex("""(?:^|[;&|`(])\s*reboot\b""").containsMatchIn(collapsed)) return "reboot yasak"
            if (Regex("""(?:^|[;&|`(])\s*mkfs(?:\b|\.)""").containsMatchIn(collapsed)) return "mkfs yasak"
            if (Regex("""\bdd\s+if=""").containsMatchIn(collapsed)) return "dd if= yasak"
            if (collapsed.contains("/etc/shadow") || collapsed.contains("/root/.ssh")) {
                return "/etc/shadow veya /root/.ssh okunamaz"
            }

            val segments = splitShellCommandSegments(command)
            for (rawTokens in segments) {
                val tokens = stripLeadingEnv(rawTokens)
                if (tokens.isEmpty()) continue
                val exe = tokens.first().substringAfterLast('/').lowercase()
                if (exe == "git") {
                    val (sub, subArgs) = parseGitSubcommand(tokens.drop(1)) ?: continue
                    if (sub == "config" && subArgs.any { it.equals("--global", ignoreCase = true) }) {
                        return "git config --global yasak; yalnızca worktree-yerel yapılandırma kullanılabilir"
                    }
                    if (sub == "push") {
                        val lowerArgs = subArgs.map { it.lowercase() }
                        val isForceOrMain =
                            "--force" in lowerArgs ||
                                "--force-with-lease" in lowerArgs ||
                                lowerArgs.any { it == "-f" || (it.startsWith("-") && !it.startsWith("--") && 'f' in it.drop(1)) } ||
                                lowerArgs.any {
                                    it == "main" ||
                                        it == "master" ||
                                        it.endsWith(":main") ||
                                        it.endsWith(":master") ||
                                        it.endsWith(":refs/heads/main") ||
                                        it.endsWith(":refs/heads/master")
                                }
                        return if (isForceOrMain) {
                            "$BLOCKED_MANUAL_PUSH_OR_PR_MESSAGE (red-line: force/main push forbidden)"
                        } else {
                            BLOCKED_MANUAL_PUSH_OR_PR_MESSAGE
                        }
                    }
                    if (sub == "fetch" && checkedOutBranches.isNotEmpty()) {
                        checkedOutFetchConflictReason(subArgs, checkedOutBranches)?.let { return it }
                    }
                } else if (exe == "pkill" || exe == "killall") {
                    return "$exe bu makinedeki başka işlerin süreçlerini de öldürür; süresi dolan komut zaten başlattıklarıyla birlikte durdurulur, kendi başlattığın süreci numarasıyla durdur (kill <pid>)"
                } else if (changesServerPython(tokens, rawTokens)) {
                    return "bu, sunucunun kendi Python'unu değiştirir ve başka programları bozabilir; --user ekle: paketler yalnızca bu işin klasörüne kurulur ve python3 onları bulur"
                } else if (!mayChangePackages && changesServerPackages(tokens)) {
                    return "bu, sunucunun kendi paketlerini değiştirir ve makineyi paylaşan başka programları bozabilir. Önce `command -v` ile hazır olana bak; yoksa paketi yalnız bu işe aç: apt-get download <paket> && dpkg -x <paket>*.deb .tessera/tmp/pkg. Kullanıcı sunucuya kurulmasını isterse \"apt ile kur\" yazması yeter"
                } else if ((exe == "gradlew" || exe == "gradle") && tokens.any { it == "--stop" }) {
                    return "gradle --stop başka işlerin derleme sunucusunu da kapatır; buna gerek yok"
                } else if (exe == "gh") {
                    val positionals = extractGhPositionals(tokens.drop(1))
                    if (positionals.size >= 2 &&
                        positionals[0].equals("pr", ignoreCase = true) &&
                        (positionals[1].equals("create", ignoreCase = true) || positionals[1].equals("merge", ignoreCase = true))
                    ) {
                        return BLOCKED_MANUAL_PUSH_OR_PR_MESSAGE
                    }
                } else if ((exe == "bash" || exe == "sh" || exe == "zsh") && tokens.size >= 3) {
                    val cIdx = tokens.indexOfFirst { it == "-c" || it == "-lc" || it == "-cl" }
                    if (cIdx >= 0 && cIdx + 1 < tokens.size) {
                        shellBlockReason(tokens[cIdx + 1], checkedOutBranches, mayChangePackages)?.let { return it }
                    }
                }
            }
            return null
        }

        /**
         * Extra text for a blocked shared temp path (`/tmp`, `/var/tmp`). It names the `$TMPDIR` replacement, so the
         * worker retries with a path that works instead of repeating the blocked command.
         */
        internal fun sharedTmpHint(path: String): String =
            if (SHARED_TMP_PREFIXES.any { path == it || path.startsWith("$it/") }) {
                " Geçici dosya için $path yerine \$TMPDIR kullanın (worktree içi: $SHELL_TMP_RELATIVE_DIR)."
            } else {
                ""
            }

        /**
         * Rejects filesystem operands which resolve outside the assigned job worktree.
         * Heredoc bodies and the search pattern / sed script / echo text of rg, grep, sed, awk and echo are data, not
         * operands, so `rg "/v2/jobs"` passes. Every other word, quoted or not, is still checked: `cat "/etc/passwd"` is blocked.
         * Code for another interpreter has a rule of its own, see [ScriptPaths].
         */
        internal fun shellWorktreeBlockReason(
            command: String,
            worktreeRoot: File,
            alsoAllowed: List<File> = emptyList(),
        ): String? {
            val root = worktreeRoot.canonicalFile
            val rootPrefix = root.path + File.separator
            val others = alsoAllowed.map { it.canonicalFile }
            // A slash behind `*`, `?` or `]` goes on with a relative pattern such as `*/build/*`.
            val absolutePath = Regex("""(?<![A-Za-z0-9_+.-]:)(?<![A-Za-z0-9_.:/*?\]-])/(?:[A-Za-z0-9._-]+(?:/[A-Za-z0-9._-]+)*)""")
            val isInside = { file: File -> file == root || file.path.startsWith(rootPrefix) || others.any(file::startsWith) }
            val (shell, programs) = ScriptPaths.split(command)
            programs.forEach { code -> ScriptPaths.blockReason(code, root, isInside)?.let { return it } }
            for (tokens in splitShellCommandSegmentsDetailed(stripHeredocBodies(shell))) {
                val words = tokens.map { it.text }
                val leadingEnvCount = words.takeWhile { ENV_ASSIGN_REGEX.matches(it) }.size
                val dataIndexes = searchPatternOperandIndexes(tokens, leadingEnvCount) + filePatternIndexes(words, leadingEnvCount)
                for ((tokenIndex, rawToken) in words.withIndex()) {
                    val token = rawToken.trim()
                    if (
                        token.isEmpty() ||
                        tokenIndex < leadingEnvCount ||
                        tokenIndex in dataIndexes ||
                        isCdToNowhere(words, leadingEnvCount, tokenIndex) ||
                        WorktreeShellAllowlist.isDevNullRedirection(words, tokenIndex) ||
                        WorktreeShellAllowlist.isStreamOption(words, tokenIndex)
                    ) {
                        continue
                    }
                    if (ScriptPaths.isCode(words, leadingEnvCount, tokenIndex)) {
                        ScriptPaths.blockReason(token, root, isInside)?.let { return it }
                        continue
                    }
                    val dockerHost = WorktreeShellAllowlist.dockerVolumeHost(words, tokenIndex)
                    if (dockerHost != null) {
                        if (!WorktreeShellAllowlist.isDockerHostInsideWorktree(dockerHost, root)) {
                            return "Docker volume host yolu worktree dışında: $dockerHost"
                        }
                        continue
                    }
                    if (
                        token == "~" ||
                        token.startsWith("~/") ||
                        token == "\$HOME" ||
                        token == "\${HOME}" ||
                        token.contains("\$HOME/") ||
                        token.contains("\${HOME}/")
                    ) {
                        return "Worktree dışındaki home dizinine erişim yasak"
                    }
                    if (
                        token == ".." ||
                        token.endsWith("/..") ||
                        Regex("""(?:^|[=:\"'])(?:\.\./|\.\.\\)""").containsMatchIn(token) ||
                        token.startsWith("../")
                    ) {
                        return "Worktree dışına path traversal yasak"
                    }
                    if (token.trimStart('>', '<') == "/" || ROOT_GLOB.containsMatchIn(token)) return "Worktree dışındaki / yoluna erişim yasak"
                    val relativeCandidate = token.substringAfterLast('=', token).trimStart('>', '<')
                    if (
                        !relativeCandidate.startsWith("/") &&
                        !relativeCandidate.contains("://") &&
                        (relativeCandidate.contains('/') || relativeCandidate == "..")
                    ) {
                        val resolved = runCatching { File(root, relativeCandidate).canonicalFile }.getOrNull()
                        if (resolved != null && resolved != root && !resolved.path.startsWith(rootPrefix)) {
                            return "Worktree dışındaki yola erişim yasak: $relativeCandidate"
                        }
                    }
                    // `${TMPDIR}/x` names the worktree temp dir like `$TMPDIR/x` does; the scan needs the braces dropped.
                    val scanned = token.replace("\${TMPDIR}", "\$TMPDIR").replace("\${TOOLBOX}", "\$TOOLBOX")
                    for (match in absolutePath.findAll(scanned)) {
                        val candidate = match.value.trimEnd(',', ':', '.', ']', '}')
                        if (candidate == "/") return "Worktree dışındaki / yoluna erişim yasak"
                        val resolved = runCatching { File(candidate).canonicalFile }.getOrNull() ?: continue
                        if (!isInside(resolved)) {
                            return "Worktree dışındaki yola erişim yasak: $candidate${sharedTmpHint(candidate)}"
                        }
                    }
                }
            }
            return null
        }

        private val SEARCH_COMMANDS = setOf("rg", "grep", "egrep", "fgrep", "ag")
        private val SCRIPT_COMMANDS = setOf("sed", "awk", "gawk")
        private val DATA_COMMANDS = setOf("echo", "printf")
        private val SEARCH_PATTERN_OPTIONS = setOf("-e", "--regexp")
        private val SEARCH_VALUE_OPTIONS =
            setOf("-A", "-B", "-C", "-m", "-g", "-t", "-T", "--glob", "--type", "--max-count", "--context")
        private val SCRIPT_PATTERN_OPTIONS = setOf("-e", "-F", "--field-separator")
        private val SCRIPT_VALUE_OPTIONS = setOf("-f")
        private val REDIRECT_OPERATOR_REGEX = Regex("""^[0-9&]*[<>]+&?$""")

        private val FILE_PATTERN_OPTIONS =
            mapOf(
                "rg" to setOf("-g", "--glob", "--iglob"),
                "find" to setOf("-name", "-iname", "-path", "-ipath", "-wholename", "-iwholename", "-regex", "-iregex"),
            )

        /** Indexes of the values of options such as `rg --glob` and `find -path`. They choose among files and open none. */
        private fun filePatternIndexes(
            words: List<String>,
            exeIndex: Int,
        ): Set<Int> {
            val options = FILE_PATTERN_OPTIONS[words.getOrNull(exeIndex)?.substringAfterLast('/')] ?: return emptySet()
            return (exeIndex + 2 until words.size).filterTo(HashSet()) { words[it - 1] in options }
        }

        /** `cd /workspace 2>/dev/null; …`: models guess a folder that is not there. The cd fails, and the rest runs in the worktree. */
        private fun isCdToNowhere(
            words: List<String>,
            exeIndex: Int,
            index: Int,
        ): Boolean = index == exeIndex + 1 && words[exeIndex] == "cd" && PLAIN_ABSOLUTE_PATH.matches(words[index]) && !File(words[index]).exists()

        // Such as `/*/passwd`.
        private val ROOT_GLOB = Regex("""(?:^|=)[<>&0-9]*/[*?\[{]\S*$""")
        private val PLAIN_ABSOLUTE_PATH = Regex("""/[\w.-]+(?:/[\w.-]+)*/?""")

        /**
         * Indexes of words that are search patterns, sed/awk scripts or echo/printf text, not filesystem operands.
         * For rg/grep/sed/awk that is the first positional word and the value of a pattern option (-e, --regexp).
         * For echo/printf every positional word. Redirection targets and all other words stay subject to the path check.
         */
        private fun searchPatternOperandIndexes(
            tokens: List<ShellToken>,
            exeIndex: Int,
        ): Set<Int> {
            val exe = tokens.getOrNull(exeIndex)?.text?.substringAfterLast('/')?.lowercase() ?: return emptySet()
            val patternOpts: Set<String>
            val valueOpts: Set<String>
            val dataOnly: Boolean
            when (exe) {
                in SEARCH_COMMANDS -> {
                    patternOpts = SEARCH_PATTERN_OPTIONS
                    valueOpts = SEARCH_VALUE_OPTIONS
                    dataOnly = false
                }

                in SCRIPT_COMMANDS -> {
                    patternOpts = SCRIPT_PATTERN_OPTIONS
                    valueOpts = SCRIPT_VALUE_OPTIONS
                    dataOnly = false
                }

                in DATA_COMMANDS -> {
                    patternOpts = emptySet()
                    valueOpts = emptySet()
                    dataOnly = true
                }

                else -> return emptySet()
            }
            val out = HashSet<Int>()
            var havePositional = false
            var redirectTarget = false
            var nextIsPattern = false
            var nextIsValue = false
            for (i in exeIndex + 1 until tokens.size) {
                val word = tokens[i].text
                when {
                    redirectTarget -> redirectTarget = false
                    REDIRECT_OPERATOR_REGEX.matches(word) -> redirectTarget = true
                    word.contains('<') || word.contains('>') -> Unit
                    nextIsPattern -> {
                        out += i
                        nextIsPattern = false
                        havePositional = true
                    }

                    nextIsValue -> nextIsValue = false
                    word.startsWith("--") && word.contains('=') && word.substringBefore('=') in patternOpts -> {
                        out += i
                        havePositional = true
                    }

                    word.startsWith("-") && word.length > 1 -> {
                        if (word in patternOpts) {
                            nextIsPattern = true
                        } else if (word in valueOpts) {
                            nextIsValue = true
                        }
                    }

                    dataOnly || !havePositional -> {
                        out += i
                        havePositional = true
                    }
                }
            }
            return out
        }

        private val HEREDOC_START_REGEX = Regex("""(?<!<)<<(?!<)-?\s*(['"]?)([A-Za-z_][A-Za-z0-9_]*)\1""")
        private val HEREDOC_INTERPRETER_REGEX =
            Regex("""(?<![\w./-])(sh|bash|zsh|dash|ksh|python\d?|node|ruby|perl|php|ssh|eval|source)(?![\w.-])""")

        /**
         * Removes heredoc bodies before the path check: their lines are data for the consuming command, not shell words.
         * A body is kept when the consumer is an interpreter (the body is code), when the delimiter is unquoted and the
         * body contains `$` or a backtick (substitutions still run), or when the heredoc is never closed.
         */
        internal fun stripHeredocBodies(command: String): String {
            if (!command.contains("<<")) return command
            val out = StringBuilder()
            var pending: MutableList<String>? = null
            var terminator = ""
            var quoted = false
            for (line in command.split('\n')) {
                val body = pending
                if (body != null) {
                    if (line.trim() == terminator) {
                        val inert = quoted || body.none { it.contains('$') || it.contains('`') }
                        if (!inert) body.forEach { out.append(it).append('\n') }
                        out.append(line).append('\n')
                        pending = null
                    } else {
                        body.add(line)
                    }
                    continue
                }
                out.append(line).append('\n')
                val m = HEREDOC_START_REGEX.find(line) ?: continue
                if (HEREDOC_INTERPRETER_REGEX.containsMatchIn(line.substring(0, m.range.first))) continue
                pending = mutableListOf()
                terminator = m.groupValues[2]
                quoted = m.groupValues[1].isNotEmpty()
            }
            pending?.forEach { out.append(it).append('\n') }
            return out.toString()
        }

        /** True only when the repository has at least one GitHub Actions workflow definition. */
        internal fun hasGitHubWorkflows(worktreeRoot: File): Boolean {
            val workflows = File(worktreeRoot, ".github/workflows")
            if (!workflows.isDirectory) return false
            return workflows.listFiles()?.any {
                it.isFile && (it.name.endsWith(".yml", ignoreCase = true) || it.name.endsWith(".yaml", ignoreCase = true))
            } == true
        }

        private fun checkedOutFetchConflictReason(
            fetchArgs: List<String>,
            checkedOutBranches: Collection<String>,
        ): String? {
            val branchSet = checkedOutBranches.map { it.trim() }.filter { it.isNotBlank() }.toSet()
            if (branchSet.isEmpty()) return null
            for (arg in fetchArgs) {
                if (arg.startsWith("-")) continue
                if (arg.contains("://") || Regex("""^[A-Za-z0-9_.-]+@[^:]+:""").containsMatchIn(arg)) continue
                val colon = arg.indexOf(':')
                if (colon < 0) continue
                val dstRaw = arg.substring(colon + 1).trim().removePrefix("+")
                if (dstRaw.isBlank() || dstRaw.startsWith("refs/remotes/") || dstRaw.startsWith("refs/tags/")) continue
                val dstBranch = dstRaw.removePrefix("refs/heads/")
                if (dstBranch in branchSet) {
                    val src =
                        arg
                            .substring(0, colon)
                            .trim()
                            .removePrefix("+")
                            .removePrefix("refs/heads/")
                            .ifBlank { dstBranch }
                    return "Blocked: refusing to fetch into currently checked-out branch '$dstBranch' (exit=128). " +
                        "Use 'git fetch origin $src' instead (without refspec overwrite)."
                }
            }
            return null
        }

        private fun stripLeadingEnv(tokens: List<String>): List<String> {
            var idx = 0
            while (idx < tokens.size && ENV_ASSIGN_REGEX.matches(tokens[idx])) idx++
            if (idx < tokens.size && tokens[idx].substringAfterLast('/').equals("env", ignoreCase = true)) {
                idx++
                while (idx < tokens.size && (tokens[idx].startsWith("-") || ENV_ASSIGN_REGEX.matches(tokens[idx]))) idx++
            }
            return tokens.drop(idx)
        }

        private fun parseGitSubcommand(args: List<String>): Pair<String, List<String>>? {
            var i = 0
            while (i < args.size) {
                val tok = args[i]
                when {
                    tok == "-C" || tok == "-c" || tok == "--git-dir" || tok == "--work-tree" || tok == "--namespace" -> {
                        i += 2
                    }

                    tok.startsWith("-C") || tok.startsWith("-c") || tok.startsWith("-") -> {
                        i++
                    }

                    else -> {
                        return tok.lowercase() to args.drop(i + 1)
                    }
                }
            }
            return null
        }

        private fun extractGhPositionals(args: List<String>): List<String> {
            val positionals = ArrayList<String>(4)
            var i = 0
            while (i < args.size) {
                val tok = args[i]
                when {
                    tok == "--" -> {
                        positionals.addAll(args.drop(i + 1))
                        break
                    }

                    tok in
                        setOf(
                            "-R",
                            "--repo",
                            "-H",
                            "--hostname",
                            "-B",
                            "--base",
                            "-H",
                            "--head",
                            "-t",
                            "--title",
                            "-b",
                            "--body",
                            "-F",
                            "--body-file",
                            "-f",
                            "--jq",
                            "-q",
                        ) -> {
                        i += 2
                    }

                    tok.startsWith("-") -> {
                        i++
                    }

                    else -> {
                        positionals += tok
                        i++
                    }
                }
            }
            return positionals
        }

        private data class ShellToken(
            val text: String,
            val quoted: Boolean,
        )

        private fun splitShellCommandSegments(command: String): List<List<String>> =
            splitShellCommandSegmentsDetailed(command).map { seg -> seg.map { it.text } }

        /** Like [splitShellCommandSegments], but records whether each word contained quoted text. */
        private fun splitShellCommandSegmentsDetailed(command: String): List<List<ShellToken>> {
            val segments = ArrayList<List<ShellToken>>()
            var curSegment = ArrayList<ShellToken>()
            val curTok = StringBuilder()
            var curQuoted = false
            var quote: Char = '\u0000'
            var i = 0

            fun flushTok() {
                if (curTok.isNotEmpty()) {
                    curSegment += ShellToken(curTok.toString(), curQuoted)
                    curTok.setLength(0)
                }
                curQuoted = false
            }

            fun flushSeg() {
                flushTok()
                if (curSegment.isNotEmpty()) {
                    segments += curSegment
                    curSegment = ArrayList()
                }
            }

            while (i < command.length) {
                val c = command[i]
                if (quote != '\u0000') {
                    if (c == '\\' && quote == '"' && i + 1 < command.length) {
                        curTok.append(command[i + 1])
                        i += 2
                        continue
                    }
                    if (c == quote) {
                        quote = '\u0000'
                    } else {
                        curTok.append(c)
                    }
                    i++
                    continue
                }
                when (c) {
                    '\\' -> {
                        if (i + 1 < command.length) {
                            curTok.append(command[i + 1])
                            i += 2
                        } else {
                            i++
                        }
                    }

                    '\'', '"' -> {
                        quote = c
                        curQuoted = true
                        i++
                    }

                    ';', '\n', '|', '&', '(', ')', '`' -> {
                        if ((c == '|' || c == '&') && i + 1 < command.length && command[i + 1] == c) {
                            i += 2
                        } else {
                            i++
                        }
                        flushSeg()
                    }

                    else -> {
                        if (c.isWhitespace()) {
                            flushTok()
                        } else {
                            curTok.append(c)
                        }
                        i++
                    }
                }
            }
            flushSeg()
            return segments
        }

        private fun isCatastrophicRm(collapsed: String): Boolean {
            if (!Regex("""\brm\b""").containsMatchIn(collapsed)) return false
            val hasRecursive = Regex("""\brm\b[^;&|]*(?:\s-[a-z]*r[a-z]*\b|--recursive)""").containsMatchIn(collapsed)
            if (!hasRecursive) return false
            return Regex("""\brm\b[^;&|]*(?:\s~(?:/|\s|$)|\s/(?:\s|$|\*))""").containsMatchIn(collapsed)
        }

        /**
         * Keeps the first [head] and last [tail] characters so error tails survive. The omitted middle still
         * contributes its Kotlin `e:` diagnostics and assertion/FAILED lines (E2), within a small reserved budget.
         */
        fun capCombinedOutput(
            text: String,
            maxChars: Int = OUTPUT_CAP,
            head: Int = OUTPUT_HEAD,
            tail: Int = OUTPUT_TAIL,
        ): String {
            if (text.length <= maxChars) return text
            val tailLen = tail.coerceAtMost(maxChars)
            val tailText = text.takeLast(tailLen)
            // Head shrinks just enough to leave room for the marker and the preserved key lines.
            val headLen = minOf(head, (maxChars - tailLen - OMITTED_MARKER_BUDGET).coerceAtLeast(0))
            val headText = text.take(headLen)
            val omitted = text.length - headLen - tailLen
            val keyLines = keyDiagnosticLines(text.substring(headLen, text.length - tailLen))
            val keyBlock =
                if (keyLines.isEmpty()) "" else "…[key lines from omitted section]…\n" + keyLines.joinToString("\n") + "\n"
            return headText + "\n…[$omitted chars omitted]…\n" + keyBlock + tailText
        }

        /** Kotlin compiler diagnostics and test failure lines found in a region that is about to be cut. */
        internal fun keyDiagnosticLines(
            region: String,
            maxLines: Int = 20,
            maxChars: Int = OMITTED_KEY_LINES_RESERVE,
        ): List<String> {
            val picked = ArrayList<String>()
            var used = 0
            for (line in region.lineSequence()) {
                val t = line.trim()
                if (t.isEmpty()) continue
                val key = ToolOutputBudget.isCompilerDiagnostic(t) || t.contains("AssertionError") || t.contains("FAILED")
                if (!key) continue
                val clipped = t.take(300)
                if (picked.size >= maxLines || used + clipped.length + 1 > maxChars) break
                picked += clipped
                used += clipped.length + 1
            }
            return picked
        }

        /** E3: `gradlew`, `gradle`, `cargo`, `pytest`, `mvn`, `go test`, `npm test` get the full 600s; everything else 60s. */
        internal fun effectiveShellTimeoutSec(command: String): Int =
            if (LONG_BUILD_RUNNER_REGEX.containsMatchIn(command.lowercase())) MAX_SHELL_TIMEOUT_SEC else DEFAULT_SHELL_TIMEOUT_SEC

        /** E1: drops a leading `cd /testbed[/sub] &&` or `/testbed/` path when the repo is not under /testbed. */
        internal fun stripForeignTestbedPrefix(
            command: String,
            workspace: String,
        ): String {
            if (workspace == "/testbed" || workspace.startsWith("/testbed/")) return command
            val afterCd = TESTBED_CD_PREFIX_REGEX.replaceFirst(command, "")
            if (afterCd != command) return afterCd
            return TESTBED_PATH_PREFIX_REGEX.replaceFirst(command, "")
        }

        /** E1: actionable message for exit 126 (permission denied / not executable). */
        internal fun shellExit126Hint(workspace: String): String =
            "hint: exit 126 = komut çalıştırılamadı (izin yok veya çalıştırılabilir değil). " +
                "Script ise `chmod +x <dosya>` ver ya da `bash <dosya>` ile çağır. " +
                "Komutlar repo kökünde ($workspace) çalışır; mutlak /testbed yolu kullanma.\n"

        fun redactInlineEnvSecrets(text: String): String = INLINE_ENV_SECRET_REGEX.replace(text) { m -> "${m.groupValues[1]}=$REDACTED" }

        fun redactShellOutput(
            text: String,
            secrets: List<String> = emptyList(),
        ): String {
            var masked = maskSecret(text)
            for (secret in secrets) {
                if (secret.isNotBlank()) masked = masked.replace(secret, REDACTED)
            }
            masked = BEARER_REGEX.replace(masked, "Bearer $REDACTED")
            masked = API_KEY_REGEX.replace(masked, REDACTED)
            // Shared detector: whole tokens of every known provider, private key blocks, URL credentials.
            masked = SecretDetector.mask(masked).replace("***REDACTED***", REDACTED)
            return masked
        }

        fun globToRegex(glob: String): Regex {
            val g = glob.trim().removePrefix("./")
            val sb = StringBuilder()
            var i = 0
            while (i < g.length) {
                when {
                    g.startsWith("**", i) -> {
                        sb.append(".*")
                        i += 2
                        if (i < g.length && g[i] == '/') i++
                    }

                    g[i] == '*' -> {
                        sb.append("[^/]*")
                        i++
                    }

                    g[i] == '?' -> {
                        sb.append("[^/]")
                        i++
                    }

                    else -> {
                        sb.append(Regex.escape(g[i].toString()))
                        i++
                    }
                }
            }
            return Regex(sb.toString())
        }

        /**
         * Keeps only diff headers and added (`+`) lines for the Gitleaks scan.
         * Removed (`-`) lines are dropped so deleting/splitting a pre-existing
         * secret literal cannot deadlock the gate; touched files under
         * `paths/$rel` are still scanned in full.
         */
        fun filterDiffAddedLinesOnly(diff: String): String {
            if (diff.isEmpty()) return diff
            val out = StringBuilder(diff.length)
            for (line in diff.lineSequence()) {
                when {
                    line.startsWith("diff --git") || line.startsWith("+++") || line.startsWith("@@") -> {
                        out.append(line).append('\n')
                    }

                    line.startsWith("+") -> {
                        out.append(line).append('\n')
                    }

                    else -> {
                        Unit
                    }
                }
            }
            return out.toString()
        }

        /** X1: returned by [resolveAffectedGradleTask] when the changes touch no Gradle module or build file. */
        const val NO_GRADLE_MODULE_TASK = ""

        /**
         * Pure affected-module resolver. Empty input keeps [defaultTask]; app/root build
         * changes include `:app:testDebugUnitTest`; core/vps-runner-only changes avoid
         * the expensive `:app` Robolectric suite entirely. Changes that touch none of
         * them (bench scripts, docs) return [NO_GRADLE_MODULE_TASK] so no Gradle run happens.
         */
        fun resolveAffectedGradleTask(
            changedPaths: List<String>,
            defaultTask: String = "testDebugUnitTest",
            evalOnly: Boolean = false,
        ): String {
            val normalized =
                changedPaths
                    .map { normalizeChangedPath(it) }
                    .filter { it.isNotBlank() }
            if (normalized.isEmpty()) return defaultTask
            val touchesApp =
                normalized.any { path ->
                    path == "app" || path.startsWith("app/") ||
                        path == "build.gradle" || path == "build.gradle.kts" ||
                        path.startsWith("build.gradle.") ||
                        path == "settings.gradle" || path == "settings.gradle.kts" ||
                        path.startsWith("settings.gradle.") ||
                        path == "gradle.properties" || path == "gradlew" || path == "gradlew.bat" ||
                        path == "gradle" || path.startsWith("gradle/")
                }
            val touchesCore = normalized.any { it == "core" || it.startsWith("core/") }
            val touchesVpsRunner =
                normalized.any { it == "vps-runner" || it.startsWith("vps-runner/") }
            if (touchesApp) {
                return buildList {
                    add(":app:testDebugUnitTest")
                    if (touchesCore) add(":core:test")
                    if (touchesVpsRunner) add(":vps-runner:test")
                }.joinToString(" ")
            }
            if (touchesCore && touchesVpsRunner) return ":core:test :vps-runner:test"
            if (touchesCore) return if (evalOnly) ":core:test" else ":core:test :vps-runner:test"
            if (touchesVpsRunner) return ":vps-runner:test"
            // Source or build-like files outside a known module may still belong to a Gradle build (root `src/`,
            // a root-level .kt): only changes that are clearly not Gradle input skip the run.
            if (normalized.any { it.startsWith("src/") || isCodePath(it) }) return defaultTask
            return NO_GRADLE_MODULE_TASK
        }

        /**
         * X1: the changed `.py` files reduced to pytest targets: each file's top-level directory, or the file itself
         * when it sits at the repo root. Null when no Python file changed.
         */
        fun pythonVerifyTargets(changedPaths: List<String>): List<String>? {
            val py =
                changedPaths
                    .map { normalizeChangedPath(it) }
                    .filter { it.endsWith(".py") && it.isNotBlank() }
            if (py.isEmpty()) return null
            return py.map { p -> if (p.contains('/')) p.substringBefore('/') else p }.distinct().sorted()
        }

        /**
         * X1 branch choice: `python3 -m pytest -q <targets>` when a `.py` file changed and python3 is available.
         * Null means there is nothing to run here.
         */
        fun pythonVerifyCommand(
            changedPaths: List<String>,
            python3Available: Boolean,
        ): String? {
            val targets = pythonVerifyTargets(changedPaths)?.takeIf { python3Available } ?: return null
            return "python3 -m pytest -q " + targets.joinToString(" ") { "'" + it.replace("'", "'\\''") + "'" }
        }

        /** Gradle started from a shell line, not a file such as `settings.gradle`. */
        private val GRADLE_CALL = Regex("""(?:^|[\s;&|(])(?:\S*/)?gradlew?\s+(?:-|:|[a-z])""")

        private val CARGO_CALL = Regex("""(?:^|[\s;&|(])(?:\S*/)?cargo\s""")

        /** The engine with an option after it, not a file such as `project.godot`. */
        private val GODOT_CALL = Regex("""(?:^|[\s;&|(])(?:"?\$\{?GODOT_BIN\}?"?|(?:\S*/)?godot)\s+-""")

        /** E10: the Gradle tasks the background prewarm compiles so the first real run finds warm caches. */
        const val PREWARM_GRADLE_TASKS = ":core:compileKotlin :vps-runner:compileKotlin"

        /** E10: starts a prewarm process with the same secret-stripped environment as [runProcessWithTimeout]. */
        internal fun startGradlePrewarmProcess(
            command: List<String>,
            workdir: File,
        ): Process {
            val pb =
                ProcessBuilder(command)
                    .directory(workdir)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            pb.environment().keys.removeAll { isSecretEnvName(it) }
            pb.environment()["GIT_TERMINAL_PROMPT"] = "0"
            return pb.start()
        }

        /**
         * Sıcak Gradle daemon için `./gradlew` komutunu kurar:
         * `--no-daemon` argümanlarını filtreler, `--build-cache` ve `--parallel` ekler.
         */
        fun buildGradleCommand(
            task: String,
            extraArgs: List<String> = emptyList(),
            tests: String? = null,
        ): List<String> {
            // `--tests` is attached only to test tasks; compile and assemble tasks never receive it.
            val (safeTask, safeTests) = GradleTestTaskPolicy.sanitize(task, tests)
            val rawTokens =
                buildList {
                    addAll(safeTask.trim().split(Regex("\\s+")).filter { it.isNotBlank() })
                    addAll(extraArgs.flatMap { it.trim().split(Regex("\\s+")) }.filter { it.isNotBlank() })
                    val testFilter = safeTests?.trim().orEmpty()
                    if (testFilter.isNotBlank()) {
                        add("--tests")
                        addAll(testFilter.split(Regex("\\s+")).filter { it.isNotBlank() })
                    }
                }
            val filtered = rawTokens.filterNot { it.equals("--no-daemon", ignoreCase = true) }
            require(filtered.isNotEmpty() && filtered.any { !it.startsWith("-") }) {
                "Geçersiz Gradle görevi: $task"
            }
            for ((i, tok) in filtered.withIndex()) {
                // A `--tests` filter may use Gradle's `*` wildcard and `$` for nested classes. The command runs without
                // a shell (ProcessBuilder), so neither is expanded.
                val pattern = if (i > 0 && filtered[i - 1] == "--tests") GRADLE_TEST_FILTER_REGEX else GRADLE_ARG_REGEX
                require(tok.matches(pattern)) { "Geçersiz Gradle argümanı: $tok" }
            }
            return buildList {
                add("./gradlew")
                addAll(filtered)
                if (filtered.none { it == "--build-cache" }) {
                    add("--build-cache")
                }
                if (filtered.none { it == "--parallel" } && filtered.none { it == "--no-parallel" }) {
                    add("--parallel")
                }
            }
        }

        fun parseAheadCount(output: String): Int =
            output
                .lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() }
                ?.toIntOrNull() ?: 0

        fun parseConflictPaths(
            rebaseOutput: String,
            unmergedOutput: String,
        ): List<String> {
            val fromUnmerged =
                unmergedOutput
                    .lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                    .toList()
            val fromText = Regex("""Merge conflict in (\S+)""").findAll(rebaseOutput).map { it.groupValues[1].trim() }.toList()
            return (fromUnmerged + fromText).filter { it.isNotBlank() }.distinct()
        }

        fun isCodePath(path: String): Boolean {
            val p =
                path
                    .trim()
                    .lowercase()
                    .substringBefore(' ')
                    .substringAfterLast("->")
                    .trim()
            return p.endsWith(".kt") || p.endsWith(".kts") || p.endsWith(".java") ||
                p.endsWith(".xml") || p.endsWith(".gradle") || p.endsWith(".toml")
        }

        fun normalizeHeadSha(raw: String): String {
            val line =
                raw
                    .lineSequence()
                    .map { it.trim() }
                    .firstOrNull { it.isNotBlank() }
                    .orEmpty()
            return if (line.matches(Regex("[0-9a-fA-F]{7,64}"))) line else ""
        }

        /**
         * --force-with-lease is allowed only on an isolated working branch:
         * feat/, evo/, fix/, or the bot's own branchPrefix.
         * main, master, and the job base branch are always rejected.
         */
        fun isForceWithLeaseAllowed(
            branch: String,
            baseBranch: String,
            branchPrefix: String = "",
        ): Boolean {
            val b = branch.trim()
            if (b.isBlank()) return false
            if (b.equals("main", ignoreCase = true) || b.equals("master", ignoreCase = true)) return false
            if (b.equals("refs/heads/main", ignoreCase = true) || b.equals("refs/heads/master", ignoreCase = true)) {
                return false
            }
            val base = baseBranch.trim()
            if (base.isNotBlank() && (b.equals(base, ignoreCase = true) || b.equals("refs/heads/$base", ignoreCase = true))) {
                return false
            }
            val prefixes = ArrayList<String>(4)
            prefixes += "feat/"
            prefixes += "evo/"
            prefixes += "fix/"
            val custom = branchPrefix.trim()
            if (custom.isNotBlank()) {
                val normalized = if (custom.endsWith("/")) custom else "$custom/"
                if (!normalized.equals("main/", ignoreCase = true) && !normalized.equals("master/", ignoreCase = true)) {
                    prefixes += normalized
                }
            }
            return prefixes.any { b.startsWith(it, ignoreCase = true) }
        }

        fun isWipCheckpointBranchAllowed(
            branch: String,
            baseBranch: String,
            branchPrefix: String = "",
        ): Boolean = isForceWithLeaseAllowed(branch, baseBranch, branchPrefix)

        fun rebaseConflictFeedback(
            result: RebaseResult,
            attempt: Int,
            maxRetries: Int,
        ): String {
            val files = result.conflictingFiles.joinToString("\n") { "- $it" }.ifBlank { "- (dosya yolu çıkarılamadı)" }
            return "REBASE ÇATIŞMASI ($attempt/$maxRetries): ${result.summary}\n" +
                "Çatışan dosyalar:\n$files\n" +
                "Bu çatışmayı çöz ve değişiklikleri origin tabanına uyarla. Ardından run_gradle ile doğrula.\n" +
                "main, master ve taban dalına force-push yasaktır. allowAutoMerge=false."
        }

        /** Tells the worker about a merge whose conflicts stand in its files. */
        internal fun mergeConflictFeedback(
            result: RebaseResult,
            base: String,
        ): String =
            "[harness] $base moved on while you worked, and your change conflicts with it. Your work is committed, and $base is being merged into it. " +
                "Solve the conflict in:\n${result.conflictingFiles.joinToString("\n") { "- $it" }}\n" +
                (if (result.summary.isBlank()) "" else "${result.summary}\n") +
                "In a file, the part under <<<<<<< is your work, the part under ||||||| is what both started from, and the part under ======= is what $base has now. " +
                "Keep what both sides wanted, remove the markers, test what the conflict touches, and finish. Do not commit: the harness ends the merge."

        fun maskSecret(
            text: String,
            secret: String = "",
        ): String {
            var masked = text
            val secrets =
                listOfNotNull(
                    secret.takeIf { it.isNotBlank() },
                    System.getenv("GITHUB_TOKEN")?.trim()?.takeIf { it.isNotBlank() },
                    System.getenv("GH_TOKEN")?.trim()?.takeIf { it.isNotBlank() },
                ).distinct()
            for (s in secrets) {
                masked = masked.replace(s, REDACTED)
            }
            // Code such as `x-access-token:{token}@` stays readable: it names the token and does not hold it.
            masked = X_ACCESS_TOKEN_REGEX.replace(masked) { if (SecretDetector.isReference(it.groupValues[2])) it.value else "${it.groupValues[1]}$REDACTED@" }
            masked = AUTH_HEADER_REGEX.replace(masked) { if (SecretDetector.isReference(it.groupValues[2].trimEnd('"', '\''))) it.value else it.groupValues[1] + REDACTED }
            return masked
        }

        /**
         * Kills [proc] and its descendants. Safe to call on a process that already exited.
         *
         * SIGKILL is delivered asynchronously. All of them are waited for briefly (at most [TREE_KILL_WAIT_MS] in total),
         * so a caller that checks right after this returns does not see a process that is still dying.
         */
        internal fun destroyProcessTree(proc: Process) {
            val children = runCatching { proc.toHandle().descendants().toList() }.getOrElse { emptyList() }
            children.forEach { child -> runCatching { child.destroyForcibly() } }
            runCatching { proc.destroyForcibly() }
            val deadline = System.nanoTime() + TREE_KILL_WAIT_MS * 1_000_000L
            for (child in children + listOfNotNull(runCatching { proc.toHandle() }.getOrNull())) {
                while (runCatching { child.isAlive }.getOrDefault(false) && System.nanoTime() < deadline) {
                    Thread.sleep(10)
                }
            }
        }

        /** What a tool answers when a job with [networkClosed] asks for the network. */
        const val NO_NETWORK_NOTE = "[This job has no network access, except to package registries. Work with what is in the repository.]"

        /** Nothing listens on port 9, so every connection fails at once. */
        private const val NO_PROXY_THERE = "http://127.0.0.1:9"

        /** Projects could not be built without these. Go's proxy is not one of them: it hands out any public repository. */
        private const val STILL_OPEN =
            "localhost,127.0.0.1,::1,registry.npmjs.org,registry.yarnpkg.com,pypi.org,files.pythonhosted.org,crates.io,pub.dev,rubygems.org"
        private val NO_NETWORK =
            listOf("http_proxy", "https_proxy", "all_proxy").flatMap { listOf(it, it.uppercase()) }.associateWith { NO_PROXY_THERE } +
                listOf("no_proxy", "NO_PROXY").associateWith { STILL_OPEN } + ("GIT_SSH_COMMAND" to "false")

        /** How curl and git (older and newer versions), Go, Python and ssh say it. */
        private val NO_CONNECTION = Regex("""127\.0\.0\.1(?::| port )9\b|via 127\.0\.0\.1\b|urlopen error|ProxyError|Could not read from remote repository""")

        private const val TREE_KILL_WAIT_MS = 2_000L
        private val NO_INPUT = File("/dev/null")

        private fun runProcessWithTimeout(
            args: List<String>,
            workdir: File,
            environment: Map<String, String>,
            timeoutMs: Long,
            timeoutLabel: String,
            maxOutputChars: Int,
            keepTail: Boolean = false,
            onOutput: ((String) -> Unit)? = null,
        ): CommandResult {
            val pb =
                ProcessBuilder(args)
                    .directory(workdir)
                    .redirectErrorStream(true)
            // Nobody types into a command. With an open pipe `rg pattern` reads that instead of the files, and waits for its timeout.
            if (NO_INPUT.exists()) pb.redirectInput(NO_INPUT)
            // The server's own secrets (SANDBOX_TOKEN, GITHUB_TOKEN, provider keys) are not inherited: a prompt-injected
            // build script or shell command cannot read them. What a command needs is passed in [environment].
            pb.environment().keys.removeAll { isSecretEnvName(it) }
            pb.environment()["GIT_TERMINAL_PROMPT"] = "0"
            // `git rebase --continue` would open an editor.
            pb.environment().putIfAbsent("GIT_EDITOR", "true")
            pb.environment().putAll(environment)
            val proc = pb.start()
            // A build prints its errors last, so shell output that is too long loses its middle and not its end.
            val buf = BoundedOutput(maxOutputChars, headShare = if (keepTail) 0.25 else 1.0)
            val reader =
                Thread {
                    runCatching {
                        proc.inputStream.bufferedReader().use { r ->
                            val tmp = CharArray(2048)
                            while (true) {
                                val n = r.read(tmp)
                                if (n < 0) break
                                synchronized(buf) { buf.append(tmp, n) }
                                onOutput?.invoke(String(tmp, 0, n))
                            }
                        }
                    }
                }.apply {
                    name = "vps-cmd-reader"
                    isDaemon = true
                    start()
                }
            val finished =
                try {
                    proc.waitFor(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    // The job was cancelled and its thread interrupted. Kill the tree now rather than waiting out the timeout.
                    destroyProcessTree(proc)
                    runCatching { proc.inputStream.close() }
                    Thread.currentThread().interrupt()
                    throw e
                }
            return if (!finished) {
                destroyProcessTree(proc)
                proc.waitFor(2, TimeUnit.SECONDS)
                runCatching { proc.inputStream.close() }
                reader.join(1_000)
                val partial = synchronized(buf) { buf.toString() }
                CommandResult(124, "$partial\n[ZAMAN AŞIMI: $timeoutLabel]")
            } else {
                reader.join(2_000)
                val text = synchronized(buf) { buf.toString() }
                CommandResult(proc.exitValue(), text)
            }
        }

        internal fun createCommandRunner(
            timeoutMs: Long = DEFAULT_COMMAND_TIMEOUT_MS,
            maxOutputChars: Int = OUTPUT_CAP * 4,
        ): CommandRunner =
            object : CommandRunner {
                override fun run(
                    args: List<String>,
                    workdir: File,
                ): CommandResult = run(args, workdir, emptyMap())

                override fun run(
                    args: List<String>,
                    workdir: File,
                    environment: Map<String, String>,
                ): CommandResult {
                    val boundedTimeoutMs = timeoutMs.coerceAtLeast(1L)
                    val label =
                        if (boundedTimeoutMs >= 60_000L && boundedTimeoutMs % 60_000L == 0L) {
                            "${boundedTimeoutMs / 60_000L} dk"
                        } else {
                            "${boundedTimeoutMs}ms"
                        }
                    return runProcessWithTimeout(args, workdir, environment, boundedTimeoutMs, label, maxOutputChars)
                }
            }

        val DefaultCommandRunner: CommandRunner = createCommandRunner()

        /** Like [DefaultCommandRunner] but keeps the whole output up to the critic's diff limit. */
        private val FullDiffCommandRunner: CommandRunner = createCommandRunner(maxOutputChars = MAX_ADVERSARIAL_DIFF_CHARS + 1)

        private const val MAX_FULL_OUTPUT_CHARS = 32_000_000
        private val FullOutputCommandRunner: CommandRunner = createCommandRunner(maxOutputChars = MAX_FULL_OUTPUT_CHARS)

        /** `bash -lc` inside [workdir]. Kills the process tree when [timeoutSec] elapses (exit 124). */
        val DefaultShellRunner: ShellRunner =
            object : ShellRunner {
                override fun run(
                    command: String,
                    workdir: File,
                    timeoutSec: Int,
                ): CommandResult = run(command, workdir, timeoutSec, emptyMap())

                override fun run(
                    command: String,
                    workdir: File,
                    timeoutSec: Int,
                    environment: Map<String, String>,
                ): CommandResult = run(command, workdir, timeoutSec, environment, null)

                override fun run(
                    command: String,
                    workdir: File,
                    timeoutSec: Int,
                    environment: Map<String, String>,
                    onOutput: ((String) -> Unit)?,
                ): CommandResult {
                    val timeoutMs = timeoutSec.toLong().coerceAtLeast(1L) * 1_000L
                    val sandboxedCommand =
                        OsWorktreeSandbox.wrapCommand(
                            rawCommand = listOf("bash", "-c", command),
                            config =
                                OsSandboxConfig(
                                    enabled = OsWorktreeSandbox.isEnabledFromEnv(),
                                    worktreeDir = workdir,
                                    writableCacheDirs =
                                        listOfNotNull(
                                            System.getenv("GRADLE_USER_HOME")?.let(::File),
                                            (environment["CARGO_HOME"] ?: System.getenv("CARGO_HOME"))?.let(::File),
                                        ),
                                ),
                        )
                    return runProcessWithTimeout(
                        args = sandboxedCommand.command,
                        workdir = workdir,
                        environment = environment,
                        timeoutMs = timeoutMs,
                        timeoutLabel = "${timeoutSec}s",
                        maxOutputChars = OUTPUT_CAP * 4,
                        keepTail = true,
                        onOutput = onOutput,
                    )
                }
            }

        /** Long-running tool processes (Godot import/tests): secret-stripped env plus [environment], tail-friendly cap. */
        internal fun runWithTimeout(
            args: List<String>,
            workdir: File,
            environment: Map<String, String>,
            timeoutSec: Int,
        ): CommandResult =
            runProcessWithTimeout(
                args = args,
                workdir = workdir,
                environment = environment,
                timeoutMs = timeoutSec.toLong().coerceAtLeast(1L) * 1_000L,
                timeoutLabel = "${timeoutSec}s",
                maxOutputChars = 400_000,
            )
    }
}

private const val LSP_MAX_CONTENT_CHARS = 400_000
private const val LSP_OUTPUT_MAX_CHARS = 4_000
