package com.suarez.coder

import com.suarez.coder.ui.agentroom.AGENT_ROOM_CHANNELS
import com.suarez.coder.ui.agentroom.AgentRoomUiState
import com.suarez.coder.ui.agentroom.mergeAgentRoomChannels
import com.suarez.coder.ui.agentroom.mergeAgentRoomMessages
import com.suarez.coder.vps.AgentRoomActiveLock
import com.suarez.coder.vps.AgentRoomJson
import com.suarez.coder.vps.AgentRoomRole
import com.suarez.coder.vps.AgentRoomSseEvent
import com.suarez.coder.vps.AgentRoomSseParser
import com.suarez.coder.vps.AgentRoomClient
import com.suarez.coder.vps.formatAgentRoomLocks
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class AgentRoomClientAndStateTest {
    @Test
    fun cancellingBlockedStreamClosesCallPromptly() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val client = AgentRoomClient(server.url("/").toString(), http = OkHttpClient())
            val job = launch(Dispatchers.IO) { client.streamEvents("genel", onMessage = {}) }
            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            withTimeout(2_000) { job.cancelAndJoin() }
        }
    }

    @Test
    fun parseStatus_contract() {
        val json =
            """
            {
              "ok": true,
              "channels": [
                {"room": "genel", "messageCount": 3, "lastMessageAtMs": 1700000000000, "lastSender": "Gemini"},
                {"room": "tessera", "messageCount": 0, "lastMessageAtMs": null, "lastSender": null}
              ],
              "activeLocks": [
                {"resource": "deploy-kilidi", "holder": "Tessera", "room": "deploy-kilidi", "acquiredAtMs": 1700000100000}
              ]
            }
            """.trimIndent()
        val status = AgentRoomJson.parseStatus(json)
        assertTrue(status.ok)
        assertEquals(2, status.channels.size)
        assertEquals("genel", status.channels[0].room)
        assertEquals(3, status.channels[0].messageCount)
        assertEquals("deploy-kilidi", status.activeLocks[0].resource)
        assertEquals("Tessera", status.activeLocks[0].holder)
    }

    @Test
    fun parseMessages_contract() {
        val json =
            """
            {
              "ok": true,
              "room": "genel",
              "messages": [
                {
                  "id": "m1",
                  "room": "genel",
                  "sender": "Gemini",
                  "role": "gemini",
                  "body": "Merhaba @Sen",
                  "mentions": ["Sen"],
                  "lockAction": null,
                  "lockResource": null,
                  "createdAtMs": 1700000001000
                },
                {
                  "id": "m2",
                  "room": "genel",
                  "sender": "Sen",
                  "role": "user",
                  "body": "Tamam",
                  "mentions": [],
                  "lockAction": null,
                  "lockResource": null,
                  "createdAtMs": 1700000002000
                }
              ]
            }
            """.trimIndent()
        val messages = AgentRoomJson.parseMessages(json)
        assertTrue(messages.ok)
        assertEquals("genel", messages.room)
        assertEquals(2, messages.messages.size)
        assertEquals("m1", messages.messages[0].id)
        assertEquals(listOf("Sen"), messages.messages[0].mentions)
    }

    @Test
    fun sseEvent_lineParsing_and_messageExtraction() {
        val parser = AgentRoomSseParser()
        var dispatched: AgentRoomSseEvent? = null
        parser.acceptLine("event: message")?.let { dispatched = it }
        parser.acceptLine("id: m-123")?.let { dispatched = it }
        parser
            .acceptLine(
                "data: {\"id\":\"m-123\",\"room\":\"genel\",\"sender\":\"Claude\",\"role\":\"claude\",\"body\":\"Test\",\"createdAtMs\":1700000003000}",
            )?.let {
                dispatched =
                    it
            }
        val event = parser.acceptLine("") ?: dispatched
        assertNotNull(event)
        assertEquals("message", event!!.event)
        val message = AgentRoomJson.parseSseMessage(event)
        assertNotNull(message)
        assertEquals("m-123", message!!.id)
        assertEquals("Claude", message.sender)
    }

    @Test
    fun sseParser_ignoresKeepaliveAndSupportsMultilineData() {
        val parser = AgentRoomSseParser()
        assertNull(parser.acceptLine(": keepalive"))
        assertNull(parser.acceptLine(""))
        parser.acceptLine("event: message")
        parser.acceptLine("data: {\"id\":\"m2\",\"room\":\"genel\",")
        parser.acceptLine("data: \"sender\":\"Tessera\",\"role\":\"tessera\",\"body\":\"ok\"}")
        val event = parser.acceptLine("")
        assertNotNull(event)
        assertEquals("m2", AgentRoomJson.parseSseMessage(event!!)?.id)
    }

    @Test
    fun roleBadgeMapping() {
        assertEquals(AgentRoomRole.GEMINI, AgentRoomRole.from("gemini", "Gemini"))
        assertEquals(AgentRoomRole.CLAUDE, AgentRoomRole.from("claude", "Claude"))
        assertEquals(AgentRoomRole.TESSERA, AgentRoomRole.from("tessera", "Tessera"))
        assertEquals(AgentRoomRole.USER, AgentRoomRole.from("user", "Sen"))
        assertEquals(AgentRoomRole.USER, AgentRoomRole.from("sen", "Sen"))
        assertEquals(AgentRoomRole.GEMINI, AgentRoomRole.from("assistant", "gemini-2.5-pro"))
        assertEquals(AgentRoomRole.CLAUDE, AgentRoomRole.from("assistant", "claude-sonnet-4"))
        assertEquals(AgentRoomRole.OTHER, AgentRoomRole.from("assistant", "unknown"))
    }

    @Test
    fun lockStateFormatting() {
        assertNull(formatAgentRoomLocks(emptyList()))
        val single = listOf(AgentRoomActiveLock(resource = "deploy-kilidi", holder = "Tessera"))
        assertEquals("deploy-kilidi · Tessera", formatAgentRoomLocks(single))
        val multiple =
            listOf(
                AgentRoomActiveLock(resource = "deploy-kilidi", holder = "Tessera"),
                AgentRoomActiveLock(resource = "db-migration", holder = "Gemini"),
            )
        assertEquals("deploy-kilidi · Tessera · +1 kilit", formatAgentRoomLocks(multiple))
    }

    @Test
    fun mergeMessages_deduplicates_and_preserves_order() {
        val initial =
            listOf(
                com.suarez.coder.vps.AgentRoomMessage(
                    id = "a",
                    room = "genel",
                    sender = "Sen",
                    role = "user",
                    body = "A",
                    createdAtMs = 1,
                ),
            )
        val incoming =
            listOf(
                com.suarez.coder.vps.AgentRoomMessage(
                    id = "a",
                    room = "genel",
                    sender = "Sen",
                    role = "user",
                    body = "A",
                    createdAtMs = 1,
                ),
                com.suarez.coder.vps.AgentRoomMessage(
                    id = "b",
                    room = "genel",
                    sender = "Gemini",
                    role = "gemini",
                    body = "B",
                    createdAtMs = 2,
                ),
            )
        val merged = mergeAgentRoomMessages(initial, incoming)
        assertEquals(listOf("a", "b"), merged.map { it.id })
    }

    @Test
    fun defaultChannels_match_contract() {
        assertEquals(listOf("genel", "tessera", "taktikx", "deploy-kilidi"), AGENT_ROOM_CHANNELS)
        val state = AgentRoomUiState()
        assertEquals("genel", state.selectedRoom)
        assertEquals(4, state.channels.size)
    }

    @Test
    fun mergeChannels_includes_dynamic_server_channels() {
        val current = AGENT_ROOM_CHANNELS.map { com.suarez.coder.vps.AgentRoomChannelStatus(it) }
        val incoming =
            listOf(
                com.suarez.coder.vps.AgentRoomChannelStatus(room = "yonetim-kurulu", messageCount = 8),
                com.suarez.coder.vps.AgentRoomChannelStatus(room = "tessera", messageCount = 334),
                com.suarez.coder.vps.AgentRoomChannelStatus(room = "is-emirleri", messageCount = 3),
                com.suarez.coder.vps.AgentRoomChannelStatus(room = "arge-onerileri", messageCount = 1),
                com.suarez.coder.vps.AgentRoomChannelStatus(room = "denetim-raporlari", messageCount = 1),
            )
        val merged = mergeAgentRoomChannels(current, incoming)
        assertEquals(
            listOf(
                "genel",
                "tessera",
                "taktikx",
                "deploy-kilidi",
                "arge-onerileri",
                "denetim-raporlari",
                "is-emirleri",
                "yonetim-kurulu",
            ),
            merged.map { it.room },
        )
        assertEquals(334, merged.first { it.room == "tessera" }.messageCount)
        assertEquals(8, merged.first { it.room == "yonetim-kurulu" }.messageCount)
    }
}
