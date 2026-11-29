package com.suarez.coder

import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.apk.ApkDownloader
import com.suarez.coder.cloudtools.CloudToolRunner
import com.suarez.coder.data.Settings
import com.suarez.coder.execution.SandboxHttp
import com.suarez.coder.execution.SandboxResponse
import com.suarez.coder.tools.ToolException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/** CommitGuards.quickCheck'in VPS-first bağlantısı: sandbox seçiliyken sıcak VPS'e gidilir, GitHub Actions'a failover yapılmaz. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CommitGuardsVpsWiringTest {
    @get:Rule val tmp = TemporaryFolder()

    private val changes = listOf(Triple("app/src/main/java/com/suarez/coder/Foo.kt", null as String?, "class Foo"))

    /** Agent + ToolRegistry, sandbox backend ve scriptlenmiş SandboxHttp ile. */
    private fun wired(jobBody: String): Pair<com.suarez.coder.agent.Agent, ScriptedHttp> {
        val s = Settings(ApplicationProvider.getApplicationContext<android.content.Context>()).apply {
            executionBackend = "sandbox"
            sandboxUrl = "https://sandbox.example"
            sandboxToken = "tok"
            sandboxWakeUrl = ""
            githubToken = ""
            quickCheck = true
            quickCheckAdaptive = false
            targetedTests = false
        }
        val agent = com.suarez.coder.agent.Agent(s)
        val http = ScriptedHttp(jobBody)
        agent.tools.sandboxHttpFactory = { http }
        agent.tools.cloud = CloudToolRunner(
            agent.tools.github,
            ApkDownloader({ s.githubToken }, tmp.newFolder("apk"), OkHttpClient()),
            tmp.newFolder("out"),
            ciErrors = { _, _ -> "" },
        )
        return agent to http
    }

    @Test fun sandboxSelectedGoesToHotVpsNotGitHubActions() = runBlocking {
        val (agent, http) = wired("[BASARILI] BUILD SUCCESSFUL in 3s")
        agent.guards.quickCheck("me/app", "dev", changes)
        assertEquals(1, http.jobs) // VPS'e tam bir jobs çağrısı...
        assertTrue(http.factoryUsed) // ...test fabrikası üzerinden (defaultSandboxHttp değil)
        val body = http.jobsBodies.single()
        assertTrue(body.contains("\"files\""))
        assertTrue(body.contains("Foo.kt"))
        assertFalse(body.contains("run_cloud_tool")) // GitHub Actions akışına düşmedi
    }

    @Test fun vpsBasarisizBodyBlocksTheCommitWithoutGithubFailover() = runBlocking {
        val (agent, http) = wired("[BASARISIZ] e: file:///app/Foo.kt:1:5 Unresolved reference: Bar")
        try {
            agent.guards.quickCheck("me/app", "dev", changes)
            fail("[BASARISIZ] yanıtında commit durdurulmalıydı; GitHub Actions'a failover yapılırsa buraya düşülmez")
        } catch (e: ToolException) {
            assertTrue((e.message ?: "").contains("[VPS"))
        }
        assertEquals(1, http.jobs) // yalnızca VPS çağrıldı
        assertFalse(http.jobsBodies.single().contains("run_cloud_tool"))
    }

    private class ScriptedHttp(private val jobBody: String) : SandboxHttp {
        var jobs = 0
        var factoryUsed = false
        val jobsBodies = ArrayList<String>()
        override suspend fun request(method: String, url: String, token: String, body: String?, timeoutMs: Long): SandboxResponse {
            factoryUsed = true
            return when {
                url.endsWith("/health") -> SandboxResponse(200, "{\"ok\":true}", 5)
                url.endsWith("/v1/jobs") -> { jobs++; jobsBodies += body ?: ""; SandboxResponse(200, jobBody, 40) }
                else -> throw IOException("Beklenmeyen istek: $method $url (GitHub Actions failover'ı olmamalıydı)")
            }
        }
    }
}
