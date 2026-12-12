package com.suarez.coder.vps

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class LlmConcurrencyLimiterTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `ayni modele sinirdan fazla eszamanli cagri yapilamaz`() =
        runBlocking {
            val limiter = LlmConcurrencyLimiter(maxPerModel = 2)
            val inFlight = AtomicInteger(0)
            val maxSeen = AtomicInteger(0)

            val jobs =
                (1..6).map {
                    scope.async {
                        limiter.withPermit("https://api.example.com", "model-a") {
                            val now = inFlight.incrementAndGet()
                            maxSeen.updateAndGet { m -> maxOf(m, now) }
                            delay(60)
                            inFlight.decrementAndGet()
                        }
                    }
                }
            jobs.awaitAll()
            assertTrue("maxSeen=${maxSeen.get()} 2'yi asmali", maxSeen.get() <= 2)
            assertEquals(2, maxSeen.get())
        }

    @Test
    fun `farkli modeller birbirini beklemez`() =
        runBlocking {
            val limiter = LlmConcurrencyLimiter(maxPerModel = 1)
            val gate = java.util.concurrent.CountDownLatch(1)
            val aStarted = AtomicInteger(0)

            val jobA =
                scope.async {
                    limiter.withPermit("https://api.example.com", "model-a") {
                        aStarted.incrementAndGet()
                        gate.await()
                    }
                }
            // jobA'nin permit'i aldigini bekle (runBlocking tek thread'i bloke etmez; async Default'ta kosar)
            val tWait = System.currentTimeMillis()
            while (aStarted.get() == 0 && System.currentTimeMillis() - tWait < 5_000) delay(10)
            assertEquals(1, aStarted.get())

            // model-a permit'i tutarken model-b hemen ilerleyebilmeli
            val t0 = System.currentTimeMillis()
            limiter.withPermit("https://api.example.com", "model-b") { }
            val elapsed = System.currentTimeMillis() - t0
            assertTrue("farkli model bekledi: ${elapsed}ms", elapsed < 2_000)

            // Ayni (baseUrl, model) ikinci cagri beklemeli: gate acilinca ilerler
            val jobA2 =
                scope.async {
                    limiter.withPermit("https://api.example.com", "model-a") { }
                }
            delay(150)
            assertTrue(!jobA2.isCompleted)
            gate.countDown()
            jobA.await()
            jobA2.await()
        }

    @Test
    fun `farkli baseUrl ayni model birbirini beklemez`() =
        runBlocking {
            val limiter = LlmConcurrencyLimiter(maxPerModel = 1)
            val gate = java.util.concurrent.CountDownLatch(1)
            val started = AtomicInteger(0)
            val job =
                scope.async {
                    limiter.withPermit("https://a.example.com", "model-x") {
                        started.incrementAndGet()
                        gate.await()
                    }
                }
            val tWait = System.currentTimeMillis()
            while (started.get() == 0 && System.currentTimeMillis() - tWait < 5_000) delay(10)
            assertEquals(1, started.get())
            val t0 = System.currentTimeMillis()
            limiter.withPermit("https://b.example.com", "model-x") { }
            assertTrue(System.currentTimeMillis() - t0 < 2_000)
            gate.countDown()
            job.await()
        }

    @Test
    fun `varsayilan sinir dort ve gecersiz deger varsayilana doner`() {
        assertEquals(4, LlmConcurrencyLimiter.DEFAULT_MAX_CONCURRENT_PER_MODEL)
        assertEquals(4, LlmConcurrencyLimiter.resolveMaxConcurrentPerModel { null })
        assertEquals(4, LlmConcurrencyLimiter.resolveMaxConcurrentPerModel { "0" })
        assertEquals(4, LlmConcurrencyLimiter.resolveMaxConcurrentPerModel { "-1" })
        assertEquals(4, LlmConcurrencyLimiter.resolveMaxConcurrentPerModel { "xyz" })
        assertEquals(7, LlmConcurrencyLimiter.resolveMaxConcurrentPerModel { "7" })
    }
}
