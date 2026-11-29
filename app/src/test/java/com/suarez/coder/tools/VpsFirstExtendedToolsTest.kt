package com.suarez.coder.tools

import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.data.Settings
import com.suarez.coder.execution.SandboxHttp
import com.suarez.coder.execution.SandboxResponse
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/**
 * search/symbols/APK/lint uçlarının VPS-First yönlendirmesi: sıcak VPS varsa oradan,
 * erişilemezse null dönüp GitHub Actions'a düşülür.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class VpsFirstExtendedToolsTest {

    private fun registry(backend: String = "sandbox"): ToolRegistry {
        val settings = Settings(ApplicationProvider.getApplicationContext<android.content.Context>()).apply {
            executionBackend = backend
            sandboxUrl = "https://sandbox.example"
            sandboxToken = "tok"
            sandboxWakeUrl = ""
            githubToken = ""
        }
        return ToolRegistry(settings)
    }

    private fun healthyHttp(): SandboxHttp = SandboxHttp { method, url, _, _, _ ->
        when {
            url.endsWith("/health") -> SandboxResponse(200, "ok", 12)
            url.endsWith("/v1/search") && method == "POST" -> SandboxResponse(200, "A.kt:1  fun a()", 15)
            url.endsWith("/v1/symbols") && method == "POST" -> SandboxResponse(200, "A.kt:1  fun a()", 18)
            url.endsWith("/v1/apk") && method == "POST" -> SandboxResponse(200, "app-release.apk hazır", 200)
            url.endsWith("/v1/jobs") && method == "POST" -> SandboxResponse(200, "0 lint hatası", 25)
            else -> SandboxResponse(404, "unexpected $url", 1)
        }
    }

    private val downHttp = SandboxHttp { _, _, _, _, _ -> throw IOException("VPS down") }

    @Test
    fun searchCodeUsesHotVps() = runBlocking {
        val reg = registry()
        reg.sandboxHttpFactory = { healthyHttp() }
        val out = reg.vpsFirstSearchCode("me/app", "fun a")
        assertTrue(out!!.startsWith("[VPS Sandbox · "))
        assertTrue(out.contains("A.kt:1"))
    }

    @Test
    fun querySymbolsUsesHotVps() = runBlocking {
        val reg = registry()
        reg.sandboxHttpFactory = { healthyHttp() }
        val out = reg.vpsFirstSymbols("me/app", "a", "A.kt")
        assertTrue(out!!.startsWith("[VPS Sandbox · "))
        assertTrue(out.contains("fun a()"))
    }

    @Test
    fun apkBuildUsesHotVps() = runBlocking {
        val reg = registry()
        reg.sandboxHttpFactory = { healthyHttp() }
        val out = reg.vpsFirstApk("me/app", "main")
        assertTrue(out!!.startsWith("[VPS Sandbox · "))
        assertTrue(out.contains("app-release.apk"))
    }

    @Test
    fun lintUsesHotVpsWithoutGithub() = runBlocking {
        val reg = registry()
        reg.sandboxHttpFactory = { healthyHttp() }
        val out = reg.lint("me/app", "main", null, 15)
        assertTrue(out.startsWith("[VPS Sandbox · "))
        assertTrue(out.contains("0 lint hatası"))
    }

    @Test
    fun unreachableVpsReturnsNullForEveryEndpoint() = runBlocking {
        val reg = registry()
        reg.sandboxHttpFactory = { downHttp }
        assertNull(reg.vpsFirstSearchCode("me/app", "q"))
        assertNull(reg.vpsFirstSymbols("me/app", "a", null))
        assertNull(reg.vpsFirstApk("me/app", "main"))
        assertNull(reg.vpsFirstJob("lint", "{}"))
    }

    @Test
    fun githubBackendSkipsVps() = runBlocking {
        val reg = registry("github")
        var attempted = false
        reg.sandboxHttpFactory = { attempted = true; healthyHttp() }
        assertNull(reg.vpsFirstSearchCode("me/app", "q"))
        assertNull(reg.vpsFirstApk("me/app", "main"))
        assertFalse(attempted)
    }
}
