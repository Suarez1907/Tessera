package com.suarez.coder.execution

import org.json.JSONObject

/** Tek yürütme dikişi: hiçbir araç VPS'i atlayamaz. Tüm metodlar ExecResult döner. */
interface WorkspaceExecutionSeam {

    companion object {
        const val BACKEND_VPS = "vps"
        const val BACKEND_GITHUB = "github"
    }

    data class ExecRequest(
        val repo: String,
        val branch: String,
        val changes: List<Triple<String, String?, String?>> = emptyList(),
        val tests: List<String> = emptyList(),
        val command: String = ""
    )

    data class ExecResult(
        val ok: Boolean,
        val backend: String,
        val report: String,
        val fellBack: Boolean = false
    )

    suspend fun runBuildAndTest(req: ExecRequest): ExecResult
    suspend fun runQuickCheck(req: ExecRequest): ExecResult
    suspend fun searchCode(repo: String, query: String): ExecResult
    suspend fun querySymbols(repo: String, name: String): ExecResult
    suspend fun buildApk(repo: String, branch: String): ExecResult
    suspend fun runCloudTool(repo: String, tool: String, inputs: JSONObject): ExecResult
}

/** VPS (hot sandbox) tarafını temsil eden tek nokta. Testlerde sahte ile değiştirilebilir. */
fun interface VpsHotExecutor {
    suspend fun execute(
        operation: String,
        req: WorkspaceExecutionSeam.ExecRequest
    ): WorkspaceExecutionSeam.ExecResult
}

/**
 * Sandbox modunda ÖNCE VPS'e gider; erişilemezse (exception / ok=false) tek merkezden
 * GitHub seam'ine düşer ve fellBack=true işaretler. Sandbox kapalıyken doğrudan GitHub.
 * Hiçbir metod exception fırlatmaz.
 */
class VpsFirstExecutionSeam(
    private val vpsEnabled: Boolean,
    private val hot: VpsHotExecutor,
    private val ghSeam: WorkspaceExecutionSeam,
) : WorkspaceExecutionSeam {

    companion object {
        /** Ayarlardan (executionBackend + sandboxUrl) VPS yolunun açık olup olmadığını belirler. */
        fun shouldUseVps(executionBackend: String?, sandboxUrl: String?): Boolean =
            executionBackend == "sandbox" && !sandboxUrl.isNullOrBlank()

        /** 3 yürütme moduna göre VPS yolunun kullanılıp kullanılmayacağını belirler. */
        fun shouldUseVps(mode: ExecutionMode, sandboxUrl: String?): Boolean =
            mode != ExecutionMode.ZERO_VPS_ACTIONS && !sandboxUrl.isNullOrBlank()

        /** Mod bazlı VpsFirstExecutionSeam kurucusu. */
        fun forMode(
            mode: ExecutionMode,
            sandboxUrl: String?,
            hot: VpsHotExecutor,
            ghSeam: WorkspaceExecutionSeam,
        ): VpsFirstExecutionSeam = VpsFirstExecutionSeam(shouldUseVps(mode, sandboxUrl), hot, ghSeam)
    }

    override suspend fun runBuildAndTest(req: WorkspaceExecutionSeam.ExecRequest): WorkspaceExecutionSeam.ExecResult =
        route(
            req,
            vpsCall = { hot.execute("runBuildAndTest", req) },
            ghCall = { ghSeam.runBuildAndTest(req) }
        )

    override suspend fun runQuickCheck(req: WorkspaceExecutionSeam.ExecRequest): WorkspaceExecutionSeam.ExecResult =
        route(
            req,
            vpsCall = { hot.execute("runQuickCheck", req) },
            ghCall = { ghSeam.runQuickCheck(req) }
        )

    override suspend fun searchCode(repo: String, query: String): WorkspaceExecutionSeam.ExecResult {
        val req = WorkspaceExecutionSeam.ExecRequest(repo = repo, branch = "", command = "search:$query")
        return route(
            req,
            vpsCall = { hot.execute("searchCode", req) },
            ghCall = { ghSeam.searchCode(repo, query) }
        )
    }

    override suspend fun querySymbols(repo: String, name: String): WorkspaceExecutionSeam.ExecResult {
        val req = WorkspaceExecutionSeam.ExecRequest(repo = repo, branch = "", command = "symbols:$name")
        return route(
            req,
            vpsCall = { hot.execute("querySymbols", req) },
            ghCall = { ghSeam.querySymbols(repo, name) }
        )
    }

    override suspend fun buildApk(repo: String, branch: String): WorkspaceExecutionSeam.ExecResult {
        val req = WorkspaceExecutionSeam.ExecRequest(repo = repo, branch = branch, command = "buildApk")
        return route(
            req,
            vpsCall = { hot.execute("buildApk", req) },
            ghCall = { ghSeam.buildApk(repo, branch) }
        )
    }

    override suspend fun runCloudTool(repo: String, tool: String, inputs: JSONObject): WorkspaceExecutionSeam.ExecResult {
        val req = WorkspaceExecutionSeam.ExecRequest(repo = repo, branch = "", command = "cloud:$tool")
        return route(
            req,
            vpsCall = { hot.execute("runCloudTool", req) },
            ghCall = { ghSeam.runCloudTool(repo, tool, inputs) }
        )
    }

    /** Tüm yönlendirme bu tek noktadan geçer. Kopyala-yapıştır yönlendirme yok. */
    private suspend fun route(
        req: WorkspaceExecutionSeam.ExecRequest,
        vpsCall: suspend () -> WorkspaceExecutionSeam.ExecResult,
        ghCall: suspend () -> WorkspaceExecutionSeam.ExecResult,
    ): WorkspaceExecutionSeam.ExecResult {
        return runCatching {
            if (!vpsEnabled) {
                val gh = runCatching { ghCall() }.getOrNull()
                WorkspaceExecutionSeam.ExecResult(
                    ok = gh?.ok ?: false,
                    backend = WorkspaceExecutionSeam.BACKEND_GITHUB,
                    report = gh?.report ?: "github seam unavailable for ${req.repo}",
                    fellBack = false
                )
            } else {
                val vpsTry = runCatching { vpsCall() }
                val vps = vpsTry.getOrNull()
                if (vps != null && vps.ok) {
                    WorkspaceExecutionSeam.ExecResult(
                        ok = true,
                        backend = WorkspaceExecutionSeam.BACKEND_VPS,
                        report = vps.report,
                        fellBack = false
                    )
                } else {
                    val gh = runCatching { ghCall() }.getOrNull()
                    WorkspaceExecutionSeam.ExecResult(
                        ok = gh?.ok ?: false,
                        backend = WorkspaceExecutionSeam.BACKEND_GITHUB,
                        report = gh?.report
                            ?: "vps failed for ${req.repo}: ${vpsTry.exceptionOrNull()?.message ?: "no result"}",
                        fellBack = true
                    )
                }
            }
        }.getOrElse { t ->
            WorkspaceExecutionSeam.ExecResult(
                ok = false,
                backend = if (vpsEnabled) WorkspaceExecutionSeam.BACKEND_VPS else WorkspaceExecutionSeam.BACKEND_GITHUB,
                report = "seam error for ${req.repo}: ${t.message}",
                fellBack = false
            )
        }
    }
}

/** Mevcut GitHub/QuickCheck/CloudTool yollarını saran ince kabuk; yönlendirme tek noktada kalır. */
class GitHubActionsSeam(
    private val handler: suspend (operation: String, req: WorkspaceExecutionSeam.ExecRequest) -> WorkspaceExecutionSeam.ExecResult,
) : WorkspaceExecutionSeam {

    override suspend fun runBuildAndTest(req: WorkspaceExecutionSeam.ExecRequest): WorkspaceExecutionSeam.ExecResult =
        handler("runBuildAndTest", req)

    override suspend fun runQuickCheck(req: WorkspaceExecutionSeam.ExecRequest): WorkspaceExecutionSeam.ExecResult =
        handler("runQuickCheck", req)

    override suspend fun searchCode(repo: String, query: String): WorkspaceExecutionSeam.ExecResult =
        handler("searchCode", WorkspaceExecutionSeam.ExecRequest(repo = repo, branch = "", command = "search:$query"))

    override suspend fun querySymbols(repo: String, name: String): WorkspaceExecutionSeam.ExecResult =
        handler("querySymbols", WorkspaceExecutionSeam.ExecRequest(repo = repo, branch = "", command = "symbols:$name"))

    override suspend fun buildApk(repo: String, branch: String): WorkspaceExecutionSeam.ExecResult =
        handler("buildApk", WorkspaceExecutionSeam.ExecRequest(repo = repo, branch = branch, command = "buildApk"))

    override suspend fun runCloudTool(repo: String, tool: String, inputs: JSONObject): WorkspaceExecutionSeam.ExecResult =
        handler("runCloudTool", WorkspaceExecutionSeam.ExecRequest(repo = repo, branch = "", command = "cloud:$tool"))
}
