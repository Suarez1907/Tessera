package com.suarez.coder.llm

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Saf JVM Http retry sözleşmesi: geçici soket hatasında backoff + temiz yeniden deneme. */
class HttpRetryCoreTest {

    @Test
    fun retriesTransientSocketTimeoutThenSucceeds() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.enqueue(MockResponse().setResponseCode(200).setBody("{\"ok\":true}"))
            val client = Http.client.newBuilder()
                .readTimeout(300, TimeUnit.MILLISECONDS)
                .build()
            val res = Http.executeWithRetry(
                Request.Builder().url(server.url("/x")).build(),
                client,
                backoffsMs = listOf(1L),
                sleep = {},
            )
            assertEquals(200, res.code)
            assertEquals("{\"ok\":true}", res.body)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun jitterBoundsAndStreamClientContract() {
        assertEquals(0L, Http.computeJitterMs(0L))
        assertEquals(0L, Http.computeJitterMs(-500L, sample = 0.9))
        assertEquals(125L, Http.computeJitterMs(500L, sample = 5.0))
        assertEquals(Http.MAX_JITTER_MS, Http.computeJitterMs(3_000L, sample = 1.0))
        val fresh = Http.streamClient(idleTimeoutMs = 5_000L, freshSocket = true)
        assertEquals(5_000, fresh.readTimeoutMillis)
        assertEquals(20_000, Http.client.pingIntervalMillis)
        assertEquals(listOf(500L, 1_500L, 3_000L), Http.RETRY_BACKOFF_MS)
    }

    @Test
    fun realOrgJsonIsOnTheJvmTestClasspath() {
        val o = org.json.JSONObject().put("k", "v")
        assertEquals("v", org.json.JSONObject(o.toString()).getString("k"))
    }
}
