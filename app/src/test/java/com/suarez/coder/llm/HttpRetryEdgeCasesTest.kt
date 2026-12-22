package com.suarez.coder.llm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class HttpRetryEdgeCasesTest {

    @Test
    fun isTransientNetworkFailure_inspectsCauseChainUpToMaxDepth8() {
        val wrappedUnknownHost = IOException("outer", RuntimeException("mid", UnknownHostException("dns.local")))
        assertTrue(Http.isTransientNetworkFailure(wrappedUnknownHost))

        val wrappedTimeout = IOException("outer", IllegalStateException("mid", SocketTimeoutException("read timed out")))
        assertTrue(Http.isTransientNetworkFailure(wrappedTimeout))

        // Depth 7 (total 8 nodes including root IOException -> indices 0..7): still detected
        var withinLimit: Throwable = UnknownHostException("depth-7")
        repeat(6) { idx -> withinLimit = RuntimeException("wrap-$idx", withinLimit) }
        val rootDepth7 = IOException("root-7", withinLimit)
        assertTrue(Http.isTransientNetworkFailure(rootDepth7))

        // Depth 8 (9th node): beyond loop guard (depth++ < 8), returns false safely
        var beyondLimit: Throwable = SocketTimeoutException("depth-8")
        repeat(7) { idx -> beyondLimit = RuntimeException("wrap-$idx", beyondLimit) }
        val rootDepth8 = IOException("root-8", beyondLimit)
        assertFalse(Http.isTransientNetworkFailure(rootDepth8))

        // Non-transient nested chain returns false without infinite loop
        val nonTransient = IOException("outer", IllegalArgumentException("bad frame"))
        assertFalse(Http.isTransientNetworkFailure(nonTransient))
    }

    @Test
    fun computeJitterMs_respectsZeroNegativeBoundsAndSampleClamping() {
        assertEquals(0L, Http.computeJitterMs(baseMs = 0L, sample = 0.9))
        assertEquals(0L, Http.computeJitterMs(baseMs = -500L, sample = 0.9))
        assertEquals(0L, Http.computeJitterMs(baseMs = 1_000L, maxJitterMs = 0L, sample = 0.9))
        assertEquals(0L, Http.computeJitterMs(baseMs = 1_000L, maxJitterMs = -10L, sample = 0.9))

        // Negative sample clamps to 0.0 -> 0ms
        assertEquals(0L, Http.computeJitterMs(baseMs = 500L, sample = -1.5))
        // Sample > 1.0 clamps to 1.0 -> cap = min(200, 500/4 = 125) = 125ms
        assertEquals(125L, Http.computeJitterMs(baseMs = 500L, sample = 5.0))
        // Large base capped by MAX_JITTER_MS (200ms)
        assertEquals(Http.MAX_JITTER_MS, Http.computeJitterMs(baseMs = 3_000L, sample = 1.0))
        // Tiny positive base (2ms -> 2/4 = 0 -> coerceAtLeast(1)) caps at 1ms
        assertEquals(1L, Http.computeJitterMs(baseMs = 2L, sample = 1.0))
    }

    @Test
    fun executeWithRetry_retriesWrappedUnknownHostExceptionAndRecoversOnSecondAttempt() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("dns-recovered"))
        server.start()
        try {
            val attempts = AtomicInteger(0)
            val delays = ArrayList<Long>()
            val client = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    if (attempts.incrementAndGet() == 1) {
                        throw IOException("wrapper", UnknownHostException("transient-dns.invalid"))
                    }
                    chain.proceed(chain.request())
                })
                .build()

            val res = Http.executeWithRetry(
                request = Request.Builder().url(server.url("/health")).build(),
                client = client,
                backoffsMs = Http.RETRY_BACKOFF_MS,
                jitterMs = { 25L },
                sleep = { delays += it },
            )

            assertEquals(200, res.code)
            assertEquals("dns-recovered", res.body)
            assertEquals(2, attempts.get())
            assertEquals(listOf(525L), delays)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun executeWithRetry_exhaustsRetriesOnRepeatedSocketTimeoutException() = runBlocking {
        val attempts = AtomicInteger(0)
        val delays = ArrayList<Long>()
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor {
                val n = attempts.incrementAndGet()
                throw SocketTimeoutException("read timeout #$n")
            })
            .build()

        val req = Request.Builder().url("http://127.0.0.1:1/slow").build()
        try {
            Http.executeWithRetry(
                request = req,
                client = client,
                backoffsMs = Http.RETRY_BACKOFF_MS,
                jitterMs = { 0L },
                sleep = { delays += it },
            )
            fail("Expected SocketTimeoutException after exhausting all retries")
        } catch (e: SocketTimeoutException) {
            assertEquals("read timeout #4", e.message)
        }

        assertEquals(4, attempts.get())
        assertEquals(listOf(500L, 1_500L, 3_000L), delays)
    }

    @Test
    fun executeWithRetry_recoversFromRealMockWebServerReadSocketTimeout() = runBlocking {
        val server = MockWebServer()
        // First response stalls past readTimeout (triggers genuine SocketTimeoutException); second succeeds
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("too-late")
                .setHeadersDelay(600, TimeUnit.MILLISECONDS),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("fast-ok"))
        server.start()
        try {
            val delays = ArrayList<Long>()
            val client = OkHttpClient.Builder()
                .readTimeout(120, TimeUnit.MILLISECONDS)
                .build()

            val res = Http.executeWithRetry(
                request = Request.Builder().url(server.url("/timeout-recovery")).build(),
                client = client,
                backoffsMs = listOf(100L, 200L),
                jitterMs = { 0L },
                sleep = { delays += it },
            )

            assertEquals(200, res.code)
            assertEquals("fast-ok", res.body)
            assertEquals(listOf(100L), delays)
            assertEquals(2, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun executeWithRetry_emptyBackoffListPerformsSingleAttemptWithoutSleeping() = runBlocking {
        val dnsCalls = AtomicInteger(0)
        val sleepCalls = AtomicInteger(0)
        val client = OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    dnsCalls.incrementAndGet()
                    throw UnknownHostException("no-retry-$hostname")
                }
            })
            .build()

        val req = Request.Builder().url("http://offline.example.invalid/ping").build()
        try {
            Http.executeWithRetry(
                request = req,
                client = client,
                backoffsMs = emptyList(),
                jitterMs = { 50L },
                sleep = { sleepCalls.incrementAndGet() },
            )
            fail("Expected immediate UnknownHostException when backoffsMs is empty")
        } catch (e: UnknownHostException) {
            assertTrue(e.message.orEmpty().contains("offline.example.invalid"))
        }

        assertEquals(1, dnsCalls.get())
        assertEquals(0, sleepCalls.get())
    }

    @Test
    fun executeWithRetry_clampsNegativeBackoffAndNegativeJitterToZero() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
        server.start()
        try {
            val attempts = AtomicInteger(0)
            val delays = ArrayList<Long>()
            val client = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    when (attempts.incrementAndGet()) {
                        1 -> throw UnknownHostException("drop-1")
                        2 -> throw SocketTimeoutException("drop-2")
                        else -> chain.proceed(chain.request())
                    }
                })
                .build()

            val res = Http.executeWithRetry(
                request = Request.Builder().url(server.url("/clamp")).build(),
                client = client,
                backoffsMs = listOf(-250L, 400L),
                jitterMs = { -99L },
                sleep = { delays += it },
            )

            assertEquals(200, res.code)
            assertEquals(3, attempts.get())
            assertEquals(listOf(0L, 400L), delays)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun executeWithRetry_doesNotRetryHttpErrorStatusCodes() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(503).setBody("service unavailable"))
        server.start()
        try {
            val delays = ArrayList<Long>()
            val res = Http.executeWithRetry(
                request = Request.Builder().url(server.url("/status")).build(),
                client = OkHttpClient(),
                backoffsMs = Http.RETRY_BACKOFF_MS,
                jitterMs = { 0L },
                sleep = { delays += it },
            )

            assertEquals(503, res.code)
            assertEquals("service unavailable", res.body)
            assertEquals(1, server.requestCount)
            assertTrue(delays.isEmpty())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun executeWithRetry_preCancelledCoroutineAbortsBeforeFirstAttempt() = runBlocking {
        val attempts = AtomicInteger(0)
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor {
                attempts.incrementAndGet()
                throw UnknownHostException("should never run")
            })
            .build()

        val cancelledBeforeCall = AtomicBoolean(false)
        val gate = CompletableDeferred<Unit>()
        val job = launch {
            gate.await()
            try {
                Http.executeWithRetry(
                    request = Request.Builder().url("http://127.0.0.1:1/never").build(),
                    client = client,
                    backoffsMs = Http.RETRY_BACKOFF_MS,
                )
            } catch (ce: CancellationException) {
                cancelledBeforeCall.set(true)
                throw ce
            }
        }
        job.cancel()
        gate.complete(Unit)
        job.join()

        assertTrue(job.isCancelled)
        assertEquals(0, attempts.get())
    }

    @Test
    fun executeWithRetry_cancelsInFlightCallAndDoesNotRetryOnCancellation() = runBlocking {
        val server = MockWebServer()
        // Never answers, and lets go as soon as the client hangs up. A delayed answer could outlast the 5 s that shutdown() waits.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.start()
        try {
            val attempts = AtomicInteger(0)
            val inFlightEntered = CompletableDeferred<Unit>()
            val sleepCalled = AtomicBoolean(false)
            val caughtCancel = AtomicBoolean(false)

            val client = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    attempts.incrementAndGet()
                    inFlightEntered.complete(Unit)
                    chain.proceed(chain.request())
                })
                .build()

            val job = launch(Dispatchers.Default) {
                try {
                    Http.executeWithRetry(
                        request = Request.Builder().url(server.url("/in-flight")).build(),
                        client = client,
                        backoffsMs = Http.RETRY_BACKOFF_MS,
                        sleep = {
                            sleepCalled.set(true)
                            delay(it)
                        },
                    )
                } catch (ce: CancellationException) {
                    caughtCancel.set(true)
                    throw ce
                }
            }

            inFlightEntered.await()
            job.cancel()
            job.join()

            assertTrue("In-flight cancellation must throw CancellationException", caughtCancel.get())
            assertFalse("Must not enter retry sleep after cancellation", sleepCalled.get())
            assertEquals(1, attempts.get())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun executeWithRetry_propagatesTimeoutCancellationExceptionWithoutRetrying() = runBlocking {
        val attempts = AtomicInteger(0)
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor {
                attempts.incrementAndGet()
                throw SocketTimeoutException("transient")
            })
            .build()

        var caughtTimeoutCancel = false
        try {
            withTimeout(50L) {
                Http.executeWithRetry(
                    request = Request.Builder().url("http://127.0.0.1:1/timeout-cancel").build(),
                    client = client,
                    backoffsMs = listOf(1_000L, 2_000L),
                    jitterMs = { 0L },
                )
            }
            fail("Expected TimeoutCancellationException")
        } catch (_: TimeoutCancellationException) {
            caughtTimeoutCancel = true
        }

        assertTrue(caughtTimeoutCancel)
        assertEquals(1, attempts.get())
    }

    @Test
    fun executeWithRetry_handlesMixedUnknownHostTimeoutConnectAndSocketFailures() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("all-transient-survived"))
        server.start()
        try {
            val attempts = AtomicInteger(0)
            val delays = ArrayList<Long>()
            val client = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    when (attempts.incrementAndGet()) {
                        1 -> throw UnknownHostException("5G DNS blip")
                        2 -> throw SocketTimeoutException("5G read timeout")
                        3 -> throw ConnectException("handoff refused")
                        4 -> throw SocketException("connection reset")
                        else -> chain.proceed(chain.request())
                    }
                })
                .build()

            val res = Http.executeWithRetry(
                request = Request.Builder().url(server.url("/mixed")).build(),
                client = client,
                backoffsMs = listOf(100L, 200L, 300L, 400L),
                jitterMs = { 0L },
                sleep = { delays += it },
            )

            assertEquals(200, res.code)
            assertEquals("all-transient-survived", res.body)
            assertEquals(5, attempts.get())
            assertEquals(listOf(100L, 200L, 300L, 400L), delays)
        } finally {
            server.shutdown()
        }
    }
}
