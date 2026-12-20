package com.suarez.coder.ui

import android.os.Looper
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.vps.VpsJobStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VpsJobsControllerReconnectTest {
    @Test
    fun reconnectRefreshesJobAndTerminalDetail() {
        MockWebServer().use { server ->
            val streams = AtomicInteger()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val status = if (streams.get() >= 2) "completed" else "running"
                    return when (request.path) {
                        "/v2/jobs?limit=0" ->
                            MockResponse().setBody("""{"jobs":[{"jobId":"job","status":"$status"}]}""")
                        "/v2/jobs/job" ->
                            MockResponse().setBody("""{"jobId":"job","status":"$status"}""")
                        "/v2/jobs/job/events" -> {
                            if (streams.incrementAndGet() == 1) {
                                MockResponse().setBody("id: 1\nevent: progress\ndata: {\"status\":\"running\"}\n\n")
                            } else {
                                MockResponse().setBody("id: 2\nevent: completed\ndata: {\"status\":\"completed\"}\n\n")
                            }
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            try {
                val client = PersistentVpsRunnerClient(server.url("/").toString(), http = OkHttpClient(), reconnectBackoffMs = 10)
                val controller = VpsJobsController(scope, { client })
                controller.refresh()
                pumpUntil { controller.jobs.isNotEmpty() }
                controller.openJob("job")
                pumpUntil { controller.detail?.status == VpsJobStatus.COMPLETED && controller.attachedLive.startsWith("İş sonlandı") }
                assertTrue(streams.get() >= 2)
                assertEquals("completed", controller.attachedStatus)
                assertEquals(VpsJobStatus.COMPLETED, controller.detail?.status)
            } finally {
                scope.cancel()
            }
        }
    }

    private fun pumpUntil(done: () -> Boolean) {
        repeat(500) {
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            if (done()) return
            Thread.sleep(10)
        }
        assertTrue("Timed out waiting for controller state", done())
    }
}
