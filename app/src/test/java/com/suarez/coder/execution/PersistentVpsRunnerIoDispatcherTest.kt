package com.suarez.coder.execution

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * `control()` / `evictAll()` IO-dispatcher güvenliği:
 * - `control()` ana dispatcher'dan çağrılsa bile blocking HTTP IO'da çalışır.
 * - Kaynak kablolaması: `evictAll()` ve HTTP yürütmesi `withContext(Dispatchers.IO)` içinde.
 */
class PersistentVpsRunnerIoDispatcherTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun repoRoot(): File {
        var cur: File? = File(".").canonicalFile
        while (cur != null) {
            if (File(cur, "app/src/main/java/com/suarez/coder/execution/PersistentVpsRunnerClient.kt").exists()) return cur
            cur = cur.parentFile
        }
        error("Repo root bulunamadı: ${File(".").canonicalPath}")
    }

    @Test
    fun control_runs_blocking_http_on_io_dispatcher_even_from_main_context() =
        runBlocking {
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"status":"paused"}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"status":"running"}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"status":"cancelled"}"""))

            val client =
                PersistentVpsRunnerClient(
                    baseUrl = server.url("/").toString().trimEnd('/'),
                    token = "tok-io",
                    http = OkHttpClient(),
                )

            // Ana thread benzeri bağlamdan (Dispatchers.Main yoksa varsayılan) çağrı:
            // blocking iş IO'ya taşınmalı, NetworkOnMainThreadException fırlatılmamalı.
            val paused = withContext(Dispatchers.Default) { client.pause("job-io-1") }
            assertTrue(paused.ok)
            assertEquals("paused", paused.status)

            val resumed = client.resume("job-io-1")
            assertTrue(resumed.ok)
            assertEquals("running", resumed.status)

            val cancelled = client.cancel("job-io-1")
            assertTrue(cancelled.ok)
            assertEquals("cancelled", cancelled.status)

            assertEquals("/v2/jobs/job-io-1/control", server.takeRequest().path)
            assertEquals("/v2/jobs/job-io-1/control", server.takeRequest().path)
            assertEquals("/v2/jobs/job-io-1/control", server.takeRequest().path)
        }

    @Test
    fun source_wraps_evictAll_and_control_http_in_io_dispatcher() {
        val src =
            File(
                repoRoot(),
                "app/src/main/java/com/suarez/coder/execution/PersistentVpsRunnerClient.kt",
            ).readText()

        assertTrue(
            "evictAll IO içinde olmalı",
            src.contains("withContext(Dispatchers.IO) { streamHttp.connectionPool.evictAll() }"),
        )
        assertTrue(
            "control HTTP yürütmesi IO içinde olmalı",
            src.contains("return withContext(Dispatchers.IO) {"),
        )
        // Ham (sarmalanmamış) evictAll satırı kalmamalı.
        val bareEvict =
            src.lineSequence().any { line ->
                line.trim() == "streamHttp.connectionPool.evictAll()"
            }
        assertTrue("çıplak evictAll satırı kalmamalı", !bareEvict)
    }
}
