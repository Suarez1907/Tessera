package com.suarez.coder.execution

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory

/**
 * `NetworkOnMainThreadException` regresyon kilidi: `PersistentVpsRunnerClient` soket I/O'sunu
 * asla çağıran/Main thread'de çalıştırmamalıdır.
 *
 * - `control()` (pause/resume/cancel): HTTP çağrısının yakalandığı thread, çağıran thread'den farklı olmalı.
 * - SSE reconnect: `connectionPool.evictAll()` senkron soket kapatır; `Dispatchers.IO` worker'ında
 *   koştuğu, bayat soketin ilk `close()` anındaki thread adıyla kanıtlanır.
 *
 * JVM'de BlockGuard yoktur; isimli çağıran thread + thread-kimliği doğrulaması kullanılır.
 * kotlinx.coroutines debug modu thread adlarına " @coroutine#N" soneki ekler; karşılaştırmalar
 * bu sonek soyularak yapılır. Sabit sleep/latch yok; takılmalar [withTimeout] ile görünür olur.
 */
class PersistentVpsRunnerClientDispatcherTest {
    private lateinit var server: MockWebServer

    private val callerExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, CALLER_THREAD) }
    private val callerDispatcher = callerExecutor.asCoroutineDispatcher()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
        callerDispatcher.close()
    }

    @Test
    fun control_pauseResumeCancel_dispatchHttpOffCallerThread() {
        val httpThreads = ConcurrentLinkedQueue<String>()
        val okHttp =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    httpThreads.add(baseThreadName(Thread.currentThread().name))
                    chain.proceed(chain.request())
                }.build()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"status":"paused"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"status":"running"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"status":"cancelled"}"""))
        val client =
            PersistentVpsRunnerClient(
                baseUrl = server.url("/").toString().trimEnd('/'),
                token = "tok-dispatch",
                http = okHttp,
            )

        val callerThread = AtomicReference<String>()
        val results =
            runBlocking(callerDispatcher) {
                callerThread.set(baseThreadName(Thread.currentThread().name))
                withTimeout(15_000L) {
                    listOf(
                        client.pause("job-dispatch"),
                        client.resume("job-dispatch"),
                        client.cancel("job-dispatch"),
                    )
                }
            }

        assertEquals(CALLER_THREAD, callerThread.get())
        assertTrue(results.all { it.ok })
        assertEquals(listOf("paused", "running", "cancelled"), results.map { it.status })
        assertEquals(3, httpThreads.size)
        httpThreads.forEach { thread ->
            assertNotEquals("control() HTTP'si çağıran thread'de koştu", CALLER_THREAD, thread)
            assertNotEquals("control() HTTP'si Main thread'de koştu", "main", thread)
        }
    }

    @Test
    fun sseReconnect_evictAll_runsOnIoNotCallerThread() {
        val firstCloseThread = AtomicReference<String>()
        val okHttp =
            OkHttpClient
                .Builder()
                .socketFactory(RecordingSocketFactory(firstCloseThread))
                .build()
        // Deneme 1: HTTP 200 + boş gövde (Content-Length: 0) -> erken EOF; soket havuza idle döner.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(""),
        )
        // Deneme 2: terminal event ile akış temiz biter.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody("id: evt-9\nevent: completed\ndata: {\"message\":\"bitti\",\"terminal\":true}\n\n"),
        )
        val client =
            PersistentVpsRunnerClient(
                baseUrl = server.url("/").toString().trimEnd('/'),
                token = "tok-evict",
                http = okHttp,
                maxReconnectAttempts = 3,
                reconnectBackoffMs = 5L,
            )

        var reconnects = 0
        val terminal =
            runBlocking(callerDispatcher) {
                withTimeout(15_000L) {
                    client.streamEvents(
                        jobId = "job-evict",
                        onEvent = { },
                        onReconnect = { _, _, _ -> reconnects++ },
                    )
                }
            }

        assertNotNull(terminal)
        assertEquals("evt-9", terminal!!.id)
        assertEquals(1, reconnects)
        // evictAll(), deneme 1'in idle soketini kapatır: ilk socket.close() Dispatchers.IO
        // worker'ında koşmalı; çağıran/Main thread'de ASLA.
        assertNotNull("Hiç soket kapanmadı (evictAll kanıtı yok)", firstCloseThread.get())
        val closeThread = baseThreadName(firstCloseThread.get())
        assertNotEquals("evictAll() çağıran thread'de koştu", CALLER_THREAD, closeThread)
        assertNotEquals("evictAll() Main thread'de koştu", "main", closeThread)
        assertTrue(
            "evictAll() Dispatchers.IO worker'ında koşmalı, görülen: $closeThread",
            closeThread.startsWith("DefaultDispatcher-worker"),
        )
    }

    private companion object {
        const val CALLER_THREAD = "vps-caller-main-like"

        /** kotlinx.coroutines debug thread adı: "name @coroutine#N" -> "name". */
        fun baseThreadName(name: String): String = name.substringBefore(" @coroutine#")
    }

    /** İlk `close()` anındaki thread adını kaydeden delegating soket; tüm I/O gerçek sokete gider. */
    private class RecordingSocket(
        private val delegate: Socket,
        private val firstCloseThread: AtomicReference<String>,
    ) : Socket() {
        override fun close() {
            firstCloseThread.compareAndSet(null, Thread.currentThread().name)
            delegate.close()
        }

        override fun connect(
            endpoint: SocketAddress,
            timeout: Int,
        ) = delegate.connect(endpoint, timeout)

        override fun bind(bindpoint: SocketAddress?) = delegate.bind(bindpoint)

        override fun getInputStream(): InputStream = delegate.getInputStream()

        override fun getOutputStream(): OutputStream = delegate.getOutputStream()

        override fun getInetAddress(): InetAddress? = delegate.inetAddress

        override fun getPort(): Int = delegate.port

        override fun getLocalAddress(): InetAddress? = delegate.localAddress

        override fun getLocalPort(): Int = delegate.localPort

        override fun getRemoteSocketAddress(): SocketAddress? = delegate.remoteSocketAddress

        override fun getLocalSocketAddress(): SocketAddress? = delegate.localSocketAddress

        override fun getChannel(): SocketChannel? = delegate.channel

        override fun setSoTimeout(timeout: Int) {
            delegate.soTimeout = timeout
        }

        override fun getSoTimeout(): Int = delegate.soTimeout

        override fun setTcpNoDelay(on: Boolean) {
            delegate.tcpNoDelay = on
        }

        override fun getTcpNoDelay(): Boolean = delegate.tcpNoDelay

        override fun setKeepAlive(on: Boolean) {
            delegate.keepAlive = on
        }

        override fun getKeepAlive(): Boolean = delegate.keepAlive

        override fun setSoLinger(
            on: Boolean,
            linger: Int,
        ) = delegate.setSoLinger(on, linger)

        override fun getSoLinger(): Int = delegate.soLinger

        override fun setReuseAddress(on: Boolean) {
            delegate.reuseAddress = on
        }

        override fun getReuseAddress(): Boolean = delegate.reuseAddress

        override fun setReceiveBufferSize(size: Int) {
            delegate.receiveBufferSize = size
        }

        override fun getReceiveBufferSize(): Int = delegate.receiveBufferSize

        override fun setSendBufferSize(size: Int) {
            delegate.sendBufferSize = size
        }

        override fun getSendBufferSize(): Int = delegate.sendBufferSize

        override fun setTrafficClass(tc: Int) {
            delegate.trafficClass = tc
        }

        override fun getTrafficClass(): Int = delegate.trafficClass

        override fun setOOBInline(on: Boolean) {
            delegate.oobInline = on
        }

        override fun getOOBInline(): Boolean = delegate.oobInline

        override fun sendUrgentData(data: Int) = delegate.sendUrgentData(data)

        override fun setPerformancePreferences(
            connectionTime: Int,
            latency: Int,
            bandwidth: Int,
        ) = delegate.setPerformancePreferences(connectionTime, latency, bandwidth)

        override fun shutdownInput() = delegate.shutdownInput()

        override fun shutdownOutput() = delegate.shutdownOutput()

        override fun isClosed(): Boolean = delegate.isClosed

        override fun isConnected(): Boolean = delegate.isConnected

        override fun isBound(): Boolean = delegate.isBound

        override fun isInputShutdown(): Boolean = delegate.isInputShutdown

        override fun isOutputShutdown(): Boolean = delegate.isOutputShutdown
    }

    /** OkHttp'nin plain-HTTP yolunda kullandığı `createSocket()` dahil tüm varyantları sarar. */
    private class RecordingSocketFactory(
        private val firstCloseThread: AtomicReference<String>,
    ) : SocketFactory() {
        override fun createSocket(): Socket = RecordingSocket(Socket(), firstCloseThread)

        override fun createSocket(
            host: String,
            port: Int,
        ): Socket = RecordingSocket(Socket(host, port), firstCloseThread)

        override fun createSocket(
            host: String,
            port: Int,
            localHost: InetAddress,
            localPort: Int,
        ): Socket = RecordingSocket(Socket(host, port, localHost, localPort), firstCloseThread)

        override fun createSocket(
            host: InetAddress,
            port: Int,
        ): Socket = RecordingSocket(Socket(host, port), firstCloseThread)

        override fun createSocket(
            address: InetAddress,
            port: Int,
            localAddress: InetAddress,
            localPort: Int,
        ): Socket = RecordingSocket(Socket(address, port, localAddress, localPort), firstCloseThread)
    }
}
