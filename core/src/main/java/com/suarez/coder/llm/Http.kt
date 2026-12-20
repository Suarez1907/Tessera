package com.suarez.coder.llm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.random.Random

object Http {
    val client: OkHttpClient =
        OkHttpClient
            .Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            // A non-streaming Gemini hop may take up to 10 minutes (long decode).
            .readTimeout(11, TimeUnit.MINUTES)
            .writeTimeout(120, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

    val JSON = "application/json; charset=utf-8".toMediaType()

    /**
     * Akış / kısa araç çağrıları için 60 sn chunk idle kesicili HTTP istemcisi.
     * [freshSocket] true olduğunda yeni bağlantı havuzu ile temiz TCP/TLS soketi zorlar.
     */
    fun streamClient(
        idleTimeoutMs: Long = 60_000L,
        freshSocket: Boolean = false,
        base: OkHttpClient = client,
    ): OkHttpClient {
        val readMs = idleTimeoutMs.coerceAtLeast(1_000L)
        val b =
            base
                .newBuilder()
                .readTimeout(readMs, TimeUnit.MILLISECONDS)
                .writeTimeout(minOf(readMs, 120_000L), TimeUnit.MILLISECONDS)
                .callTimeout(0, TimeUnit.MILLISECONDS)
        if (freshSocket) {
            b.connectionPool(ConnectionPool(0, 1, TimeUnit.NANOSECONDS))
        }
        return b.build()
    }

    data class Result(
        val code: Int,
        val body: String,
        val contentType: String?,
        val retryAfter: String? = null,
        val location: String? = null,
        val etag: String? = null,
        val mcpSessionId: String? = null,
        /** Rate-limit headers (lower-cased keys); empty for non-LLM calls. Free Tier Mode only reads these. */
        val rateLimitHeaders: Map<String, String> = emptyMap(),
    )

    /** Free Tier Mode rate-limit headers captured on every response (case-insensitive via OkHttp). */
    val RATE_LIMIT_HEADERS =
        listOf(
            "x-ratelimit-remaining-requests",
            "x-ratelimit-limit-requests",
            "x-ratelimit-remaining-tokens",
            "x-ratelimit-limit-tokens",
            "x-ratelimit-reset-requests",
            "x-ratelimit-reset-tokens",
            "retry-after",
        )

    /** 5G DNS / soket dalgalanmalarında artan bekleme süreleri (maks. 3 yeniden deneme: 500ms, 1500ms, 3000ms + jitter). */
    val RETRY_BACKOFF_MS: List<Long> = listOf(500L, 1_500L, 3_000L)
    const val MAX_JITTER_MS: Long = 200L

    /** Computes bounded positive jitter for a retry backoff delay. */
    fun computeJitterMs(
        baseMs: Long,
        maxJitterMs: Long = MAX_JITTER_MS,
        sample: Double = Random.nextDouble(),
    ): Long {
        if (baseMs <= 0L || maxJitterMs <= 0L) return 0L
        val cap = minOf(maxJitterMs, (baseMs / 4L).coerceAtLeast(1L))
        return (sample.coerceIn(0.0, 1.0) * cap).toLong()
    }

    /** Returns true if [e] or its cause chain represents a transient 5G DNS or socket failure. */
    fun isTransientNetworkFailure(e: IOException): Boolean {
        var cur: Throwable? = e
        var depth = 0
        while (cur != null && depth++ < 8) {
            if (cur is UnknownHostException ||
                cur is SocketTimeoutException ||
                cur is ConnectException ||
                cur is SocketException
            ) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    fun isIdempotent(method: String): Boolean = method.uppercase() in setOf("GET", "HEAD", "PUT", "DELETE", "OPTIONS")

    /** True when the failure happened before any byte of the request was sent (name lookup or TCP connect). */
    fun failedBeforeSending(e: IOException): Boolean {
        var cur: Throwable? = e
        var depth = 0
        while (cur != null && depth++ < 8) {
            if (cur is UnknownHostException || cur is ConnectException) return true
            cur = cur.cause
        }
        return false
    }

    /**
     * Executes a request; retries up to 3 times (500ms -> 1500ms -> 3000ms + jitter) on transient
     * UnknownHostException, SocketTimeoutException, ConnectException, or SocketException;
     * never swallows coroutine cancellation.
     */
    suspend fun execute(
        request: Request,
        client: OkHttpClient = this.client,
    ): Result = executeWithRetry(request, client)

    suspend fun executeWithRetry(
        request: Request,
        client: OkHttpClient = this.client,
        backoffsMs: List<Long> = RETRY_BACKOFF_MS,
        jitterMs: (Long) -> Long = { base -> computeJitterMs(base) },
        sleep: suspend (Long) -> Unit = { delay(it) },
    ): Result {
        var lastErr: IOException? = null
        val maxAttempts = backoffsMs.size + 1
        for (attempt in 0 until maxAttempts) {
            coroutineContext.ensureActive()
            try {
                return executeOnce(request, client)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: IOException) {
                coroutineContext.ensureActive()
                if (!isTransientNetworkFailure(e)) throw e
                // POST/PATCH are not idempotent (commit, PR, paid LLM call): they are retried only when the request
                // never left the phone (DNS or connect failure). A timeout after sending could repeat the action.
                if (!isIdempotent(request.method) && !failedBeforeSending(e)) throw e
                lastErr = e
                if (attempt < backoffsMs.size) {
                    val baseMs = backoffsMs[attempt].coerceAtLeast(0L)
                    val waitMs = baseMs + jitterMs(baseMs).coerceAtLeast(0L)
                    sleep(waitMs)
                } else {
                    throw e
                }
            }
        }
        throw lastErr ?: IOException("HTTP error")
    }

    /** Largest response body [executeOnce] reads into memory. */
    const val MAX_BODY_BYTES: Long = 32L * 1024 * 1024

    /** Reads the whole body as UTF-8, failing with an IOException once it passes [MAX_BODY_BYTES]. */
    internal fun readCapped(response: Response): String {
        val source = response.body?.source() ?: return ""
        if (source.request(MAX_BODY_BYTES + 1)) {
            throw IOException("Response body exceeds the ${MAX_BODY_BYTES / (1024 * 1024)} MB limit")
        }
        return source.readUtf8()
    }

    private suspend fun executeOnce(
        request: Request,
        client: OkHttpClient,
    ): Result =
        withContext(Dispatchers.IO) {
            suspendCancellableCoroutine { cont ->
                val call = client.newCall(request)
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(
                    object : Callback {
                        override fun onFailure(
                            call: Call,
                            e: IOException,
                        ) {
                            if (cont.isActive) cont.resumeWithException(e)
                        }

                        override fun onResponse(
                            call: Call,
                            response: Response,
                        ) {
                            response.use {
                                val body =
                                    try {
                                        readCapped(it)
                                    } catch (e: IOException) {
                                        if (cont.isActive) cont.resumeWithException(e)
                                        return
                                    }
                                if (cont.isActive) {
                                    cont.resume(
                                        Result(
                                            it.code,
                                            body,
                                            it.header("Content-Type"),
                                            it.header("Retry-After"),
                                            it.header("Location"),
                                            it.header("ETag"),
                                            it.header("Mcp-Session-Id"),
                                            rateLimitHeaders =
                                                RATE_LIMIT_HEADERS
                                                    .mapNotNull { name ->
                                                        it.header(name)?.let { name.lowercase() to it }
                                                    }.toMap(),
                                        ),
                                    )
                                }
                            }
                        }
                    },
                )
            }
        }
}
