package com.suarez.coder.vps

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class VpsAgentRoomTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private var server: VpsHttpServer? = null
    private val client =
        OkHttpClient
            .Builder()
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    private val sseExecutor = Executors.newSingleThreadExecutor()

    private val idleEngine =
        object : VpsJobEngine {
            override suspend fun run(ctx: VpsJobContext) = Unit
        }

    @After
    fun tearDown() {
        server?.stop()
        server = null
        sseExecutor.shutdownNow()
    }

    @Test
    fun disk_persistence_and_mention_extraction_survive_reload() {
        val dataDir = tmp.newFolder("runner-data")
        val first = VpsAgentRoomStore(dataDir)
        val saved =
            first.append(
                room = "genel",
                sender = "Tessera",
                role = "tessera",
                body = "Merhaba @tessera, @taktikx ve yine @tessera",
            )
        assertEquals(listOf("tessera", "taktikx"), saved.mentions)
        assertTrue(java.io.File(dataDir, "rooms/genel.jsonl").isFile)
        first.close()

        val reloaded = VpsAgentRoomStore(dataDir)
        val messages = reloaded.messages("genel")
        assertEquals(1, messages.size)
        assertEquals(saved.id, messages.single().id)
        assertEquals(saved.body, messages.single().body)
        assertEquals(saved.mentions, messages.single().mentions)
        val next = reloaded.append("genel", "Claude", "claude", "devam")
        assertTrue(next.id.toLong() > saved.id.toLong())
        reloaded.close()
    }

    @Test
    fun http_messages_filters_and_lock_status_work() {
        val s = start()
        val unauthenticated =
            client.newCall(Request.Builder().url(url(s, "/v2/rooms/status")).build()).execute()
        unauthenticated.use { assertEquals(401, it.code) }
        val validBody = JSONObject().put("sender", "Tessera").put("role", "tessera").put("body", "test")
        assertEquals(400, post(s, "/v2/rooms/Geçersiz/messages", validBody.toString()).first)
        assertEquals(400, post(s, "/v2/rooms/genel/messages", validBody.put("lockAction", 7).toString()).first)

        val (createdCode, createdBody) =
            post(
                s,
                "/v2/rooms/deploy-kilidi/messages",
                JSONObject()
                    .put("sender", "Tessera")
                    .put("role", "tessera")
                    .put("body", "@claude deploy kilidini alıyorum")
                    .put("lockAction", "acquire")
                    .put("lockResource", "vps-deploy")
                    .toString(),
            )
        assertEquals(createdBody, 201, createdCode)
        val created = JSONObject(createdBody).getJSONObject("message")
        assertEquals("claude", created.getJSONArray("mentions").getString(0))

        val (statusCode, statusBody) = get(s, "/v2/rooms/status")
        assertEquals(200, statusCode)
        val status = JSONObject(statusBody)
        assertTrue(status.getBoolean("ok"))
        assertEquals(4, status.getJSONArray("channels").length())
        val lock = status.getJSONArray("activeLocks").getJSONObject(0)
        assertEquals("vps-deploy", lock.getString("resource"))
        assertEquals("Tessera", lock.getString("holder"))
        assertEquals("deploy-kilidi", lock.getString("room"))

        val (secondCode, secondBody) =
            post(
                s,
                "/v2/rooms/deploy-kilidi/messages",
                JSONObject()
                    .put("sender", "Claude")
                    .put("role", "claude")
                    .put("body", "ikinci")
                    .toString(),
            )
        assertEquals(201, secondCode)
        val secondId = JSONObject(secondBody).getJSONObject("message").getString("id")
        val (listCode, listBody) = get(s, "/v2/rooms/deploy-kilidi/messages?limit=50&sinceId=${created.getString("id")}")
        assertEquals(200, listCode)
        val listed = JSONObject(listBody).getJSONArray("messages")
        assertEquals(1, listed.length())
        assertEquals(secondId, listed.getJSONObject(0).getString("id"))

        val (releaseCode, _) =
            post(
                s,
                "/v2/rooms/deploy-kilidi/messages",
                JSONObject()
                    .put("sender", "Tessera")
                    .put("role", "tessera")
                    .put("body", "kilit serbest")
                    .put("lockAction", "release")
                    .put("lockResource", "vps-deploy")
                    .toString(),
            )
        assertEquals(201, releaseCode)
        val (_, releasedBody) = get(s, "/v2/rooms/status")
        assertEquals(0, JSONObject(releasedBody).getJSONArray("activeLocks").length())
        val channel =
            JSONObject(releasedBody).getJSONArray("channels").let { channels ->
                (0 until channels.length()).map(channels::getJSONObject).single { it.getString("room") == "deploy-kilidi" }
            }
        assertEquals(3, channel.getInt("messageCount"))
        assertEquals("Tessera", channel.getString("lastSender"))
    }

    @Test
    fun sse_replays_tail_and_delivers_live_message() {
        val s = start()
        val (oldCode, oldBody) =
            post(
                s,
                "/v2/rooms/genel/messages",
                JSONObject()
                    .put("sender", "System")
                    .put("role", "system")
                    .put("body", "eski")
                    .toString(),
            )
        assertEquals(oldBody, 201, oldCode)

        val request =
            Request
                .Builder()
                .url(url(s, "/v2/rooms/genel/events?tail=1"))
                .header("Authorization", "Bearer sekret")
                .header("Accept", "text/event-stream")
                .build()
        val responseFuture = sseExecutor.submit<Response> { client.newCall(request).execute() }
        val response = responseFuture.get(5, TimeUnit.SECONDS)
        response.use {
            assertEquals(200, it.code)
            assertTrue(it.header("Content-Type").orEmpty().startsWith("text/event-stream"))
            val source = it.body!!.source()
            val oldEvent = readSseEvent(source)
            assertEquals("eski", JSONObject(oldEvent).getString("body"))

            val (liveCode, liveBody) =
                post(
                    s,
                    "/v2/rooms/genel/messages",
                    JSONObject()
                        .put("sender", "Gemini")
                        .put("role", "gemini")
                        .put("body", "canlı @tessera")
                        .toString(),
                )
            assertEquals(liveBody, 201, liveCode)
            val liveEvent = readSseEvent(source)
            val live = JSONObject(liveEvent)
            assertEquals("canlı @tessera", live.getString("body"))
            assertEquals("tessera", live.getJSONArray("mentions").getString(0))
        }
    }

    private fun readSseEvent(source: okio.BufferedSource): String {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            val first = source.readUtf8Line() ?: continue
            if (first.startsWith(":")) {
                source.readUtf8Line()
                continue
            }
            assertTrue(first.startsWith("id: "))
            assertEquals("event: message", source.readUtf8Line())
            val data = source.readUtf8Line()
            assertTrue(data.orEmpty().startsWith("data: "))
            assertEquals("", source.readUtf8Line())
            return data!!.removePrefix("data: ")
        }
        throw AssertionError("SSE olayı zamanında gelmedi")
    }

    private fun start(): VpsHttpServer {
        val store = VpsAgentRoomStore(tmp.newFolder("http-${System.nanoTime()}"), envProvider = { null })
        val s =
            VpsHttpServer(
                requestedPort = 0,
                host = "127.0.0.1",
                token = "sekret",
                engine = idleEngine,
                keepAliveMs = 100L,
                toolWorkspacesRoot = tmp.newFolder("workspaces-${System.nanoTime()}"),
                agentRoomStore = store,
            )
        s.start()
        server = s
        return s
    }

    private fun url(
        s: VpsHttpServer,
        path: String,
    ) = "http://127.0.0.1:${s.port}$path"

    private fun get(
        s: VpsHttpServer,
        path: String,
    ): Pair<Int, String> {
        val request =
            Request
                .Builder()
                .url(url(s, path))
                .header("Authorization", "Bearer sekret")
                .build()
        client.newCall(request).execute().use { return it.code to it.body!!.string() }
    }

    private fun post(
        s: VpsHttpServer,
        path: String,
        body: String,
    ): Pair<Int, String> {
        val request =
            Request
                .Builder()
                .url(url(s, path))
                .header("Authorization", "Bearer sekret")
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
        client.newCall(request).execute().use { return it.code to it.body!!.string() }
    }
}
