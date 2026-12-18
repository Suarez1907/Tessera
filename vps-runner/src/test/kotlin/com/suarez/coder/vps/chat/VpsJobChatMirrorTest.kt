package com.suarez.coder.vps.chat

import com.suarez.coder.vps.VpsJobRegistry
import com.suarez.coder.vps.VpsJobSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicInteger

class VpsJobChatMirrorTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun store() = ConversationalChatStore(temporaryFolder.newFolder("chat-sessions"))

    private fun lifecycle(
        jobId: String = "job-abc123",
        status: String = "running",
        terminal: Boolean = false,
        lastError: String = "",
        prUrl: String = "",
        costUsd: Double = 0.0,
        cacheHitPct: Int = 0,
    ) = VpsJobLifecycle(
        jobId = jobId,
        repo = "Suarez1907/Tessera",
        baseBranch = "main",
        branch = "feat/mirror",
        status = status,
        terminal = terminal,
        promptPreview = "Add the mirror",
        prUrl = prUrl,
        model = "gpt-test",
        costUsd = costUsd,
        cacheHitPct = cacheHitPct,
        lastError = lastError,
        createdAtMs = 1_700_000_000_000L,
        finishedAtMs = if (terminal) 1_700_000_060_000L else 0L,
    )

    @Test
    fun session_id_is_job_prefixed_and_never_doubles_the_prefix() {
        val mirror = VpsJobChatMirror(store())
        assertEquals("job-abc123", mirror.sessionIdFor("abc123"))
        assertEquals("job-abc123", mirror.sessionIdFor("job-abc123"))
    }

    @Test
    fun first_sync_creates_a_bound_thread_with_one_status_card() {
        val store = store()
        val mirror = VpsJobChatMirror(store)

        val id = mirror.sync(lifecycle())

        assertEquals("job-abc123", id)
        assertTrue(store.sessionExists(id))
        val session = store.getSession(id)!!
        assertEquals("Suarez1907/Tessera", session.repo)
        assertEquals("main", session.baseBranch)
        assertEquals(1_700_000_000_000L, session.createdAtMs)
        assertEquals(1, session.messages.size)
        val card = session.messages.single()
        assertEquals("assistant", card.role)
        assertTrue(card.content.startsWith("Job job-abc123: running\n"))
        assertTrue(card.content.contains("Repo: Suarez1907/Tessera (branch feat/mirror, base main)"))
        assertTrue(card.content.contains("Prompt: Add the mirror"))
    }

    @Test
    fun repeated_sync_of_the_same_state_changes_nothing() {
        val store = store()
        val mirror = VpsJobChatMirror(store)
        mirror.sync(lifecycle())
        val before = store.getSession("job-abc123")!!

        mirror.sync(lifecycle())
        mirror.sync(lifecycle())

        assertEquals(before, store.getSession("job-abc123"))
        assertEquals(1, store.listSessions().count { it.id == "job-abc123" })
    }

    @Test
    fun later_state_replaces_the_card_in_place_and_keeps_its_creation_time() {
        val store = store()
        val mirror = VpsJobChatMirror(store)
        mirror.sync(lifecycle(status = "running"))
        val firstCard = store.getSession("job-abc123")!!.messages.single()

        mirror.sync(
            lifecycle(
                status = "completed",
                terminal = true,
                prUrl = "https://github.com/Suarez1907/Tessera/pull/999",
                costUsd = 0.12345,
                cacheHitPct = 91,
            ),
        )

        val messages = store.getSession("job-abc123")!!.messages
        assertEquals(1, messages.size)
        val card = messages.single()
        assertEquals(firstCard.id, card.id)
        assertEquals(firstCard.createdAtMs, card.createdAtMs)
        assertTrue(card.content.startsWith("Job job-abc123: completed\n"))
        assertTrue(card.content.contains("Cost: \$0.1235 · KV cache: 91%"))
        assertTrue(card.content.contains("PR: https://github.com/Suarez1907/Tessera/pull/999"))
    }

    @Test
    fun user_follow_ups_in_the_thread_survive_later_syncs() {
        val store = store()
        val mirror = VpsJobChatMirror(store)
        mirror.sync(lifecycle(status = "error", terminal = true, lastError = "boom"))
        store.appendMessage("job-abc123", ChatMessage(role = "user", content = "Why did it fail?", turnId = "turn-2"))

        mirror.sync(lifecycle(status = "error", terminal = true, lastError = "boom"))

        val messages = store.getSession("job-abc123")!!.messages
        assertEquals(listOf("assistant", "user"), messages.map { it.role })
        assertEquals("Why did it fail?", messages[1].content)
        assertTrue(messages[0].content.contains("Last error: boom"))
    }

    @Test
    fun the_card_text_passes_through_the_redactor() {
        val store = store()
        val mirror = VpsJobChatMirror(store, redact = { it.replace("ghp_SECRET", "***REDACTED***") })

        mirror.sync(lifecycle(status = "error", terminal = true, lastError = "push failed with ghp_SECRET"))

        val content = store.getSession("job-abc123")!!.messages.single().content
        assertFalse(content.contains("ghp_SECRET"))
        assertTrue(content.contains("Last error: push failed with ***REDACTED***"))
    }

    @Test
    fun render_is_deterministic_and_clamps_cache_and_cost() {
        val mirror = VpsJobChatMirror(store())
        val weird = lifecycle(costUsd = Double.NaN, cacheHitPct = 250)

        assertEquals(mirror.render(weird), mirror.render(weird))
        val text = mirror.render(weird)
        assertTrue(text.contains("Cost: \$0.0000 · KV cache: 100%"))
        assertFalse(text.contains("PR:"))
        assertFalse(text.contains("Last error:"))
    }

    @Test
    fun session_id_outside_the_safe_pattern_is_rejected_by_the_store() {
        val mirror = VpsJobChatMirror(store())
        try {
            mirror.sync(lifecycle(jobId = "../escape"))
            fail("expected the store to reject an unsafe session id")
        } catch (_: IllegalArgumentException) {
            // expected: the mirror never writes outside the chat directory
        }
    }

    @Test
    fun registry_reports_create_start_and_terminal_transitions_to_the_listener() {
        val seen = mutableListOf<Pair<String, String>>()
        val registry =
            VpsJobRegistry(onLifecycleChanged = { job -> seen += job.id to job.status })
        val spec = VpsJobSpec(repo = "Suarez1907/Tessera", baseBranch = "main", newBranch = "feat/hook", prompt = "p")

        val job = registry.create(spec, "job-hook01")
        job.markStarted()
        registry.notifyLifecycleChanged(job)
        registry.finish(job, "completed", org.json.JSONObject().put("summary", "ok"))

        assertEquals(
            listOf("job-hook01" to "queued", "job-hook01" to "running", "job-hook01" to "completed"),
            seen,
        )
    }

    @Test
    fun a_throwing_listener_never_breaks_the_job() {
        val calls = AtomicInteger()
        val registry =
            VpsJobRegistry(onLifecycleChanged = {
                calls.incrementAndGet()
                error("listener failure")
            })
        val spec = VpsJobSpec(repo = "Suarez1907/Tessera", baseBranch = "main", newBranch = "feat/hook", prompt = "p")

        val job = registry.create(spec, "job-hook02")
        registry.finish(job, "error", org.json.JSONObject().put("message", "x"))

        assertEquals(2, calls.get())
        assertTrue(job.terminal)
        assertEquals("error", job.status)
    }
}
