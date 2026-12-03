package com.suarez.coder.llm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger

class CoreHardeningLlmAndHttpTest {

    @Test
    fun httpExecute_retriesUnknownHostExceptionUpTo3TimesWithExponentialBackoff() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"ok\":true}"))
        server.start()
        try {
            val dnsCalls = AtomicInteger(0)
            val delays = ArrayList<Long>()
            val testClient = OkHttpClient.Builder()
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        val n = dnsCalls.incrementAndGet()
                        if (n <= 3) throw UnknownHostException("Unable to resolve host \"$hostname\": No address associated with hostname")
                        return listOf(InetAddress.getByName("127.0.0.1"))
                    }
                })
                .build()

            val req = Request.Builder()
                .url("http://api.github.com:${server.port}/repos/Suarez1907/coder")
                .build()

            val res = Http.executeWithRetry(
                request = req,
                client = testClient,
                backoffsMs = Http.RETRY_BACKOFF_MS,
                jitterMs = { 0L },
                sleep = { ms -> delays += ms },
            )

            assertEquals(200, res.code)
            assertEquals("{\"ok\":true}", res.body)
            assertEquals(4, dnsCalls.get())
            assertEquals(listOf(500L, 1_500L, 3_000L), delays)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun httpExecute_throwsUnknownHostExceptionAfter3RetriesExhausted() = runBlocking {
        val dnsCalls = AtomicInteger(0)
        val delays = ArrayList<Long>()
        val testClient = OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    dnsCalls.incrementAndGet()
                    throw UnknownHostException("5G DNS drop for $hostname")
                }
            })
            .build()

        val req = Request.Builder().url("https://api.github.com/user").build()
        try {
            Http.executeWithRetry(
                request = req,
                client = testClient,
                backoffsMs = Http.RETRY_BACKOFF_MS,
                jitterMs = { 0L },
                sleep = { ms -> delays += ms },
            )
            fail("Expected UnknownHostException after 3 retries")
        } catch (e: UnknownHostException) {
            assertTrue(e.message.orEmpty().contains("api.github.com"))
        }

        assertEquals(4, dnsCalls.get())
        assertEquals(listOf(500L, 1_500L, 3_000L), delays)
    }

    @Test
    fun httpExecute_retriesSocketTimeoutConnectAndSocketExceptionWithBoundedJitter() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("recovered"))
        server.start()
        try {
            val attempts = AtomicInteger(0)
            val delays = ArrayList<Long>()
            val testClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    when (attempts.incrementAndGet()) {
                        1 -> throw SocketTimeoutException("5G read timeout")
                        2 -> throw ConnectException("Connection refused on 5G handoff")
                        3 -> throw SocketException("Software caused connection abort")
                        else -> chain.proceed(chain.request())
                    }
                })
                .build()

            val req = Request.Builder().url(server.url("/repos/Suarez1907/coder")).build()
            val res = Http.executeWithRetry(
                request = req,
                client = testClient,
                backoffsMs = Http.RETRY_BACKOFF_MS,
                jitterMs = { base -> Http.computeJitterMs(base, sample = 0.5) },
                sleep = { ms -> delays += ms },
            )

            assertEquals(200, res.code)
            assertEquals("recovered", res.body)
            assertEquals(4, attempts.get())
            assertEquals(3, delays.size)
            assertTrue("Expected positive jitter on 500ms base: ${delays[0]}", delays[0] > 500L && delays[0] <= 500L + Http.MAX_JITTER_MS)
            assertTrue("Expected positive jitter on 1500ms base: ${delays[1]}", delays[1] > 1_500L && delays[1] <= 1_500L + Http.MAX_JITTER_MS)
            assertTrue("Expected positive jitter on 3000ms base: ${delays[2]}", delays[2] > 3_000L && delays[2] <= 3_000L + Http.MAX_JITTER_MS)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun httpExecute_doesNotSwallowCancellationExceptionDuringRetry() = runBlocking {
        val attempts = AtomicInteger(0)
        val firstSleepEntered = CompletableDeferred<Unit>()
        val testClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor {
                attempts.incrementAndGet()
                throw SocketTimeoutException("5G timeout")
            })
            .build()

        val req = Request.Builder().url("http://127.0.0.1:1/cancel-test").build()
        var caughtCancel = false
        val job = launch {
            try {
                Http.executeWithRetry(
                    request = req,
                    client = testClient,
                    backoffsMs = Http.RETRY_BACKOFF_MS,
                    sleep = { ms ->
                        firstSleepEntered.complete(Unit)
                        delay(ms + 5_000L)
                    },
                )
            } catch (ce: CancellationException) {
                caughtCancel = true
                throw ce
            }
        }
        firstSleepEntered.await()
        job.cancel()
        job.join()

        assertTrue("CancellationException must propagate without being swallowed", caughtCancel)
        assertTrue(job.isCancelled)
        assertEquals(1, attempts.get())
    }

    @Test
    fun httpExecute_doesNotRetryNonTransientIOException() = runBlocking {
        val attempts = AtomicInteger(0)
        val delays = ArrayList<Long>()
        val testClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor {
                attempts.incrementAndGet()
                throw IOException("non-transient protocol failure")
            })
            .build()

        val req = Request.Builder().url("http://127.0.0.1:1/test").build()
        try {
            Http.executeWithRetry(
                request = req,
                client = testClient,
                backoffsMs = Http.RETRY_BACKOFF_MS,
                jitterMs = { 0L },
                sleep = { ms -> delays += ms },
            )
            fail("Expected immediate IOException")
        } catch (e: IOException) {
            assertEquals("non-transient protocol failure", e.message)
        }

        assertEquals(1, attempts.get())
        assertTrue(delays.isEmpty())
    }

    @Test
    fun httpExecute_publicApi_retriesTransientUnknownHostException() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
        server.start()
        try {
            val dnsCalls = AtomicInteger(0)
            val testClient = OkHttpClient.Builder()
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        return if (dnsCalls.incrementAndGet() == 1) {
                            throw UnknownHostException(hostname)
                        } else {
                            listOf(InetAddress.getByName("127.0.0.1"))
                        }
                    }
                })
                .build()

            val req = Request.Builder()
                .url("http://api.github.com:${server.port}/ping")
                .build()
            val res = Http.execute(req, testClient)

            assertEquals(200, res.code)
            assertEquals("ok", res.body)
            assertEquals(2, dnsCalls.get())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun gemini4_omitsTemperatureAndThinkingBudgetFromGenerationConfig() {
        val opts = CallOptions(temperature = 0.7, topP = 0.95, maxOutputTokens = 16_384, thinkingLevel = "high")

        for (model in listOf("gemini-4-neon", "gemini-4-carbon", "gemini-4-hydrogen", "models/gemini-4-carbon", "google/gemini-4-carbon:latest")) {
            val body = GeminiClient("k", model).requestBodyForTest("SYS", listOf(ChatMessage.User("merhaba")), options = opts)
            val gen = body.getJSONObject("generationConfig")
            assertFalse("temperature must be omitted for $model", gen.has("temperature"))
            assertFalse("thinkingBudget must be omitted for $model", gen.has("thinkingBudget"))
            assertFalse("thinking_budget must be omitted for $model", gen.has("thinking_budget"))
            val tc = gen.getJSONObject("thinkingConfig")
            assertFalse("thinkingConfig.thinkingBudget must be omitted for $model", tc.has("thinkingBudget"))
            assertFalse("thinkingConfig.thinking_budget must be omitted for $model", tc.has("thinking_budget"))
            assertEquals(0.95, gen.getDouble("topP"), 1e-9)
        }

        // Sanitizer also cleans pre-populated temperature / thinking_budget / EXTRA fields
        val dirtyGen = JSONObject()
            .put("temperature", 0.5)
            .put("thinkingBudget", 4096)
            .put("thinking_budget", 4096)
            .put("thinkingConfig", JSONObject().put("thinkingLevel", "EXTRA").put("thinking_budget", 1024))
        GeminiClient.sanitizeGemini4GenerationConfig("gemini-4-carbon", dirtyGen)
        assertFalse(dirtyGen.has("temperature"))
        assertFalse(dirtyGen.has("thinkingBudget"))
        assertFalse(dirtyGen.has("thinking_budget"))
        val cleanTc = dirtyGen.getJSONObject("thinkingConfig")
        assertFalse(cleanTc.has("thinking_budget"))
        assertEquals("high", cleanTc.getString("thinkingLevel"))

        for (legacy in listOf("gemini-3.8-flash", "gemini-2.5-pro")) {
            val body = GeminiClient("k", legacy).requestBodyForTest("SYS", listOf(ChatMessage.User("merhaba")), options = opts)
            val gen = body.getJSONObject("generationConfig")
            assertTrue("temperature must remain present for $legacy", gen.has("temperature"))
            assertEquals(0.7, gen.getDouble("temperature"), 1e-9)
        }
    }

    @Test
    fun gemini4Carbon_clampsXhighAndExtraThinkingLevelToHigh() {
        val carbon = GeminiClient("k", "gemini-4-carbon")
        for (raw in listOf("xhigh", "XHIGH", "EXTRA", "extra", "extra_high", "extra-high")) {
            assertEquals("Expected $raw to clamp to high", "high", carbon.thinkingConfig(raw)?.getString("thinkingLevel"))
            val body = carbon.requestBodyForTest(
                "SYS",
                listOf(ChatMessage.User("plan")),
                options = CallOptions(thinkingLevel = raw),
            )
            assertEquals(
                "high",
                body.getJSONObject("generationConfig").getJSONObject("thinkingConfig").getString("thinkingLevel"),
            )
        }

        val neon = GeminiClient("k", "gemini-4-neon")
        assertEquals("xhigh", neon.thinkingConfig("xhigh")?.getString("thinkingLevel"))
        assertEquals("xhigh", neon.thinkingConfig("EXTRA")?.getString("thinkingLevel"))
    }

    @Test
    fun gemini4_neverSendsMinimalThinkingLevel() {
        for (model in listOf("gemini-4-neon", "gemini-4-carbon", "gemini-4-hydrogen")) {
            val client = GeminiClient("k", model)
            assertEquals("low", client.thinkingConfig(null, minimal = true)?.getString("thinkingLevel"))
            assertEquals("low", client.thinkingConfig("minimal", minimal = false)?.getString("thinkingLevel"))
            assertEquals("low", client.thinkingConfig("MINIMAL", minimal = false)?.getString("thinkingLevel"))
            val body = client.requestBodyForTest(
                "SYS",
                listOf(ChatMessage.User("hizli")),
                options = CallOptions(thinkingLevel = "minimal"),
            )
            assertEquals(
                "low",
                body.getJSONObject("generationConfig").getJSONObject("thinkingConfig").getString("thinkingLevel"),
            )
        }

        val flashLite = GeminiClient("k", "gemini-3.1-flash-lite")
        assertEquals("minimal", flashLite.thinkingConfig(null, minimal = true)?.getString("thinkingLevel"))
    }
}
