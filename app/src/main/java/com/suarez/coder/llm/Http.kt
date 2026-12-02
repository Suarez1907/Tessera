package com.suarez.coder.llm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

object Http {
    val client: OkHttpClient = OkHttpClient.Builder()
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
        val b = base.newBuilder()
            .readTimeout(readMs, TimeUnit.MILLISECONDS)
            .writeTimeout(minOf(readMs, 120_000L), TimeUnit.MILLISECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
        if (freshSocket) {
            b.connectionPool(ConnectionPool(0, 1, TimeUnit.NANOSECONDS))
        }
        return b.build()
    }

    data class Result(val code: Int, val body: String, val contentType: String?, val retryAfter: String? = null, val location: String? = null,
                      val etag: String? = null, val mcpSessionId: String? = null)

    /** 5G DNS / soket dalgalanmalarında artan bekleme süreleri (maks. 2 yeniden deneme: 2 sn, 4 sn). */
    val RETRY_BACKOFF_MS: List<Long> = listOf(2_000L, 4_000L)

    internal fun isTransientNetworkFailure(e: IOException): Boolean =
        e is SocketException || e is UnknownHostException || e is SocketTimeoutException

    /**
     * Executes a request; retries up to 2 times (2s, 4s backoff) on transient SocketException,
     * UnknownHostException (5G DNS drop) or SocketTimeoutException; cancelling cancels the call.
     */
    suspend fun execute(request: Request, client: OkHttpClient = this.client): Result =
        executeWithRetry(request, client)

    internal suspend fun executeWithRetry(
        request: Request,
        client: OkHttpClient = this.client,
        backoffsMs: List<Long> = RETRY_BACKOFF_MS,
        sleep: suspend (Long) -> Unit = { delay(it) },
    ): Result {
        var lastErr: IOException? = null
        val maxAttempts = backoffsMs.size + 1
        for (attempt in 0 until maxAttempts) {
            try {
                return executeOnce(request, client)
            } catch (e: IOException) {
                if (!isTransientNetworkFailure(e)) throw e
                lastErr = e
                if (attempt < backoffsMs.size) {
                    sleep(backoffsMs[attempt])
                } else {
                    throw e
                }
            }
        }
        throw lastErr ?: IOException("HTTP error")
    }

    private suspend fun executeOnce(request: Request, client: OkHttpClient): Result =
        withContext(Dispatchers.IO) {
            suspendCancellableCoroutine { cont ->
                val call = client.newCall(request)
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        response.use {
                            val body = try { it.body?.string() ?: "" } catch (e: IOException) {
                                if (cont.isActive) cont.resumeWithException(e)
                                return
                            }
                            if (cont.isActive) cont.resume(
                                Result(
                                    it.code,
                                    body,
                                    it.header("Content-Type"),
                                    it.header("Retry-After"),
                                    it.header("Location"),
                                    it.header("ETag"),
                                    it.header("Mcp-Session-Id"),
                                ),
                            )
                        }
                    }
                })
            }
        }
}
