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
 * `rg_search`, `read_file`, `patch_file`, `write_file`, `delete_file`, `run_gradle`.
 *
 * - Tüm yollar kök dizine göre çözülür; path traversal (`..`, mutlak yol, symlink kaçışı) engellenir.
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
) {
    data class CommandResult(val exitCode: Int, val output: String)
    data class GradleResult(val exitCode: Int, val output: String)

    fun interface CommandRunner {
        fun run(args: List<String>, workdir: File): CommandResult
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
    ): String? {
        require(!newBranch.equals("main", ignoreCase = true)) { "KIRMIZI ÇİZGİ: main dalına push yasak" }
        require(!baseBranch.equals("main", ignoreCase = true)) { "KIRMIZI ÇİZGİ: main tabanlı PR açılamaz" }
        if (changedPaths().isEmpty()) return null
        checked(listOf("git", "add", "-A"), root, "git add")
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
        if (res.code !in 200..299) {
            throw IOException("GitHub Draft PR hatası (${res.code}): ${maskSecret(res.body, effectiveToken).take(200)}")
        }
        return runCatching { JSONObject(res.body).optString("html_url") }.getOrNull()?.ifBlank { null }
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
        private val GRADLE_ARG_REGEX = Regex("[A-Za-z0-9:._=-]+")
        private const val REDACTED = "***REDACTED***"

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
    }
}
