package com.suarez.coder

import com.suarez.coder.agent.QuickCheck
import com.suarez.coder.apk.ApkDownloader
import com.suarez.coder.cloudtools.CloudToolRunner
import com.suarez.coder.execution.ExecResult
import com.suarez.coder.execution.ExecutionBackend
import com.suarez.coder.execution.HotSandboxBackend
import com.suarez.coder.execution.SandboxHttp
import com.suarez.coder.execution.SandboxResponse
import com.suarez.coder.tools.GitHub
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class QuickCheckVpsFirstTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun quickCheck(): QuickCheck {
        val gh = GitHub { "" }
        val runner = CloudToolRunner(gh, ApkDownloader({ "" }, tmp.newFolder("apk"), OkHttpClient()), tmp.newFolder("out"), ciErrors = { _, _ -> "" })
        return QuickCheck(gh, runner) { _, _ -> "" }
    }

    private fun hot(http: SandboxHttp): HotSandboxBackend =
        HotSandboxBackend("https://sandbox.example", "tok", http, CountingBackend(), wakeUrl = "")

    private val changes = listOf(Triple("app/src/main/java/Foo.kt", null as String?, "class Foo"))

    @Test fun healthyVpsReturnsVpsResultWithoutGitHub() = runBlocking {
        val http = ScriptedHttp(healthy = true, jobBody = "BUILD SUCCESSFUL")
        val r = quickCheck().checkVps(hot(http), "me/app", "dev", changes, listOf("app/src/test/java/FooTest.kt"))
        requireNotNull(r)
        assertTrue(r.ok)
        assertTrue(r.report.contains("[VPS"))
        assertTrue(http.jobsBodies.single().contains("\"files\""))
        assertTrue(http.jobsBodies.single().contains("Foo.kt"))
        assertTrue(http.jobsBodies.single().contains("--tests FooTest"))
    }

    @Test fun healthyVpsBuildFailureIsReportedAsFailure() = runBlocking {
        val http = ScriptedHttp(healthy = true, jobBody = "e: file:///Foo.kt:1: boom\nFAILURE: Build failed")
        val r = quickCheck().checkVps(hot(http), "me/app", "dev", changes)
        requireNotNull(r)
        assertFalse(r.ok)
        assertTrue(r.report.contains("VPS"))
    }

    @Test fun unreachableVpsReturnsNullSoCallerFallsBackToGitHubActions() = runBlocking {
        val http = ScriptedHttp(healthy = false, jobBody = "")
        val r = quickCheck().checkVps(hot(http), "me/app", "dev", changes)
        assertNull(r) // null => CommitGuards.quickCheck GitHub Actions akışına düşer
    }

    private class ScriptedHttp(private val healthy: Boolean, private val jobBody: String) : SandboxHttp {
        val jobsBodies = ArrayList<String>()
        override suspend fun request(method: String, url: String, token: String, body: String?, timeoutMs: Long): SandboxResponse {
            if (url.endsWith("/health")) {
                if (!healthy) throw IOException("down")
                return SandboxResponse(200, "{\"ok\":true}", 10)
            }
            if (url.endsWith("/v1/jobs")) {
                jobsBodies += body ?: ""
                return SandboxResponse(200, jobBody, 500)
            }
            return SandboxResponse(404, "{}", 1)
        }
    }

    private class CountingBackend : ExecutionBackend {
        override val id = "github"
        override suspend fun runBuildAndTest(repo: String, branch: String, command: String) = ExecResult(id, true, "github")
        override suspend fun runCloudTool(tool: String, scriptPath: String, outputDir: String) = ExecResult(id, true, "github")
        override suspend fun captureVisualSnapshots(repo: String, branch: String) = ExecResult(id, true, "github")
    }
}
