package com.suarez.coder.vps

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class VpsJobEventStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private var server: VpsHttpServer? = null
    private val client =
        OkHttpClient
            .Builder()
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()

    @After
    fun tearDown() {
        server?.stop()
        server = null
    }

    @Test
    fun append_and_read_round_trip_preserves_order_and_payload() {
        val storeDir = tmp.newFolder("job-history")
        val eventStore = VpsJobEventStore.forStoreDir(storeDir)

        val d1 = JSONObject().put("type", "queued").put("ts", 1_000L).put("message", "İş kuyrukta").toString()
        val d2 = JSONObject().put("type", "step").put("ts", 1_500L).put("message", "Adım 1 · keşif").toString()
        val d3 =
            JSONObject()
                .put("type", "completed")
                .put("ts", 2_500L)
                .put("terminal", true)
                .put("message", "İş tamamlandı.")
                .toString()

        assertTrue(eventStore.append("job-rt-1", 1L, "queued", d1))
        assertTrue(eventStore.append("job-rt-1", 2L, "step", d2))
        assertTrue(eventStore.append("job-rt-1", 3L, "completed", d3))

        val expectedFile = File(File(storeDir, "events"), "job-rt-1.ndjson")
        assertTrue("NDJSON file should live under <storeDir>/events/", expectedFile.isFile)
        assertEquals(3, expectedFile.readLines().filter { it.isNotBlank() }.size)

        val records = eventStore.read("job-rt-1")
        assertEquals(3, records.size)
        assertEquals(1L, records[0].id)
        assertEquals("queued", records[0].type)
        assertEquals(1_000L, records[0].tsMs)
        assertFalse(records[0].terminal)
        assertEquals(d1, records[0].data)

        assertEquals(2L, records[1].id)
        assertEquals("step", records[1].type)
        assertEquals(1_500L, records[1].tsMs)
        assertFalse(records[1].terminal)

        assertEquals(3L, records[2].id)
        assertEquals("completed", records[2].type)
        assertEquals(2_500L, records[2].tsMs)
        assertTrue(records[2].terminal)
        assertEquals(d3, records[2].data)

        val stored = records[2].toStoredEvent()
        assertEquals(3L, stored.id)
        assertEquals("completed", stored.type)
        assertTrue(stored.terminal)
        assertEquals(d3, stored.data)
    }

    @Test
    fun read_filters_by_afterEventId_and_respects_limit() {
        val eventStore = VpsJobEventStore(tmp.newFolder("events"))
        for (i in 1L..6L) {
            val data = JSONObject().put("ts", 10_000L + i).put("message", "Adım $i").toString()
            assertTrue(eventStore.append("job-cursor", i, "step", data))
        }

        assertEquals(listOf(1L, 2L, 3L, 4L, 5L, 6L), eventStore.read("job-cursor", afterEventId = 0L, limit = 10).map { it.id })
        assertEquals(listOf(3L, 4L, 5L, 6L), eventStore.read("job-cursor", afterEventId = 2L, limit = 10).map { it.id })
        assertEquals(listOf(3L, 4L), eventStore.read("job-cursor", afterEventId = 2L, limit = 2).map { it.id })
        assertTrue(eventStore.read("job-cursor", afterEventId = 6L, limit = 10).isEmpty())
        assertTrue(eventStore.hasEvents("job-cursor"))
        assertTrue(eventStore.read("job-cursor", afterEventId = 0L, limit = 0).isEmpty())
        assertTrue(eventStore.read("job-missing", afterEventId = 0L, limit = 10).isEmpty())
        assertFalse(eventStore.hasEvents("job-missing"))
    }

    @Test
    fun corrupt_ndjson_lines_are_skipped_without_losing_valid_events() {
        val eventsDir = tmp.newFolder("events")
        val eventStore = VpsJobEventStore(eventsDir)
        assertTrue(eventStore.append("job-corrupt", 1L, "step", JSONObject().put("message", "bir").toString()))

        val file = eventStore.eventFile("job-corrupt")!!
        file.appendText("{{{ not valid json \u0000\n")
        file.appendText("\n")
        file.appendText("{\"id\":0,\"type\":\"\",\"data\":\"{}\"}\n")

        assertTrue(eventStore.append("job-corrupt", 2L, "completed", JSONObject().put("message", "iki").put("terminal", true).toString()))

        val records = eventStore.read("job-corrupt")
        assertEquals(listOf(1L, 2L), records.map { it.id })
        assertEquals("bir", JSONObject(records[0].data).getString("message"))
        assertEquals("iki", JSONObject(records[1].data).getString("message"))
    }

    @Test
    fun caps_enforce_maxEventsPerJob_and_maxBytesPerJob_across_reloads() {
        val eventsDir = tmp.newFolder("events-cap")
        val countCapped = VpsJobEventStore(eventsDir, maxEventsPerJob = 3, maxBytesPerJob = 1024 * 1024L)
        for (i in 1L..5L) {
            assertTrue(countCapped.append("job-count", i, "step", JSONObject().put("message", "evt-$i").toString()))
        }
        assertEquals(listOf(3L, 4L, 5L), countCapped.read("job-count").map { it.id })

        val reloaded = VpsJobEventStore(eventsDir, maxEventsPerJob = 3, maxBytesPerJob = 1024 * 1024L)
        assertTrue(reloaded.append("job-count", 6L, "step", JSONObject().put("message", "evt-6").toString()))
        assertEquals(listOf(4L, 5L, 6L), reloaded.read("job-count").map { it.id })

        val byteCapped = VpsJobEventStore(tmp.newFolder("events-bytes"), maxEventsPerJob = 100, maxBytesPerJob = 320L)
        val payload = JSONObject().put("message", "x".repeat(80)).toString()
        for (i in 1L..10L) {
            assertTrue(byteCapped.append("job-bytes", i, "step", payload))
        }
        assertEquals(10L, byteCapped.read("job-bytes").last().id)
        assertTrue(byteCapped.read("job-bytes").first().id > 1L)
        assertTrue("file size must stay within maxBytesPerJob", byteCapped.eventFile("job-bytes")!!.length() <= 320L)
    }

    @Test
    fun summary_and_terminal_events_survive_caps_and_restart() {
        val eventsDir = tmp.newFolder("events-protected")
        val store = VpsJobEventStore(eventsDir, maxEventsPerJob = 3, maxBytesPerJob = 1024 * 1024L)
        assertTrue(store.append("job", 1, "step", "{}"))
        assertTrue(store.append("job", 2, "benchmark_summary", "{}"))
        assertTrue(store.append("job", 3, "step", "{}"))
        assertTrue(store.append("job", 4, "job_summary", "{}"))
        assertTrue(store.append("job", 5, "completed", """{"terminal":true}"""))
        assertFalse(store.append("job", 6, "step", "{}"))

        val reloaded = VpsJobEventStore(eventsDir, maxEventsPerJob = 3, maxBytesPerJob = 1024 * 1024L)
        assertEquals(listOf(2L, 4L, 5L), reloaded.read("job").map { it.id })
        assertTrue(reloaded.read("job", afterEventId = 4).single().terminal)
    }

    @Test
    fun protected_events_can_exceed_tiny_caps_without_losing_existing_protected_events() {
        val eventsDir = tmp.newFolder("events-tiny")
        val store = VpsJobEventStore(eventsDir, maxEventsPerJob = 1, maxBytesPerJob = 100)
        assertTrue(store.append("job", 1, "step", "{}"))
        val largeSummary = JSONObject().put("message", "é".repeat(200)).toString()
        assertTrue(store.append("job", 2, "job_summary", largeSummary))
        assertTrue(store.append("job", 3, "cancelled", "{}"))
        assertFalse(store.append("job", 4, "step", "{}"))
        assertEquals(listOf(2L, 3L), VpsJobEventStore(eventsDir).read("job").map { it.id })
        assertEquals(largeSummary, store.read("job").first().data)
    }

    @Test
    fun byte_cap_evicts_ordinary_events_for_summary_and_terminal() {
        val eventsDir = tmp.newFolder("events-byte-protected")
        val store = VpsJobEventStore(eventsDir, maxEventsPerJob = 100, maxBytesPerJob = 500)
        val payload = JSONObject().put("message", "é".repeat(70)).toString()
        assertTrue(store.append("job", 1, "step", payload))
        assertTrue(store.append("job", 2, "step", payload))
        assertTrue(store.append("job", 3, "job_summary", payload))
        assertTrue(store.append("job", 4, "failed", "{}"))

        val reloaded = VpsJobEventStore(eventsDir, maxEventsPerJob = 100, maxBytesPerJob = 500)
        assertEquals(listOf(3L, 4L), reloaded.read("job").map { it.id })
        assertTrue(reloaded.read("job").last().terminal)
        assertTrue(reloaded.eventFile("job")!!.length() <= 500L)
    }

    @Test
    fun sanitizeJobId_prevents_path_traversal_and_unsafe_filenames() {
        val eventsDir = tmp.newFolder("events-sanitize")
        val eventStore = VpsJobEventStore(eventsDir)
        val canonicalDir = eventsDir.canonicalFile

        val unsafeIds =
            listOf(
                "../escape",
                "../../etc/passwd",
                "..\\windows\\system32",
                "a/b/c",
                ".",
                "..",
                ".hidden",
                "job with spaces\nand\ttabs",
                "x".repeat(250),
            )
        for (raw in unsafeIds) {
            val safe = VpsJobEventStore.sanitizeJobId(raw)
            assertTrue("sanitized id must be non-blank for '$raw'", safe.isNotBlank())
            assertFalse("must not contain '/': $safe", safe.contains('/'))
            assertFalse("must not contain '\\': $safe", safe.contains('\\'))
            assertFalse("must not contain '..': $safe", safe.contains(".."))
            assertFalse("must not start with '.': $safe", safe.startsWith('.'))

            val file = eventStore.eventFile(raw)
            assertNotNull(file)
            assertEquals(canonicalDir, file!!.parentFile.canonicalFile)
            assertTrue(eventStore.append(raw, 1L, "step", JSONObject().put("message", "safe").toString()))
            assertEquals(1, eventStore.read(raw).size)
        }

        assertEquals("", VpsJobEventStore.sanitizeJobId(""))
        assertEquals("", VpsJobEventStore.sanitizeJobId("   "))
        assertNull(eventStore.eventFile("   "))
        assertFalse(eventStore.append("   ", 1L, "step", JSONObject().put("message", "skip").toString()))
        assertTrue(eventStore.read("   ").isEmpty())
    }

    @Test
    fun pruneOld_removes_oldest_ndjson_files_and_leaves_non_ndjson_untouched() {
        val eventsDir = tmp.newFolder("events-prune")
        val eventStore = VpsJobEventStore(eventsDir, maxFiles = 100)
        val baseTime = 1_700_000_000_000L

        for (i in 1..6) {
            val id = "job-%02d".format(i)
            assertTrue(eventStore.append(id, 1L, "step", JSONObject().put("message", "msg $i").toString()))
            val f = eventStore.eventFile(id)!!
            assertTrue(f.setLastModified(baseTime + i * 10_000L))
        }
        val legacyJsonl = File(eventsDir, "job-01.jsonl").apply { writeText("{\"id\":1,\"type\":\"step\",\"message\":\"legacy\",\"tsMs\":1}\n") }

        val deleted = eventStore.pruneOld(maxFiles = 2)
        assertEquals(4, deleted)
        assertTrue("sibling .jsonl file must not be touched", legacyJsonl.isFile)

        val remaining =
            eventsDir
                .listFiles { f -> f.isFile && f.name.endsWith(VpsJobEventStore.FILE_EXTENSION) }
                ?.map { it.name }
                ?.sorted()
                .orEmpty()
        assertEquals(listOf("job-05.ndjson", "job-06.ndjson"), remaining)

        // Automatic pruning on new job creation when maxFiles is small.
        val autoDir = tmp.newFolder("events-auto-prune")
        val autoStore = VpsJobEventStore(autoDir, maxFiles = 3)
        for (i in 1..5) {
            val id = "auto-%02d".format(i)
            assertTrue(autoStore.append(id, 1L, "step", JSONObject().put("message", "auto $i").toString()))
            autoStore.eventFile(id)?.setLastModified(baseTime + i * 10_000L)
        }
        val autoRemaining =
            autoDir
                .listFiles { f -> f.isFile && f.name.endsWith(VpsJobEventStore.FILE_EXTENSION) }
                ?.size ?: 0
        assertEquals(3, autoRemaining)
    }

    @Test
    fun io_errors_fail_soft_without_throwing() {
        val notADir = tmp.newFile("regular-file-not-a-dir")
        val eventStore = VpsJobEventStore(notADir)

        assertFalse(eventStore.append("job-fail", 1L, "step", JSONObject().put("message", "hello").toString()))
        assertTrue(eventStore.read("job-fail").isEmpty())
        assertFalse(eventStore.hasEvents("job-fail"))
        assertEquals(0, eventStore.pruneOld(maxFiles = 5))
    }

    @Test
    fun concurrent_appends_are_thread_safe() {
        val eventStore = VpsJobEventStore(tmp.newFolder("events-concurrent"))
        val threads = 6
        val perThread = 25
        val pool = Executors.newFixedThreadPool(threads)
        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        try {
            for (t in 0 until threads) {
                pool.submit {
                    ready.countDown()
                    start.await(5, TimeUnit.SECONDS)
                    try {
                        for (i in 1..perThread) {
                            val eventId = (t * perThread + i).toLong()
                            eventStore.append(
                                "job-concurrent",
                                eventId,
                                "step",
                                JSONObject().put("message", "t$t-e$i").put("ts", 1_000L + eventId).toString(),
                            )
                        }
                    } finally {
                        done.countDown()
                    }
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            assertTrue(done.await(10, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }

        val all = eventStore.read("job-concurrent", afterEventId = 0L, limit = 500)
        assertEquals(threads * perThread, all.size)
        assertEquals((1L..(threads * perThread).toLong()).toSet(), all.map { it.id }.toSet())
    }

    @Test
    fun registry_restart_simulation_falls_back_to_event_store() {
        val storeDir = tmp.newFolder("registry-restart")
        val store1 = VpsJobStore(storeDir).apply { load() }
        val registry1 = VpsJobRegistry(store = store1)

        val spec = VpsJobSpec("Suarez1907/coder", "main", "feat/event-store", "test restart")
        val job = registry1.create(spec, "job-restart-1")
        job.markStarted()
        val e1 = job.emit("step", JSONObject().put("message", "Adım 1 · analiz"))!!
        val e2 = job.emit("tool", JSONObject().put("step", 2).put("tool", "read_file").put("path", "src/A.kt"))!!
        registry1.finish(job, "completed", JSONObject().put("summary", "Bitti."))

        // Every emitted event must carry a non-blank message.
        for (evt in job.eventsAfter(0L)) {
            assertTrue(
                "SSE event ${evt.type} must have non-blank message: ${evt.data}",
                JSONObject(evt.data).optString("message").isNotBlank(),
            )
        }
        assertEquals(1L, e1.id)
        assertEquals(2L, e2.id)

        // Simulate runner restart: fresh store + fresh registry with empty RAM.
        val store2 = VpsJobStore(storeDir).apply { load() }
        val registry2 = VpsJobRegistry(store = store2)
        assertNull("RAM registry must be empty after restart", registry2.jobs["job-restart-1"])

        val replayed = registry2.readPersistedEvents("job-restart-1")
        assertNotNull(replayed)
        assertEquals(3, replayed!!.size)
        assertEquals(listOf("step", "tool", "completed"), replayed.map { it.type })
        assertTrue(replayed.last().terminal)
        assertTrue(replayed.all { JSONObject(it.data).optString("message").isNotBlank() })

        val afterOne = registry2.readPersistedEvents("job-restart-1", afterEventId = 1L)
        assertNotNull(afterOne)
        assertEquals(listOf(2L, 3L), afterOne!!.map { it.id })

        val afterAll = registry2.readPersistedEvents("job-restart-1", afterEventId = 3L)
        assertNotNull("known job with cursor at end returns empty list, not null", afterAll)
        assertTrue(afterAll!!.isEmpty())

        assertNull("unknown job must return null for 404", registry2.readPersistedEvents("job-unknown-999"))
    }

    @Test
    fun registry_replays_summary_and_terminal_after_event_cap_and_restart() {
        val storeDir = tmp.newFolder("registry-cap-restart")
        val store = VpsJobStore(storeDir).apply { load() }
        val events = VpsJobEventStore.forStoreDir(storeDir, maxEventsPerJob = 3)
        val registry = VpsJobRegistry(store = store, eventStore = events)
        val spec = VpsJobSpec("Suarez1907/coder", "main", "feat/event-store", "test restart")
        val job = registry.create(spec, "job-capped")
        repeat(5) { job.emit("step", JSONObject().put("message", "step $it")) }
        job.emit("job_summary", JSONObject().put("message", "summary"))
        registry.finish(job, "completed", JSONObject().put("summary", "done"))

        val restarted = VpsJobRegistry(store = VpsJobStore(storeDir).apply { load() })
        val replayed = restarted.readPersistedEvents("job-capped")!!
        assertEquals(listOf("step", "job_summary", "completed"), replayed.map { it.type })
        assertTrue(replayed.last().terminal)
        assertEquals(listOf("completed"), restarted.readPersistedEvents("job-capped", afterEventId = 6)!!.map { it.type })
    }

    @Test
    fun http_sse_events_endpoint_survives_server_restart() {
        val storeDir = tmp.newFolder("http-sse-restart")
        val engine =
            object : VpsJobEngine {
                override suspend fun run(ctx: VpsJobContext) {
                    ctx.emit("step", JSONObject().put("message", "Adım 1 · keşif"))
                    ctx.emit("step", JSONObject().put("message", "Adım 2 · uygulama"))
                    ctx.complete("completed", JSONObject().put("summary", "İş başarıyla tamamlandı."))
                }
            }

        val s1 = startServer(storeDir, engine)
        val (postCode, postBody) = post(s1, "/v2/jobs", jobBody())
        assertEquals(200, postCode)
        val jobId = JSONObject(postBody).getString("jobId")
        awaitTerminal(s1, jobId)

        // Restart server on the same storeDir (RAM jobs map is empty on s2).
        val idleEngine =
            object : VpsJobEngine {
                override suspend fun run(ctx: VpsJobContext) {
                    ctx.emit("noop", JSONObject().put("message", "hazır"))
                }
            }
        val s2 = startServer(storeDir, idleEngine)
        assertNull(s2.registry.jobs[jobId])

        val (code, sseBody) = get(s2, "/v2/jobs/$jobId/events")
        assertEquals("Persisted job events should return 200 after restart", 200, code)
        assertTrue("Expected id: 1 in SSE replay:\n$sseBody", sseBody.contains("id: 1\n"))
        assertTrue("Expected step message in SSE replay:\n$sseBody", sseBody.contains("Adım 1 · keşif"))
        assertTrue("Expected completed event in SSE replay:\n$sseBody", sseBody.contains("event: completed"))
        assertTrue("Expected terminal flag in SSE replay:\n$sseBody", sseBody.contains("\"terminal\":true"))

        // Last-Event-ID cursor filtering after restart.
        val (replayCode, replayBody) = get(s2, "/v2/jobs/$jobId/events", lastEventId = "2")
        assertEquals(200, replayCode)
        assertFalse(replayBody.contains("id: 1\n"))
        assertFalse(replayBody.contains("id: 2\n"))
        assertTrue(replayBody.contains("event: completed"))

        // Unknown job still returns 404.
        val (missingCode, _) = get(s2, "/v2/jobs/job-does-not-exist/events")
        assertEquals(404, missingCode)
    }

    private fun startServer(
        storeDir: File,
        engine: VpsJobEngine,
    ): VpsHttpServer {
        server?.stop()
        val s =
            VpsHttpServer(
                requestedPort = 0,
                host = "127.0.0.1",
                token = "sekret",
                toolWorkspacesRoot = java.nio.file.Files.createTempDirectory("vps-tools-").toFile(),
                engine = engine,
                keepAliveMs = 100L,
                jobStoreDir = storeDir,
            )
        s.start()
        server = s
        return s
    }

    private fun get(
        s: VpsHttpServer,
        path: String,
        lastEventId: String? = null,
    ): Pair<Int, String> {
        val builder =
            Request
                .Builder()
                .url("http://127.0.0.1:${s.port}$path")
                .header("Authorization", "Bearer sekret")
        if (lastEventId != null) builder.header("Last-Event-ID", lastEventId)
        client.newCall(builder.build()).execute().use { return it.code to (it.body?.string() ?: "") }
    }

    private fun post(
        s: VpsHttpServer,
        path: String,
        body: String,
    ): Pair<Int, String> {
        val req =
            Request
                .Builder()
                .url("http://127.0.0.1:${s.port}$path")
                .header("Authorization", "Bearer sekret")
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
        client.newCall(req).execute().use { return it.code to (it.body?.string() ?: "") }
    }

    private fun jobBody(): String =
        JSONObject()
            .put("repo", "Suarez1907/coder")
            .put("baseBranch", "main")
            .put("newBranch", "feat/event-store-sse")
            .put("prompt", "persistent SSE event store test")
            .put("modelBindings", JSONArray())
            .put("redLines", JSONObject().put("allowAutoMerge", false).put("blockMain", true))
            .toString()

    private fun awaitTerminal(
        s: VpsHttpServer,
        jobId: String,
        timeoutMs: Long = 8_000L,
    ) {
        val job = s.registry.jobs[jobId]!!
        val t0 = System.currentTimeMillis()
        while (!s.registry.hasEnded(jobId) && System.currentTimeMillis() - t0 < timeoutMs) {
            Thread.sleep(20)
        }
        assertTrue("Job did not become terminal in time: $jobId", job.terminal && s.registry.hasEnded(jobId))
    }
}
