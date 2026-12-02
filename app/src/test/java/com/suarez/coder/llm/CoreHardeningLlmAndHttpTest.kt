package com.suarez.coder.llm

import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger

class CoreHardeningLlmAndHttpTest {

    @Test
    fun httpExecute_retriesUnknownHostExceptionUpTo2TimesWith2sAnd4sBackoff() = runBlocking {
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
                        if (n <= 2) throw UnknownHostException("Unable to resolve host \"$hostname\": No address associated with hostname")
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
                sleep = { ms -> delays += ms },
            )

            assertEquals(200, res.code)
            assertEquals("{\"ok\":true}", res.body)
            assertEquals(3, dnsCalls.get())
            assertEquals(listOf(2_000L, 4_000L), delays)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun httpExecute_throwsUnknownHostExceptionAfter2RetriesExhausted() = runBlocking {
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
                sleep = { ms -> delays += ms },
            )
            fail("Expected UnknownHostException after 2 retries")
        } catch (e: UnknownHostException) {
            assertTrue(e.message.orEmpty().contains("api.github.com"))
        }

        assertEquals(3, dnsCalls.get())
        assertEquals(listOf(2_000L, 4_000L), delays)
    }

    @Test
    fun httpExecute_retriesSocketTimeoutAndSocketException() = runBlocking {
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
                        2 -> throw SocketException("Software caused connection abort")
                        else -> chain.proceed(chain.request())
                    }
                })
                .build()

            val req = Request.Builder().url(server.url("/repos/Suarez1907/coder")).build()
            val res = Http.executeWithRetry(
                request = req,
                client = testClient,
                backoffsMs = Http.RETRY_BACKOFF_MS,
                sleep = { ms -> delays += ms },
            )

            assertEquals(200, res.code)
            assertEquals("recovered", res.body)
            assertEquals(3, attempts.get())
            assertEquals(listOf(2_000L, 4_000L), delays)
        } finally {
            server.shutdown()
        }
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
    fun gemini4_omitsTemperatureFromGenerationConfig() {
        val opts = CallOptions(temperature = 0.7, topP = 0.95, maxOutputTokens = 16_384, thinkingLevel = "high")

        for (model in listOf("gemini-4-neon", "gemini-4-carbon", "gemini-4-hydrogen", "models/gemini-4-carbon")) {
            val body = GeminiClient("k", model).requestBodyForTest("SYS", listOf(ChatMessage.User("merhaba")), options = opts)
            val gen = body.getJSONObject("generationConfig")
            assertFalse("temperature must be omitted for $model", gen.has("temperature"))
            assertEquals(0.95, gen.getDouble("topP"), 1e-9)
        }

        for (legacy in listOf("gemini-3.8-flash", "gemini-2.5-pro")) {
            val body = GeminiClient("k", legacy).requestBodyForTest("SYS", listOf(ChatMessage.User("merhaba")), options = opts)
            val gen = body.getJSONObject("generationConfig")
            assertTrue("temperature must remain present for $legacy", gen.has("temperature"))
            assertEquals(0.7, gen.getDouble("temperature"), 1e-9)
        }
    }

    @Test
    fun gemini4Carbon_clampsXhighThinkingLevelToHigh() {
        val carbon = GeminiClient("k", "gemini-4-carbon")
        assertEquals("high", carbon.thinkingConfig("xhigh")?.getString("thinkingLevel"))
        assertEquals("high", carbon.thinkingConfig("XHIGH")?.getString("thinkingLevel"))

        val body = carbon.requestBodyForTest(
            "SYS",
            listOf(ChatMessage.User("plan")),
            options = CallOptions(thinkingLevel = "xhigh"),
        )
        assertEquals(
            "high",
            body.getJSONObject("generationConfig").getJSONObject("thinkingConfig").getString("thinkingLevel"),
        )

        val neon = GeminiClient("k", "gemini-4-neon")
        assertEquals("xhigh", neon.thinkingConfig("xhigh")?.getString("thinkingLevel"))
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
