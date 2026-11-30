package com.suarez.coder.agent

import com.suarez.coder.cloudtools.CloudToolRunner
import com.suarez.coder.cloudtools.CloudWorkflowTemplates
import com.suarez.coder.tools.GitHub
import org.json.JSONObject

/**
 * Compile/type-check a change before it is committed: the files go to a throwaway branch with "[skip ci]" (so the
 * repo's own CI does not start), the quick workflow runs there, the branch is deleted. Only errors in the changed files
 * block the commit: problems the repo already had are reported but do not stop the work.
 */
class QuickCheck(private val gh: GitHub, private val runner: CloudToolRunner, private val ciErrors: suspend (String, Long) -> String) {
    data class Result(val ok: Boolean, val report: String)

    companion object {
        const val MAX_WAIT_MS = 15 * 60_000L

        /** Error lines that point at one of the changed files (paths in logs are absolute or module-relative). */
        fun relevant(errors: String, paths: List<String>): List<String> {
            val keys = paths.map { it.trim('/') }.filter { it.isNotBlank() }
            return errors.lines().filter { l -> keys.any { p -> l.contains(p) || (p.contains('/') && l.contains("/" + p.substringAfterLast('/') + ":")) } }
                .map { it.trim().take(300) }.distinct().take(30)
        }
    }

    /**
     * VPS-first yolu: değişen dosya içerikleri ve derleme/test komutu tek JSON gövdede /v1/jobs'a gider.
     * VPS yanıt verirse (geçti veya hata buldu) Result döner; uyandırılamaz/erişilemezse null (çağıran GitHub Actions'a düşer).
     */
    suspend fun checkVps(hot: com.suarez.coder.execution.HotSandboxBackend, repo: String, branch: String,
                         changes: List<Triple<String, String?, String?>>, tests: List<String> = emptyList()): Result? {
        val files = changes.mapNotNull { (p, _, after) -> after?.let { p to it } }.toMap()
        val classes = tests.map { it.substringAfterLast('/').substringBeforeLast('.') }.filter { it.isNotBlank() }.distinct()
        val paths = changes.map { it.first }
        val isPythonOnly = paths.isNotEmpty() && paths.all { it.endsWith(".py", true) } && classes.isEmpty()
        val command = when {
            isPythonOnly -> "python3 -m py_compile " + paths.joinToString(" ") { "'${it.replace("'", "'\\''")}'" }
            classes.isNotEmpty() -> "./gradlew testDebugUnitTest " + classes.joinToString(" ") { "--tests $it" } + " --daemon"
            else -> "./gradlew compileDebugUnitTestKotlin --daemon"
        }
        val t0 = System.currentTimeMillis()
        val res = hot.runQuickCheck(repo, branch, command, files) ?: return null // FAILOVER
        val secs = String.format(java.util.Locale.US, "%.1f", (System.currentTimeMillis() - t0) / 1000.0)
        val out = res.output
        // Tamamlanmamış kuyruk/çalışıyor yanıtı asla "geçti" sayılmaz; GitHub Actions'a devredilir.
        if (out.contains("\"status\":\"queued\"") || out.contains("\"status\":\"running\"")) return null
        if (!res.ok) {
            val mine = relevant(out, paths + classes)
            val excerpt = (if (mine.isNotEmpty()) mine else out.lines().filter { it.isNotBlank() }.take(20)).joinToString("\n")
            return Result(false, "[VPS] Hızlı ön kontrol (${secs}s) başarısız, commit YAPILMADI:\n$excerpt")
        }
        // VPS açıkça [BASARISIZ ...] / [BASARILI ...] işaretiyle yanıtladıysa GitHub Actions'a düşülmeden karar verilir.
        if (out.contains("[BASARISIZ")) {
            val mine = relevant(out, paths + classes)
            val excerpt = (if (mine.isNotEmpty()) mine else out.lines().filter { it.isNotBlank() }.take(20)).joinToString("\n")
            return Result(false, "[VPS] Hızlı ön kontrol hata buldu, commit YAPILMADI:\n$excerpt")
        }
        if (out.contains("[BASARILI")) {
            return Result(true, "Hızlı ön kontrol geçti [VPS]")
        }
        val errorMarkers = listOf("e: file:", "error:", "FAILURE:", "BUILD FAILED", "Unresolved reference", "Compilation error", "FAILED", "SyntaxError:")
        return if (errorMarkers.any { out.contains(it) }) {
            val mine = relevant(out, paths + classes)
            val excerpt = (if (mine.isNotEmpty()) mine else out.lines().filter { it.isNotBlank() }.take(20)).joinToString("\n")
            Result(false, "Hızlı ön kontrol (VPS · ${secs}s) hata buldu, commit YAPILMADI:\n$excerpt")
        } else Result(true, "Hızlı ön kontrol: geçti [VPS · ${secs}s]")
    }

    suspend fun check(repo: String, branch: String, changes: List<Triple<String, String?, String?>>,
                      inputs: JSONObject = JSONObject(), tests: List<String> = emptyList()): Result {
        val source = gh.branchSha(repo, branch)?.let { branch } ?: gh.defaultBranch(repo)
        val tmp = "coder-qc-${System.currentTimeMillis() % 10_000_000}"
        val t = CloudWorkflowTemplates.QUICK
        val files = changes.map { (p, _, after) -> GitHub.FileChange(p, after, after == null) } + GitHub.FileChange(t.path, t.yaml, false)
        try {
            gh.commitFiles(repo, tmp, "[skip ci] coder: hızlı ön kontrol", files.distinctBy { it.path }, source)
            val run = runner.dispatchAndWait(repo, t, tmp, inputs, MAX_WAIT_MS)
                ?: return Result(true, "Hızlı ön kontrol zamanında bitmedi; commit'e devam edildi.")
            if (run.conclusion == "success") return Result(true, "Hızlı ön kontrol geçti (${run.url}).")
            val errors = ciErrors(repo, run.id)
            // A failing selected test is relevant: it exercises the changed code.
            val mine = relevant(errors, changes.map { it.first } + tests.map { it.substringAfterLast('/').substringBeforeLast('.') })
            if (mine.isEmpty()) return Result(true, "Hızlı ön kontrol başarısız ama hatalar değişen dosyalarda değil (repoda önceden var olabilir): ${run.url}\n" +
                errors.lines().filter { it.isNotBlank() }.take(8).joinToString("\n"))
            return Result(false, "Hızlı ön kontrol (derleme/tür denetimi) değişen dosyalarda hata buldu, commit YAPILMADI:\n" +
                mine.joinToString("\n") + "\n\nTam çıktı: ${run.url}")
        } finally {
            runCatching { gh.deleteBranch(repo, tmp) }
        }
    }
}
