package com.suarez.coder.tools

import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.data.Settings
import com.suarez.coder.execution.SandboxHttp
import com.suarez.coder.execution.SandboxResponse
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/** ci_wait'in VPS-First yönlendirmesi: sandbox seçiliyken önce sıcak VPS, erişilemezse GitHub Actions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class VpsFirstCiWaitTest {

    private fun registry(backend: String = "sandbox"): Pair<Settings, ToolRegistry> {
        val s = Settings(ApplicationProvider.getApplicationContext<android.content.Context>()).apply {
            executionBackend = backend
            sandboxUrl = "https://sandbox.example"
            sandboxToken = "tok"
            sandboxWakeUrl = ""
            githubToken = ""
        }
        return s to ToolRegistry(s)
    }

    /** Sağlıklı VPS: /health 200, /v1/jobs testleri geçen çıktı döner. */
    private fun healthyHttp(buildOutput: String = "BUILD SUCCESSFUL in 12s\nall tests passed"): SandboxHttp = SandboxHttp { method, url, _, _, _ ->
        when {
            url.endsWith("/health") -> SandboxResponse(200, "ok", 30)
            url.endsWith("/v1/jobs") && method == "POST" -> SandboxResponse(200, buildOutput, 40)
            else -> SandboxResponse(404, "unexpected $method $url", 1)
        }
    }

    /** Erişilemez VPS: her istek düşer. */
    private val downHttp = SandboxHttp { _, _, _, _, _ -> throw IOException("VPS down") }

    @Test
    fun sandboxHealthyCiWaitReturnsVpsResultWithoutGithub() = runBlocking {
        val (_, reg) = registry("sandbox")
        var githubCalled = false
        reg.sandboxHttpFactory = { healthyHttp() }
        reg.ciWaitGithubRunner = { _, _, _ -> githubCalled = true; "[GH] yanlışlıkla çağrıldı" }
        val out = reg.ciWait("me/app", "dev", 1)
        assertTrue(out.startsWith("[VPS Sandbox · "))
        assertTrue(out.contains("all tests passed"))
        assertFalse(githubCalled)
    }

    @Test
    fun vpsBuildFailureThrowsToolExceptionWithHeader() = runBlocking {
        val (_, reg) = registry("sandbox")
        reg.sandboxHttpFactory = { healthyHttp("e: file:///app/Test.kt:10 Unresolved reference: foo") }
        val err = runCatching { reg.ciWait("me/app", "dev", 1) }.exceptionOrNull()
        assertTrue(err is ToolException)
        val msg = (err as ToolException).message ?: ""
        assertTrue(msg.startsWith("[VPS Sandbox · "))
        assertTrue(msg.contains("Unresolved reference"))
    }

    @Test
    fun unreachableVpsFallsBackToGithubActions() = runBlocking {
        val (_, reg) = registry("sandbox")
        var githubCalled = false
        reg.sandboxHttpFactory = { downHttp }
        reg.ciWaitGithubRunner = { _, _, _ -> githubCalled = true; "Commit abc1234:\n- build: success" }
        assertNull(reg.vpsFirstCiWait("me/app", "dev"))
        val out = reg.ciWait("me/app", "dev", 1)
        assertTrue(githubCalled)
        assertTrue(out.startsWith(CI_WAIT_GH_FAILOVER_NOTE))
        assertTrue(out.contains("build: success"))
    }

    @Test
    fun githubBackendSkipsVpsWhenSandboxNotSelected() = runBlocking {
        val (_, reg) = registry("github")
        var vpsAttempted = false
        reg.sandboxHttpFactory = { vpsAttempted = true; downHttp }
        var githubCalled = false
        reg.ciWaitGithubRunner = { _, _, _ -> githubCalled = true; "Commit abc1234:\n- build: success" }
        val out = reg.ciWait("me/app", "dev", 1)
        assertFalse(vpsAttempted)
        assertTrue(githubCalled)
        assertTrue(out.contains("build: success"))
    }

    @Test
    fun failoverNoteMentionsGithubAndVps() {
        assertEquals("[GitHub Actions · VPS erişilemedi]", CI_WAIT_GH_FAILOVER_NOTE)
    }
}
