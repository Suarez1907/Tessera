package com.suarez.coder.vps

import com.suarez.coder.harness.StagedTransaction
import com.suarez.coder.llm.Http
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * İzole `git worktree` (`/opt/workspaces/worktrees/{jobId}`) sınırları içinde yerel SSD araçları:
 * `rg_search`, `read_file`, `patch_file`, `apply_patch`, `write_file`, `delete_file`,
 * `run_gradle`, `run_shell`, `list_files`, `git_inspect`.
 *
 * - Tüm yollar kök dizine göre çözülür; path traversal (`..`, mutlak yol, symlink kaçışı) engellenir.
 * - `run_shell` yalnızca worktree dizininde `bash -lc` çalıştırır. Engelleme listesi yalnızca
 *   konak kaçışı / yıkıcı komutlardır (`rm -rf /`, `sudo`, `main`'e push, …).
 * - İş sonunda `git commit` + `git push origin HEAD:refs/heads/{newBr} --force` + GitHub **Draft** PR
 *   (`draft=true`; `allowAutoMerge=false` sabit, merge asla çağrılmaz, `main` hedeflenemez).
 */
class VpsLocalTools(
    val root: File,
    private val commandRunner: CommandRunner = DefaultCommandRunner,
    private val gradleRunner: ((String) -> GradleResult)? = null,
    private val githubApiBase: String = "https://api.github.com",
    private val httpClient: OkHttpClient = Http.client,
    private val envProvider: (String) -> String? = System::getenv,
    private val shellRunner: ShellRunner = DefaultShellRunner,
) {
    data class CommandResult(val exitCode: Int, val output: String)
    data class GradleResult(val exitCode: Int, val output: String)
    data class PatchHunk(val oldBlock: String, val newBlock: String)

    fun interface CommandRunner {
        fun run(args: List<String>, workdir: File): CommandResult
    }

    fun interface ShellRunner {
        fun run(command: String, workdir: File, timeoutSec: Int): CommandResult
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

    private fun relative(file: File): String =
        file.canonicalFile.path.removePrefix(root.canonicalFile.path + File.separator).replace('\\', '/')

    // ---------------------------------------------------------------- worktree hazırlığı

    /**
     * İzole worktree: ayna klon + `git worktree add --detach`. Token yalnızca URL'de, diske loglanmaz.
     *
     * Önce `git fetch <url> <targetBranch>` denenir: uzak dal GitHub'da zaten varsa
     * (ör. kırmızı bir PR dalı düzeltiliyorsa) worktree doğrudan `FETCH_HEAD` üzerinden açılır.
     * Uzak dal henüz yoksa ayna klondaki `baseBranch` (aynada `origin/<baseBranch>` ile eşdeğer,
     * `--mirror` refs'leri birebir eşler) üzerinden yeni dal açılır.
     */
    fun prepareWorktree(repo: String, baseBranch: String, githubToken: String, targetBranch: String = baseBranch) {
        require(!baseBranch.equals("main", ignoreCase = true)) { "KIRMIZI ÇİZGİ: main worktree'si açılamaz" }
        require(!targetBranch.equals("main", ignoreCase = true)) { "KIRMIZI ÇİZGİ: main worktree'si açılamaz" }
        root.parentFile?.mkdirs()
        if (File(root, ".git").exists()) return
        val effectiveToken = VpsJobSpec.resolveGithubToken(githubToken, envProvider)
        val auth = if (effectiveToken.isBlank()) "" else "x-access-token:$effectiveToken@"
        val url = "https://${auth}github.com/$repo.git"
        val mirror = File(root.parentFile, repo.substringAfterLast('/') + "-mirror.git")
        if (!mirror.exists()) {
            checked(listOf("git", "clone", "--mirror", url, mirror.absolutePath), root.parentFile ?: root, "git clone --mirror", effectiveToken)
        } else {
            checked(listOf("git", "-C", mirror.absolutePath, "fetch", "--prune", url), mirror, "git fetch", effectiveToken)
        }
        val startRef = resolveWorktreeStartRef(mirror, url, targetBranch, baseBranch)
        checked(
            listOf("git", "-C", mirror.absolutePath, "worktree", "add", "--detach", root.absolutePath, startRef),
            mirror, "git worktree add",
        )
    }

    /**
     * Uzak [targetBranch] varsa `FETCH_HEAD`, yoksa [baseBranch] döner.
     * Fetch hatası (uzak dal yok / ağ sorunu) fırlatılmaz; çıktı/token loglanmaz, sessizce geri düşülür.
     */
    internal fun resolveWorktreeStartRef(mirror: File, url: String, targetBranch: String, baseBranch: String): String {
        if (targetBranch.isBlank()) return baseBranch
        val fetch = runCatching {
            commandRunner.run(listOf("git", "-C", mirror.absolutePath, "fetch", url, targetBranch), mirror)
        }.getOrNull()
        return if (fetch != null && fetch.exitCode == 0) "FETCH_HEAD" else baseBranch
    }

    // ---------------------------------------------------------------- araçlar

    fun rgSearch(query: String, subPath: String = "."): String {
        require(query.isNotBlank()) { "Boş arama sorgusu" }
        val base = resolve(subPath)
        if (!base.exists()) return "Dizin bulunamadı: $subPath"
        val regex = runCatching { Regex(query) }.getOrElse { Regex(Regex.escape(query)) }
        val hits = ArrayList<String>()
        val files = if (base.isFile) listOf(base) else base.walkTopDown()
            .filter { it.isFile && !it.path.contains("${File.separator}.git${File.separator}") && it.length() <= 512_000 }
            .toList()
        for (f in files.sortedBy { it.path }) {
            val text = runCatching { f.readText() }.getOrNull() ?: continue
            text.lineSequence().forEachIndexed { idx, line ->
                if (hits.size < 200 && regex.containsMatchIn(line)) {
                    hits += "${relative(f)}:${idx + 1}: ${line.trim().take(240)}"
                }
            }
            if (hits.size >= 200) break
        }
        return if (hits.isEmpty()) "Eşleşme bulunamadı: $query" else hits.joinToString("\n")
    }

    fun readFile(path: String, startLine: Int? = null, endLine: Int? = null): String {
        val f = resolve(path)
        if (!f.isFile) throw IOException("Dosya bulunamadı: $path")
        val lines = f.readText().split('\n')
        val from = ((startLine ?: 1) - 1).coerceIn(0, (lines.size - 1).coerceAtLeast(0))
        val to = ((endLine ?: lines.size) - 1).coerceIn(from, (lines.size - 1).coerceAtLeast(0))
        return lines.subList(from, to + 1).mapIndexed { i, l -> "${from + i + 1}: $l" }.joinToString("\n")
    }

    fun writeFile(path: String, content: String): String {
        val f = resolve(path)
        val before = if (f.isFile) f.readText() else null
        f.parentFile?.mkdirs()
        f.writeText(content)
        staged.stage(path.trim().removePrefix("./"), before, content)
        return "write_file OK: $path (${content.length} bayt)"
    }

    /** Exact search/replace: [oldBlock] dosyada tam olarak 1 kez bulunmalıdır. */
    fun patchFile(path: String, oldBlock: String, newBlock: String): String {
        require(oldBlock.isNotEmpty()) { "old_block boş olamaz" }
        val f = resolve(path)
        if (!f.isFile) throw IOException("Dosya bulunamadı: $path")
        val before = f.readText()
        val count = countOccurrences(before, oldBlock)
        if (count == 0) throw IOException("patch_file: old_block bulunamadı ($path)")
        if (count > 1) throw IOException("patch_file: old_block $count kez geçiyor; benzersiz bağlam ekle ($path)")
        val after = before.replace(oldBlock, newBlock)
        f.writeText(after)
        staged.stage(path.trim().removePrefix("./"), before, after)
        return "patch_file OK: $path"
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

    fun runGradle(task: String, extraArgs: List<String> = emptyList()): GradleResult {
        val cmd = buildGradleCommand(task, extraArgs)
        gradleRunner?.let { return it(task) }
        val result = commandRunner.run(cmd, root)
        return GradleResult(result.exitCode, result.output)
    }

    /**
     * `bash -lc` strictly inside the job worktree. Catastrophic host-escape commands are rejected
     * before the process starts. Stdout/stderr is secret-redacted and capped (head + tail).
     */
    fun runShell(command: String, timeoutSec: Int = DEFAULT_SHELL_TIMEOUT_SEC): CommandResult {
        val cmd = command.trim()
        require(cmd.isNotBlank()) { "Boş komut" }
        val timeout = timeoutSec.coerceIn(1, MAX_SHELL_TIMEOUT_SEC)
        shellBlockReason(cmd)?.let { reason ->
            return CommandResult(126, "exit=126 duration_ms=0\nENGELLENDİ: $reason")
        }
        val started = System.nanoTime()
        val raw = shellRunner.run(cmd, root, timeout)
        val elapsedMs = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L)
        val redacted = redactShellOutput(raw.output, configuredSecrets())
        val capped = capCombinedOutput(redacted)
        return CommandResult(raw.exitCode, "exit=${raw.exitCode} duration_ms=$elapsedMs\n$capped")
    }

    /** Fast worktree listing. Skips `.git`, `build`, `.gradle`, and `node_modules`. */
    fun listFiles(path: String = ".", glob: String = "", maxResults: Int = DEFAULT_LIST_MAX): String {
        val base = resolve(path.ifBlank { "." })
        if (!base.exists()) return "Dizin bulunamadı: $path"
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
            base.walkTopDown()
                .onEnter { dir -> dir == base || !isSkippedDir(dir) }
                .filter { it.isFile && !isInsideSkippedDir(it) }
                .forEach { accept(it) }
        }
        val shown = hits.sorted().take(cap)
        return if (shown.isEmpty()) "Dosya yok: ${path.ifBlank { "." }}" else shown.joinToString("\n")
    }

    /**
     * Applies every hunk to a single file in memory. If any [oldBlock] is missing or ambiguous,
     * the file is left untouched and the mismatch context is returned.
     */
    fun applyPatch(path: String, patches: List<PatchHunk>): String {
        require(patches.isNotEmpty()) { "patches boş olamaz" }
        val f = resolve(path)
        if (!f.isFile) return "apply_patch ROLLBACK: dosya bulunamadı ($path)"
        val original = f.readText()
        var current = original
        for ((index, hunk) in patches.withIndex()) {
            if (hunk.oldBlock.isEmpty()) {
                return "apply_patch ROLLBACK hunk#$index: old_block boş; dosya değişmedi ($path)"
            }
            val count = countOccurrences(current, hunk.oldBlock)
            if (count != 1) {
                return mismatchContext(current, hunk.oldBlock, index, path, count)
            }
            current = current.replace(hunk.oldBlock, hunk.newBlock)
        }
        if (current != original) {
            f.writeText(current)
            staged.stage(path.trim().removePrefix("./"), original, current)
        }
        return "apply_patch OK: $path (${patches.size} hunk)"
    }

    /** `status` | `diff` | `log` | `show_stat` inside the worktree, for self-review before a Draft PR. */
    fun gitInspect(action: String, target: String = ""): String {
        val act = action.trim().lowercase()
        val cleanTarget = target.trim().replace('\\', '/')
        if (cleanTarget.startsWith("/") || cleanTarget.split('/').any { it == ".." }) {
            return "exit=126\nENGELLENDİ: git_inspect hedefi worktree dışına çıkamaz"
        }
        val args = when (act) {
            "status" -> listOf("git", "status", "--porcelain=v1", "-b")
            "diff" -> if (cleanTarget.isBlank()) listOf("git", "diff", "--") else listOf("git", "diff", "--", cleanTarget)
            "log" -> buildList {
                addAll(listOf("git", "log", "--oneline", "-n", "30"))
                if (cleanTarget.isNotBlank()) {
                    add("--")
                    add(cleanTarget)
                }
            }
            "show_stat" -> if (cleanTarget.isBlank()) {
                listOf("git", "diff", "--stat")
            } else {
                listOf("git", "diff", "--stat", "--", cleanTarget)
            }
            else -> return "exit=2\nBilinmeyen git_inspect eylemi: $action (status|diff|log|show_stat)"
        }
        val started = System.nanoTime()
        val raw = commandRunner.run(args, root)
        val elapsedMs = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L)
        val body = capCombinedOutput(redactShellOutput(raw.output, configuredSecrets()))
        return "exit=${raw.exitCode} duration_ms=$elapsedMs action=$act\n$body"
    }

    // ---------------------------------------------------------------- commit + push + draft PR

    fun changedPaths(): List<String> {
        val fromGit = runCatching {
            val r = commandRunner.run(listOf("git", "status", "--porcelain"), root)
            if (r.exitCode != 0) emptyList() else r.output.lineSequence()
                .map { it.drop(3).trim().removeSurrounding("\"") }
                .filter { it.isNotBlank() }
                .toList()
        }.getOrDefault(emptyList())
        return (staged.paths() + fromGit).distinct().sorted()
    }

    fun stagedChanges(): List<Triple<String, String?, String?>> =
        staged.edits().map { Triple(it.path, it.before, it.after) }

    /** Değişiklik varsa commit + force push (main yasak) + GitHub Draft PR; PR URL'sini döner. */
    suspend fun commitPushAndDraftPr(
        message: String,
        newBranch: String,
        baseBranch: String,
        repo: String,
        githubToken: String,
        proofSummary: String,
        gradleSummary: String = "",
        selfReview: String = "",
    ): String? {
        require(!newBranch.equals("main", ignoreCase = true)) { "KIRMIZI ÇİZGİ: main dalına push yasak" }
        require(!newBranch.equals("master", ignoreCase = true)) { "KIRMIZI ÇİZGİ: master dalına push yasak" }
        require(!baseBranch.equals("main", ignoreCase = true)) { "KIRMIZI ÇİZGİ: main tabanlı PR açılamaz" }
        require(!baseBranch.equals("master", ignoreCase = true)) { "KIRMIZI ÇİZGİ: master tabanlı PR açılamaz" }
        if (changedPaths().isEmpty()) return null
        val unstagedStat = runCatching {
            commandRunner.run(listOf("git", "diff", "--stat"), root).output
        }.getOrDefault("")
        checked(listOf("git", "add", "-A"), root, "git add")
        val stagedStat = runCatching {
            commandRunner.run(listOf("git", "diff", "--cached", "--stat"), root).output
        }.getOrDefault("")
        val diffStat = listOf(unstagedStat, stagedStat)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString("\n")
            .ifBlank { "(git diff --stat boş)" }
        checked(
            listOf("git", "-c", "user.name=Tessera VPS", "-c", "user.email=vps@tessera.local", "commit", "-m", message),
            root, "git commit",
        )
        runCatching {
            commandRunner.run(listOf("git", "config", "--unset-all", "remote.origin.mirror"), root)
        }
        val effectiveToken = VpsJobSpec.resolveGithubToken(githubToken, envProvider)
        val pushTarget = if (effectiveToken.isBlank()) {
            "origin"
        } else {
            "https://x-access-token:$effectiveToken@github.com/$repo.git"
        }
        checked(listOf("git", "push", pushTarget, "HEAD:refs/heads/$newBranch", "--force"), root, "git push", effectiveToken)
        if (effectiveToken.isBlank()) return null
        val prBody = JSONObject()
            .put("title", message.lineSequence().first().take(120))
            .put("head", newBranch)
            .put("base", baseBranch)
            .put("draft", true) // allowAutoMerge=false: merge asla çağrılmaz.
            .put(
                "body",
                buildString {
                    appendLine(message.take(4_000))
                    appendLine()
                    appendLine(proofSummary)
                    appendLine()
                    appendLine("## git diff --stat")
                    appendLine(diffStat.take(4_000))
                    appendLine()
                    appendLine("## Gradle")
                    appendLine(gradleSummary.ifBlank { "Gradle doğrulaması bu çağrıda ayrıca özetlenmedi." }.take(2_000))
                    appendLine()
                    appendLine("## Self-Review")
                    appendLine(selfReview.ifBlank { "İşçi özeti yok; diff ve Gradle çıktısı incelendi." }.take(4_000))
                    appendLine()
                    appendLine("allowAutoMerge=false · blockMain=true · Draft PR (merge edilmez)")
                },
            )
        val req = Request.Builder()
            .url("$githubApiBase/repos/$repo/pulls")
            .header("Authorization", "Bearer $effectiveToken")
            .header("Accept", "application/vnd.github+json")
            .post(prBody.toString().toRequestBody(Http.JSON))
            .build()
        val res = Http.execute(req, httpClient)
        if (res.code == 422) {
            findOpenPullRequest(repo, newBranch, effectiveToken)?.let { return it }
        }
        if (res.code !in 200..299) {
            throw IOException("GitHub Draft PR hatası (${res.code}): ${maskSecret(res.body, effectiveToken).take(200)}")
        }
        return runCatching { JSONObject(res.body).optString("html_url") }.getOrNull()?.ifBlank { null }
    }

    /** Açık bir PR zaten varsa yeni bir tane açılmaz; mevcut Draft/PR URL'si döner. Merge çağrılmaz. */
    private suspend fun findOpenPullRequest(repo: String, headBranch: String, token: String): String? {
        val owner = repo.substringBefore('/').trim()
        if (owner.isBlank() || token.isBlank()) return null
        val head = java.net.URLEncoder.encode("$owner:$headBranch", "UTF-8")
        val req = Request.Builder()
            .url("$githubApiBase/repos/$repo/pulls?head=$head&state=open")
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .get()
            .build()
        val res = runCatching { Http.execute(req, httpClient) }.getOrNull() ?: return null
        if (res.code !in 200..299) return null
        val arr = runCatching { org.json.JSONArray(res.body) }.getOrNull() ?: return null
        if (arr.length() == 0) return null
        return arr.optJSONObject(0)?.optString("html_url")?.ifBlank { null }
    }

    private fun configuredSecrets(): List<String> = listOfNotNull(
        envProvider("GITHUB_TOKEN")?.trim()?.takeIf { it.isNotBlank() },
        envProvider("GH_TOKEN")?.trim()?.takeIf { it.isNotBlank() },
        envProvider("OPENAI_API_KEY")?.trim()?.takeIf { it.isNotBlank() },
        envProvider("ANTHROPIC_API_KEY")?.trim()?.takeIf { it.isNotBlank() },
        envProvider("GEMINI_API_KEY")?.trim()?.takeIf { it.isNotBlank() },
        envProvider("XAI_API_KEY")?.trim()?.takeIf { it.isNotBlank() },
    ).distinct()

    private fun mismatchContext(text: String, oldBlock: String, index: Int, path: String, count: Int): String {
        if (count > 1) {
            return "apply_patch ROLLBACK hunk#$index: old_block $count kez geçiyor; dosya değişmedi ($path)"
        }
        val needle = oldBlock.lineSequence().map { it.trim() }.firstOrNull { it.length >= 6 }.orEmpty()
        val at = if (needle.isNotBlank()) text.indexOf(needle) else -1
        val window = if (at >= 0) {
            text.substring((at - 180).coerceAtLeast(0), (at + needle.length + 220).coerceAtMost(text.length))
        } else {
            text.take(500)
        }
        val expected = oldBlock.lineSequence().firstOrNull()?.take(160).orEmpty()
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

    private fun checked(args: List<String>, workdir: File, label: String, secretToMask: String = "") {
        val r = commandRunner.run(args, workdir)
        if (r.exitCode != 0) {
            val safeOutput = maskSecret(r.output, secretToMask).take(400)
            throw IOException("$label başarısız (exit=${r.exitCode}): $safeOutput")
        }
    }

    private fun countOccurrences(text: String, needle: String): Int {
        var idx = 0
        var n = 0
        while (true) {
            val found = text.indexOf(needle, idx)
            if (found < 0) return n
            n++
            idx = found + needle.length
        }
    }

    companion object {
        private val X_ACCESS_TOKEN_REGEX = Regex("""x-access-token:[^@\s]+@""")
        private val AUTH_HEADER_REGEX = Regex("""(?i)(authorization\s*:\s*(?:basic|bearer)\s+)\S+""")
        private val BEARER_REGEX = Regex("""(?i)\bBearer\s+[A-Za-z0-9._\-]{8,}""")
        private val API_KEY_REGEX = Regex("""\b(?:sk|ghp|gho|github_pat|xai|AIza)[_-][A-Za-z0-9_\-]{8,}""")
        private val GRADLE_ARG_REGEX = Regex("[A-Za-z0-9:._=-]+")
        private const val REDACTED = "***REDACTED***"
        const val DEFAULT_SHELL_TIMEOUT_SEC = 60
        const val MAX_SHELL_TIMEOUT_SEC = 600
        const val DEFAULT_LIST_MAX = 200
        const val OUTPUT_CAP = 16_000
        const val OUTPUT_HEAD = 4_000
        const val OUTPUT_TAIL = 12_000
        private val SKIPPED_DIR_NAMES = setOf(".git", "build", ".gradle", "node_modules")

        /**
         * Returns a rejection reason for host-escape / destructive shell commands.
         * Normal dev commands (git status/diff/log, rg, gradle, python3, …) return null.
         */
        fun shellBlockReason(command: String): String? {
            val collapsed = command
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
            if (Regex("""\bgit\s+push\b[^;&|]*--force\b""").containsMatchIn(collapsed)) return "git push --force yasak"
            if (Regex("""\bgit\s+push\b[^;&|]*\s-f\b""").containsMatchIn(collapsed)) return "git push -f yasak"
            if (Regex("""\bgit\s+push\b[^;&|]*\b(?:main|master)\b""").containsMatchIn(collapsed)) return "main/master dalına push yasak"
            if (collapsed.contains("/etc/shadow") || collapsed.contains("/root/.ssh")) {
                return "/etc/shadow veya /root/.ssh okunamaz"
            }
            return null
        }

        private fun isCatastrophicRm(collapsed: String): Boolean {
            if (!Regex("""\brm\b""").containsMatchIn(collapsed)) return false
            val hasRecursive = Regex("""\brm\b[^;&|]*(?:\s-[a-z]*r[a-z]*\b|--recursive)""").containsMatchIn(collapsed)
            if (!hasRecursive) return false
            return Regex("""\brm\b[^;&|]*(?:\s~(?:/|\s|$)|\s/(?:\s|$|\*))""").containsMatchIn(collapsed)
        }

        /** Keeps the first [OUTPUT_HEAD] and last [OUTPUT_TAIL] characters so error tails survive. */
        fun capCombinedOutput(text: String, maxChars: Int = OUTPUT_CAP, head: Int = OUTPUT_HEAD, tail: Int = OUTPUT_TAIL): String {
            if (text.length <= maxChars) return text
            val keepTail = tail.coerceAtMost(maxChars)
            val tailText = text.takeLast(keepTail)
            val marker = "\n…[omitted]…\n"
            val keepHead = (maxChars - tailText.length - marker.length).coerceAtLeast(0).coerceAtMost(head)
            val omitted = (text.length - keepHead - tailText.length).coerceAtLeast(0)
            val marked = "\n…[$omitted chars omitted]…\n"
            val headBudget = (maxChars - tailText.length - marked.length).coerceAtLeast(0)
            return text.take(headBudget) + marked + tailText
        }

        fun redactShellOutput(text: String, secrets: List<String> = emptyList()): String {
            var masked = maskSecret(text)
            for (secret in secrets) {
                if (secret.isNotBlank()) masked = masked.replace(secret, REDACTED)
            }
            masked = BEARER_REGEX.replace(masked, "Bearer $REDACTED")
            masked = API_KEY_REGEX.replace(masked, REDACTED)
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
         * Sıcak Gradle daemon için `./gradlew` komutunu kurar:
         * `--no-daemon` argümanlarını (görev metni veya ek argümanlarda gelse dahi) filtreler,
         * `--build-cache` bayrağını tekil olarak ekler.
         */
        fun buildGradleCommand(task: String, extraArgs: List<String> = emptyList()): List<String> {
            val rawTokens = buildList {
                addAll(task.trim().split(Regex("\\s+")).filter { it.isNotBlank() })
                addAll(extraArgs.flatMap { it.trim().split(Regex("\\s+")) }.filter { it.isNotBlank() })
            }
            val filtered = rawTokens.filterNot { it.equals("--no-daemon", ignoreCase = true) }
            require(filtered.isNotEmpty() && filtered.any { !it.startsWith("-") }) {
                "Geçersiz Gradle görevi: $task"
            }
            for (tok in filtered) {
                require(tok.matches(GRADLE_ARG_REGEX)) { "Geçersiz Gradle argümanı: $tok" }
            }
            return buildList {
                add("./gradlew")
                addAll(filtered)
                if (filtered.none { it == "--build-cache" }) {
                    add("--build-cache")
                }
            }
        }

        fun maskSecret(text: String, secret: String = ""): String {
            var masked = text
            val secrets = listOfNotNull(
                secret.takeIf { it.isNotBlank() },
                System.getenv("GITHUB_TOKEN")?.trim()?.takeIf { it.isNotBlank() },
                System.getenv("GH_TOKEN")?.trim()?.takeIf { it.isNotBlank() },
            ).distinct()
            for (s in secrets) {
                masked = masked.replace(s, REDACTED)
            }
            masked = X_ACCESS_TOKEN_REGEX.replace(masked, "x-access-token:$REDACTED@")
            masked = AUTH_HEADER_REGEX.replace(masked, "$1$REDACTED")
            return masked
        }

        val DefaultCommandRunner = CommandRunner { args, workdir ->
            val pb = ProcessBuilder(args)
                .directory(workdir)
                .redirectErrorStream(true)
            pb.environment()["GIT_TERMINAL_PROMPT"] = "0"
            val proc = pb.start()
            val output = proc.inputStream.bufferedReader().readText()
            val finished = proc.waitFor(20, TimeUnit.MINUTES)
            if (!finished) {
                proc.destroyForcibly()
                CommandResult(124, output + "\n[ZAMAN AŞIMI: 20 dk]")
            } else {
                CommandResult(proc.exitValue(), output)
            }
        }

        /** `bash -lc` inside [workdir]. Kills the process when [timeoutSec] elapses (exit 124). */
        val DefaultShellRunner = ShellRunner { command, workdir, timeoutSec ->
            val pb = ProcessBuilder(listOf("bash", "-lc", command))
                .directory(workdir)
                .redirectErrorStream(true)
            pb.environment()["GIT_TERMINAL_PROMPT"] = "0"
            val proc = pb.start()
            val buf = StringBuilder()
            val reader = Thread {
                runCatching {
                    proc.inputStream.bufferedReader().use { r ->
                        val tmp = CharArray(2048)
                        while (true) {
                            val n = r.read(tmp)
                            if (n < 0) break
                            synchronized(buf) {
                                if (buf.length < OUTPUT_CAP * 4) buf.append(tmp, 0, n)
                            }
                        }
                    }
                }
            }
            reader.isDaemon = true
            reader.start()
            val finished = proc.waitFor(timeoutSec.toLong().coerceAtLeast(1L), TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                proc.waitFor(2, TimeUnit.SECONDS)
                reader.join(1_000)
                val partial = synchronized(buf) { buf.toString() }
                CommandResult(124, partial + "\n[ZAMAN AŞIMI: ${timeoutSec}s]")
            } else {
                reader.join(2_000)
                val text = synchronized(buf) { buf.toString() }
                CommandResult(proc.exitValue(), text)
            }
        }
    }
}
