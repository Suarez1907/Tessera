package com.suarez.coder.vps.harness

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class FinalDiffCriticTest {
    private val diff = "diff --git a/A.kt b/A.kt\n+fun run() = 1\n"

    @Test
    fun a_concrete_defect_is_returned_as_the_defect() = runBlocking {
        val llm = FinalDiffCritic.Llm { _, _ ->
            FinalDiffCritic.RawReply("""{"verdict":"DEFECT","defect":"Task asks for fun runJob(); diff defines run()."}""", costUsd = 0.001)
        }
        val review = FinalDiffCritic.review("Add fun runJob()", diff, llm)
        assertEquals(FinalDiffCritic.Verdict.DEFECT, review.verdict)
        assertTrue(review.defect.contains("runJob"))
        assertEquals(0.001, review.reply!!.costUsd, 0.0)
    }

    @Test
    fun vague_or_style_feedback_is_ignored() = runBlocking {
        val llm = FinalDiffCritic.Llm { _, _ ->
            FinalDiffCritic.RawReply("""{"verdict":"OK","defect":""}""")
        }
        assertEquals(FinalDiffCritic.Verdict.OK, FinalDiffCritic.review("p", diff, llm).verdict)
        // A DEFECT with no text is not a defect either.
        assertEquals(FinalDiffCritic.Verdict.OK, FinalDiffCritic.parse("""{"verdict":"DEFECT","defect":"  "}""").first)
    }

    @Test
    fun empty_diff_is_skipped_without_a_call() = runBlocking {
        var calls = 0
        val llm = FinalDiffCritic.Llm { _, _ -> calls++; FinalDiffCritic.RawReply("{}") }
        assertEquals(FinalDiffCritic.Verdict.SKIPPED, FinalDiffCritic.review("p", "  \n", llm).verdict)
        assertEquals(0, calls)
    }

    @Test
    fun an_error_is_unavailable_and_never_thrown() = runBlocking {
        val llm = FinalDiffCritic.Llm { _, _ -> throw IOException("critic down") }
        assertEquals(FinalDiffCritic.Verdict.UNAVAILABLE, FinalDiffCritic.review("p", diff, llm).verdict)
    }

    @Test
    fun a_timeout_is_unavailable_and_never_stalls() = runBlocking {
        val llm = FinalDiffCritic.Llm { _, _ ->
            delay(5_000)
            FinalDiffCritic.RawReply("""{"verdict":"DEFECT","defect":"late"}""")
        }
        val review = FinalDiffCritic.review("p", diff, llm, timeoutMs = 50)
        assertEquals(FinalDiffCritic.Verdict.UNAVAILABLE, review.verdict)
    }

    @Test
    fun a_timeout_inside_the_llm_call_is_unavailable_too() = runBlocking {
        val llm = FinalDiffCritic.Llm { _, _ -> kotlinx.coroutines.withTimeout(20) { delay(5_000); FinalDiffCritic.RawReply("{}") } }
        assertEquals(FinalDiffCritic.Verdict.UNAVAILABLE, FinalDiffCritic.review("p", diff, llm).verdict)
    }

    @Test
    fun unparsable_reply_is_unavailable() {
        assertEquals(FinalDiffCritic.Verdict.UNAVAILABLE, FinalDiffCritic.parse("sorry, no json here").first)
    }

    @Test
    fun the_diff_is_capped_at_40k_chars() {
        val big = "+x\n".repeat(30_000)
        val user = FinalDiffCritic.userMessage("task", big)
        assertTrue(user.contains("diff truncated at ${FinalDiffCritic.MAX_DIFF_CHARS} chars"))
        assertFalse(user.length > FinalDiffCritic.MAX_DIFF_CHARS + 2_000)
    }
}
