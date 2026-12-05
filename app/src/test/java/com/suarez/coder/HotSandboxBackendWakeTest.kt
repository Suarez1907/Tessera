package com.suarez.coder

import com.suarez.coder.execution.ExecResult
import com.suarez.coder.execution.ExecutionBackend
import com.suarez.coder.execution.HotSandboxBackend
import com.suarez.coder.execution.SandboxHttp
import com.suarez.coder.execution.SandboxResponse
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class HotSandboxBackendWakeTest {

    private data class RecordedCall(
        val method: String,
        val url: String,
        val token: String,
        val body: String?,
        val timeoutMs: Long,
    )

    @Test
    fun wakesVmUpdatesDynamicIpAndRunsJobWith180sTimeout() = runBlocking {
        val calls = mutableListOf<RecordedCall>()
        var healthAttempts = 0
        val newBaseUrl = "http://34.12.34.56:8080"
        val wakeEndpoint = "https://us-central1-proj.cloudfunctions.net/wake-sandbox"

        val http = SandboxHttp { method, url, token, body, timeoutMs ->
            calls += RecordedCall(method, url, token, body, timeoutMs)
            when {
                url == wakeEndpoint && method == "POST" ->
                    SandboxResponse(200, """{"status":"started","url":"$newBaseUrl"}""", 120)
                url.endsWith("/health") -> {
                    healthAttempts++
                    if (healthAttempts == 1) throw IOException("VM asleep")
                    SandboxResponse(200, """{"ok":true}""", 35)
                }
                url == "$newBaseUrl/v1/jobs" && method == "POST" ->
                    SandboxResponse(200, """{"id":"job-wake-1"}""", 400)
                else -> SandboxResponse(404, "unexpected $method $url", 1)
            }
        }

        val fallback = CountingBackend()
        var updatedUrl: String? = null
        val hot = HotSandboxBackend(
            baseUrl = "http://34.99.99.99:8080",
            token = "secret-tok",
            http = http,
            fallback = fallback,
            wakeUrl = wakeEndpoint,
            wakePollIntervalMs = 10L,
            wakeMaxWaitMs = 500L,
            onUrlUpdated = { updatedUrl = it },
        )

        val result = hot.runBuildAndTest("Suarez1907/coder", "dev", "./gradlew test")

        assertEquals("sandbox", result.backendId)
        assertTrue(result.ok)
        assertNull(result.notice)
        assertEquals(0, fallback.builds)

        assertEquals(newBaseUrl, updatedUrl)

        val wakeCall = calls.first { it.url == wakeEndpoint }
        assertEquals("POST", wakeCall.method)
        assertEquals("secret-tok", wakeCall.token)
        assertEquals(HotSandboxBackend.WAKE_TIMEOUT_MS, wakeCall.timeoutMs)

        val secondHealth = calls.filter { it.url.endsWith("/health") }[1]
        assertEquals("$newBaseUrl/v2/health", secondHealth.url)

        val jobCall = calls.first { it.url.endsWith("/v1/jobs") }
        assertEquals("$newBaseUrl/v1/jobs", jobCall.url)
        // Soğuk Gradle derlemeleri için iş bütçesi 360 sn'ye çıkarıldı (fix/proactive-landmine-hardening).
        assertEquals(360_000L, jobCall.timeoutMs)
        assertEquals(HotSandboxBackend.JOB_TIMEOUT_MS, jobCall.timeoutMs)
    }

    @Test
    fun blankWakeUrlFallsBackDirectlyToGitHubActions() = runBlocking {
        val calls = mutableListOf<RecordedCall>()
        val http = SandboxHttp { method, url, token, body, timeoutMs ->
            calls += RecordedCall(method, url, token, body, timeoutMs)
            throw IOException("VM unreachable")
        }
        val fallback = CountingBackend()
        val hot = HotSandboxBackend(
            baseUrl = "http://34.99.99.99:8080",
            token = "secret-tok",
            http = http,
            fallback = fallback,
            wakeUrl = "",
        )

        val result = hot.runBuildAndTest("Suarez1907/coder", "dev", "./gradlew test")

        assertEquals("github", result.backendId)
        assertEquals(HotSandboxBackend.FAILOVER, result.notice)
        assertEquals(1, fallback.builds)
        assertEquals(1, calls.size)
        assertTrue(calls.single().url.endsWith("/health"))
    }

    @Test
    fun pingLabelWakesVmAndReturnsMs() = runBlocking {
        var healthAttempts = 0
        val newBaseUrl = "http://34.56.78.90:8080"
        val wakeEndpoint = "https://wake-sandbox-abc.a.run.app"
        val http = SandboxHttp { method, url, _, _, _ ->
            when {
                url == wakeEndpoint && method == "POST" ->
                    SandboxResponse(200, """{"status":"RUNNING","url":"$newBaseUrl"}""", 100)
                url.endsWith("/health") -> {
                    healthAttempts++
                    if (healthAttempts == 1) throw IOException("VM asleep")
                    SandboxResponse(200, """{"ok":true}""", 42)
                }
                else -> SandboxResponse(404, "unexpected", 1)
            }
        }
        val hot = HotSandboxBackend(
            baseUrl = "http://34.99.99.99:8080",
            token = "secret-tok",
            http = http,
            fallback = CountingBackend(),
            wakeUrl = wakeEndpoint,
            wakePollIntervalMs = 10L,
            wakeMaxWaitMs = 500L,
        )

        val label = hot.pingLabel()

        assertEquals("Bağlantıyı Test Et · 42 ms", label)
    }

    @Test
    fun wakeTimeoutFallsBackSilentlyToGitHubActions() = runBlocking {
        val wakeEndpoint = "https://us-central1-proj.cloudfunctions.net/wake-sandbox"
        val http = SandboxHttp { method, url, _, _, _ ->
            if (url == wakeEndpoint && method == "POST") {
                SandboxResponse(200, """{"status":"starting"}""", 50)
            } else {
                throw IOException("still booting")
            }
        }
        val fallback = CountingBackend()
        val hot = HotSandboxBackend(
            baseUrl = "http://34.99.99.99:8080",
            token = "secret-tok",
            http = http,
            fallback = fallback,
            wakeUrl = wakeEndpoint,
            wakePollIntervalMs = 10L,
            wakeMaxWaitMs = 40L,
        )

        val result = hot.runBuildAndTest("Suarez1907/coder", "dev", "./gradlew test")

        assertEquals("github", result.backendId)
        assertEquals(HotSandboxBackend.FAILOVER, result.notice)
        assertEquals(1, fallback.builds)
    }

    private class CountingBackend : ExecutionBackend {
        var builds = 0
        override val id = "github"
        override suspend fun runBuildAndTest(repo: String, branch: String, command: String): ExecResult {
            builds++
            return ExecResult(id, true, "github $command")
        }
        override suspend fun runCloudTool(tool: String, scriptPath: String, outputDir: String) =
            ExecResult(id, true, "github").also { builds++ }
        override suspend fun captureVisualSnapshots(repo: String, branch: String) = ExecResult(id, true, "github")
    }
}
