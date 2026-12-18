package com.suarez.coder.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationalChatUiStateTest {
    private fun event(
        state: ConversationalChatUiState,
        type: String,
        fields: String = "",
        turn: String = "turn-1",
        message: String = "message-1",
    ) = reduceChatEvent(state, type, """{"turnId":"$turn","clientMessageId":"$message"$fields}""")

    @Test
    fun streaming_tools_and_final_message_are_kept_per_turn() {
        val initial = ConversationalChatUiState(repo = "owner/repo")
        var state = event(initial, "turn_started", ""","atMs":100""")
        assertTrue(state.turns.single().isTyping)
        assertEquals(100L, state.turns.single().startedAtMs)
        state = event(state, "route_decided", ""","route":"web_research","reason":"look it up"""")
        assertEquals(ConversationalRoute.WEB_RESEARCH, state.turns.single().route)
        assertEquals("look it up", state.turns.single().routeReason)
        state = event(state, "tool_call", ""","tool":"web_search","summary":"searching","callId":"c1"""")
        state = event(state, "tool_call", ""","tool":"web_fetch","summary":"reading","callId":"c2"""")
        assertEquals(ChatToolStatus.RUNNING, state.turns.single().tools.first().status)
        state = event(state, "tool_result", ""","callId":"c2","ok":false,"summary":"failed"""")
        state = event(state, "tool_result", ""","callId":"c1","ok":true,"summary":"found","sources":[{"title":"Site","url":"https://example.com"}]""")
        assertEquals(ChatToolStatus.SUCCEEDED, state.turns.single().tools[0].status)
        assertEquals(ChatToolStatus.FAILED, state.turns.single().tools[1].status)
        assertEquals(listOf(ChatSource("Site", "https://example.com")), state.turns.single().tools[0].sources)
        state = event(state, "delta", ""","text":"Hello"""")
        state = event(state, "delta", ""","text":" world"""")
        assertEquals("Hello world", state.turns.single().text)
        state = event(state, "message_done", ""","text":"Final","costUsd":0.01,"sources":[{"title":"Source","url":"https://example.com"}]""")
        assertEquals("Final", state.turns.single().text)
        assertEquals(listOf(ChatSource("Source", "https://example.com")), state.turns.single().sources)
        assertEquals(0.01, state.turns.single().messageCostUsd!!, 0.0001)
        state = event(state, "turn_done", ""","costUsd":0.02,"atMs":200""")
        assertFalse(state.turns.single().isTyping)
        assertEquals(0.02, state.turns.single().turnCostUsd!!, 0.0001)
        assertEquals(200L, state.turns.single().finishedAtMs)
        assertTrue(initial.turns.isEmpty())
        val next = event(state, "turn_started", turn = "turn-2", message = "message-2")
        assertEquals(2, next.turns.size)
        assertEquals("Final", next.turns.first().text)
    }

    @Test
    fun coding_job_requires_confirmation_then_tracks_progress() {
        var state = event(ConversationalChatUiState(repo = "owner/repo"), "turn_started")
        state = event(state, "route_decided", ""","route":"coding_job"""")
        state = event(state, "confirmation_required", ""","action":"start_coding_job","prompt":"Fix it","branch":"feature","estimatedBudgetUsd":0.5""")
        assertEquals(PendingJobConfirmation("turn-1", "Fix it", "owner/repo", "feature", 0.5), state.pendingConfirmation)
        state = event(state, "job_started", ""","jobId":"job-1","branch":"feature"""")
        assertNull(state.pendingConfirmation)
        assertEquals("job-1", state.turns.single().jobId)
        assertEquals("feature", state.turns.single().jobBranch)
        state = event(state, "job_progress", ""","jobId":"job-1","status":"running","message":"Working"""")
        assertEquals("running", state.turns.single().jobStatus)
        assertEquals("Working", state.turns.single().jobMessage)
        state = event(state, "message_done", ""","text":"Started"""")
        state = event(state, "turn_done")
        assertFalse(state.turns.single().isTyping)
    }

    @Test
    fun error_and_decline_clear_confirmation_and_allow_next_turn() {
        var state = event(ConversationalChatUiState(), "turn_started")
        state = event(state, "route_decided", ""","route":"coding_job"""")
        state = event(state, "confirmation_required", ""","action":"start_coding_job","prompt":"Fix"""")
        state = event(state, "turn_error", ""","code":"timeout","message":"Try again"""")
        assertNull(state.pendingConfirmation)
        assertEquals("timeout", state.turns.single().errorCode)
        assertEquals("Try again", state.turns.single().errorMessage)
        assertEquals(state, event(state, "delta", ""","text":"late""""))
        state = event(state, "turn_done")
        state = event(state, "turn_started", turn = "turn-2", message = "message-2")
        state = event(state, "route_decided", ""","route":"coding_job"""", "turn-2", "message-2")
        state = event(state, "confirmation_required", ""","action":"start_coding_job","prompt":"Fix"""", "turn-2", "message-2")
        state = event(state, "message_done", ""","text":"Cancelled"""", "turn-2", "message-2")
        assertNull(state.pendingConfirmation)
        state = event(state, "turn_done", turn = "turn-2", message = "message-2")
        assertEquals("Cancelled", state.turns.last().text)
    }

    @Test
    fun invalid_stale_and_unrelated_events_do_not_change_state() {
        var state = event(ConversationalChatUiState(), "turn_started")
        assertEquals(state, reduceChatEvent(state, "delta", "not json"))
        assertEquals(state, reduceChatEvent(state, "delta", """{"turnId":"turn-1"}"""))
        assertEquals(state, event(state, "delta", ""","text":"wrong"""", message = "other"))
        assertEquals(state, event(state, "turn_started", turn = "turn-2"))
        assertEquals(state, event(state, "unknown"))
        assertEquals(state, event(state, "route_decided", ""","route":"unknown""""))
        assertEquals(state, event(state, "confirmation_required", ""","action":"start_coding_job","prompt":"Fix""""))
        assertEquals(state, event(state, "tool_result", ""","callId":"missing","ok":true,"summary":"done""""))
        state = event(state, "route_decided", ""","route":"repo_read"""")
        assertEquals(ConversationalRoute.REPO_READ, state.turns.single().route)
        state = event(state, "route_decided", ""","route":"chat"""")
        assertEquals(ConversationalRoute.CHAT, state.turns.single().route)
        state = event(state, "turn_done")
        assertEquals(state, event(state, "delta", ""","text":"late""""))
        assertEquals(state, event(state, "turn_started"))
    }

    @Test
    fun source_links_only_allow_web_urls() {
        assertTrue(isSafeChatSourceUrl("https://example.com/page"))
        assertTrue(isSafeChatSourceUrl("http://example.com"))
        assertFalse(isSafeChatSourceUrl("javascript:alert(1)"))
        assertFalse(isSafeChatSourceUrl("https://example.com@evil.example"))
        assertFalse(isSafeChatSourceUrl("https://"))
    }
}
