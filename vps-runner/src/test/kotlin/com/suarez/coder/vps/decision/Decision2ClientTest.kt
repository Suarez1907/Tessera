package com.suarez.coder.vps.decision

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class Decision2ClientTest {
    private class RecordingTransport(
        private val respond: (String) -> Decision2HttpResponse,
    ) : Decision2Transport {
        val calls = AtomicInteger(0)
        var lastKey: String? = null
        var lastBody: String? = null

        override fun post(
            apiKey: String,
            body: String,
        ): Decision2HttpResponse {
            calls.incrementAndGet()
            lastKey = apiKey
            lastBody = body
            return respond(body)
        }
    }

    private val key = "test-key-123"
    private val enabledConfig = Decision2Config(enabled = true, apiKey = key)

    private val questions =
        listOf(
            BooleanQuestion("needs_plan", "Does the task need a plan?"),
            ChoiceQuestion("tier", "Which tier fits?", mapOf("SIMPLE_FIX" to "small", "COMPLEX_ARCH" to "large")),
            ScoreQuestion("rel", "How related is the skill?", listOf("none", "some", "strong")),
        )

    private val okBody =
        """
        {"answers":{
          "needs_plan":{"type":"noul","noul":0.9,"confidence":0.9},
          "tier":{"type":"choice","choice":"SIMPLE_FIX","confidence":0.8},
          "rel":{"type":"score","score":1.5,"confidence":0.7}},
         "usage":{"total_input_tokens":120},"model":"gemini-decision-2"}
        """.trimIndent()

    private fun ok(body: String = okBody) = Decision2HttpResponse(200, body)

    // --- configuration --------------------------------------------------------------------------------------

    @Test
    fun the_flag_is_off_by_default_and_no_key_is_needed_to_read_the_config() {
        val config = Decision2Config.fromEnv { null }
        assertFalse(config.enabled)
        assertFalse(config.configured)
        assertEquals(Decision2Config.DEFAULT_MODEL, config.model)
        assertEquals(5_000L, config.timeoutMs)
    }

    @Test
    fun the_flag_accepts_common_true_spellings_and_rejects_other_values() {
        for (value in listOf("true", " TRUE ", "1", "yes", "On")) {
            assertTrue(value, Decision2Config.fromEnv { if (it == "TESSERA_DECISION2_ENABLED") value else null }.enabled)
        }
        for (value in listOf("maybe", "0", "false", "")) {
            assertFalse(value, Decision2Config.fromEnv { if (it == "TESSERA_DECISION2_ENABLED") value else null }.enabled)
        }
    }

    @Test
    fun the_decision2_key_wins_over_the_shared_gemini_key() {
        val env = mapOf("GEMINI_API_KEY" to "shared", "GEMINI_DECISION2_API_KEY" to "primary")
        assertEquals("primary", Decision2Config.fromEnv { env[it] }.apiKey)
        assertEquals("shared", Decision2Config.fromEnv { mapOf("GEMINI_API_KEY" to "shared")[it] }.apiKey)
    }

    @Test
    fun the_config_never_prints_the_key() {
        assertFalse(enabledConfig.toString().contains(key))
    }

    @Test
    fun a_bad_price_or_model_falls_back_to_the_safe_values() {
        val env = mapOf("TESSERA_DECISION2_USD_PER_MTOK" to "-3", "TESSERA_DECISION2_MODEL" to "  ")
        val config = Decision2Config.fromEnv { env[it] }
        assertEquals(0.0, config.usdPerMillionInputTokens, 0.0)
        assertEquals(Decision2Config.DEFAULT_MODEL, config.model)
    }

    // --- feature flag and fallback --------------------------------------------------------------------------

    @Test
    fun a_disabled_client_never_calls_the_api_and_reports_a_fallback() = runBlocking {
        val transport = RecordingTransport { ok() }
        val client = Decision2Client(Decision2Config(enabled = false, apiKey = key), transport)

        val result = client.decide("fix the typo", questions)

        assertEquals(Decision2Result.Unavailable("disabled"), result)
        assertEquals(0, transport.calls.get())
        val snap = client.telemetry.snapshot()
        assertEquals(0L, snap.calls)
        assertEquals(1L, snap.fallbackCalls)
    }

    @Test
    fun an_enabled_client_without_a_key_falls_back_and_never_calls_the_api() = runBlocking {
        val transport = RecordingTransport { ok() }
        val client = Decision2Client(Decision2Config(enabled = true, apiKey = "  "), transport)

        assertEquals(Decision2Result.Unavailable("unconfigured"), client.decide("fix the typo", questions))
        assertEquals(0, transport.calls.get())
        assertEquals(1L, client.telemetry.snapshot().fallbackCalls)
    }

    @Test
    fun a_blank_input_is_not_sent() = runBlocking {
        val transport = RecordingTransport { ok() }
        val client = Decision2Client(enabledConfig, transport)

        assertEquals(Decision2Result.Unavailable("empty_input"), client.decide("   ", questions))
        assertEquals(0, transport.calls.get())
    }

    // --- successful calls -----------------------------------------------------------------------------------

    @Test
    fun an_enabled_client_sends_one_request_and_reads_every_answer_type() = runBlocking {
        val transport = RecordingTransport { ok() }
        val client = Decision2Client(enabledConfig, transport)

        val result = client.decide("Add a retry to the HTTP client", questions)

        assertTrue(result is Decision2Result.Answered)
        result as Decision2Result.Answered
        assertEquals(key, transport.lastKey)
        val needsPlan = result.answers["needs_plan"] as BooleanAnswer
        assertTrue(needsPlan.yes)
        assertEquals(0.9, needsPlan.yesProbability, 1e-9)
        assertEquals("SIMPLE_FIX", (result.answers["tier"] as ChoiceAnswer).choice)
        val rel = result.answers["rel"] as ScoreAnswer
        assertEquals(0.75, rel.normalized, 1e-9)
        assertEquals(120L, result.inputTokens)
        assertEquals(0.0, result.costUsd, 0.0)

        val snap = client.telemetry.snapshot()
        assertEquals(1L, snap.calls)
        assertEquals(1L, snap.freeTierCalls)
        assertEquals(0L, snap.fallbackCalls)
    }

    @Test
    fun the_request_body_has_the_model_the_input_and_the_question_types() = runBlocking {
        val transport = RecordingTransport { ok() }
        Decision2Client(enabledConfig, transport).decide("Add a retry", questions)

        val body = JSONObject(transport.lastBody!!)
        assertEquals("gemini-decision-2", body.getString("model"))
        assertEquals("Add a retry", body.getString("input"))
        val qs = body.getJSONObject("questions")
        assertEquals("noul", qs.getJSONObject("needs_plan").getString("type"))
        assertEquals("choice", qs.getJSONObject("tier").getString("type"))
        assertEquals("score", qs.getJSONObject("rel").getString("type"))
        assertEquals(3, qs.getJSONObject("rel").getJSONArray("criteria").length())
    }

    @Test
    fun a_long_input_is_cut_to_the_request_limit() = runBlocking {
        val transport = RecordingTransport { ok() }
        Decision2Client(enabledConfig, transport).decide("a".repeat(20_000), questions)

        val sent = JSONObject(transport.lastBody!!).getString("input")
        assertEquals(Decision2Client.MAX_INPUT_CHARS, sent.length)
    }

    @Test
    fun a_missing_usage_field_estimates_tokens_and_bills_by_the_configured_price() = runBlocking {
        val body = """{"answers":{"needs_plan":{"noul":0.2},"tier":{"choice":"COMPLEX_ARCH","confidence":0.9},"rel":{"score":0}}}"""
        val config = enabledConfig.copy(usdPerMillionInputTokens = 2.0)
        val client = Decision2Client(config, RecordingTransport { ok(body) })

        val result = client.decide("x".repeat(400), questions) as Decision2Result.Answered

        assertEquals(100L, result.inputTokens)
        assertEquals(100 * 2.0 / 1_000_000.0, result.costUsd, 1e-12)
        val snap = client.telemetry.snapshot()
        assertEquals(0L, snap.freeTierCalls)
        assertEquals(100 * 2.0 / 1_000_000.0, snap.estimatedCostUsd, 1e-12)
    }

    // --- failures always fall back, with a fixed label ------------------------------------------------------

    @Test
    fun http_failures_map_to_fixed_labels() = runBlocking {
        for ((code, label) in listOf(429 to "rate_limited", 404 to "http_404", 500 to "http_500")) {
            val client = Decision2Client(enabledConfig, RecordingTransport { Decision2HttpResponse(code, "body") })
            assertEquals(label, (client.decide("task", questions) as Decision2Result.Unavailable).reason)
        }
    }

    @Test
    fun a_provider_error_body_containing_the_key_never_reaches_the_reason() = runBlocking {
        val leaky = """{"error":{"message":"invalid key $key"}}"""
        val client = Decision2Client(enabledConfig, RecordingTransport { Decision2HttpResponse(403, leaky) })

        val reason = (client.decide("task", questions) as Decision2Result.Unavailable).reason

        assertEquals("http_403", reason)
        assertFalse(reason.contains(key))
    }

    @Test
    fun a_network_failure_and_an_unexpected_exception_both_fall_back() = runBlocking {
        val io = Decision2Client(enabledConfig, Decision2Transport { _, _ -> throw IOException("connection reset") })
        assertEquals("network", (io.decide("task", questions) as Decision2Result.Unavailable).reason)

        val other = Decision2Client(enabledConfig, Decision2Transport { _, _ -> throw IllegalStateException("boom") })
        assertEquals("transport", (other.decide("task", questions) as Decision2Result.Unavailable).reason)
    }

    @Test
    fun a_call_that_outlives_its_timeout_returns_a_timeout_fallback() = runBlocking {
        val slow = Decision2Transport { _, _ ->
            Thread.sleep(2_000)
            Decision2HttpResponse(200, okBody)
        }
        val client = Decision2Client(enabledConfig.copy(timeoutMs = 50), slow)

        val started = System.nanoTime()
        val result = client.decide("task", questions)

        assertEquals(Decision2Result.Unavailable("timeout"), result)
        assertTrue("returned in ${(System.nanoTime() - started) / 1_000_000} ms", (System.nanoTime() - started) < 1_500_000_000L)
    }

    @Test
    fun a_response_missing_one_answer_is_unavailable_as_a_whole() = runBlocking {
        val partial = """{"answers":{"needs_plan":{"noul":0.9},"tier":{"choice":"SIMPLE_FIX"}}}"""
        val client = Decision2Client(enabledConfig, RecordingTransport { ok(partial) })

        assertEquals("incomplete", (client.decide("task", questions) as Decision2Result.Unavailable).reason)
    }

    @Test
    fun a_malformed_or_out_of_range_answer_is_a_parse_error() = runBlocking {
        val bodies =
            listOf(
                "not json",
                """{"no_answers":true}""",
                """{"answers":{"needs_plan":{"noul":1.7},"tier":{"choice":"SIMPLE_FIX"},"rel":{"score":1}}}""",
                """{"answers":{"needs_plan":{"noul":0.5},"tier":{"choice":"UNKNOWN_TIER"},"rel":{"score":1}}}""",
                """{"answers":{"needs_plan":{},"tier":{"choice":"SIMPLE_FIX"},"rel":{"score":1}}}""",
                """{"answers":{"needs_plan":{"noul":0.5},"tier":{"choice":"SIMPLE_FIX","confidence":"bad"},"rel":{"score":1}}}""",
                """{"answers":{"needs_plan":{"noul":0.5},"tier":{"choice":"SIMPLE_FIX","confidence":1.1},"rel":{"score":1}}}""",
                """{"answers":{"needs_plan":{"noul":0.5},"tier":{"choice":"SIMPLE_FIX"},"rel":{"score":-1}}}""",
                """{"answers":{"needs_plan":{"noul":0.5},"tier":{"choice":"SIMPLE_FIX"},"rel":{"score":3}}}""",
            )
        for (body in bodies) {
            val client = Decision2Client(enabledConfig, RecordingTransport { ok(body) })
            assertEquals(body, "parse_error", (client.decide("task", questions) as Decision2Result.Unavailable).reason)
        }
    }

    @Test
    fun question_keys_and_shapes_are_checked_when_built() {
        val bad = runCatching { BooleanQuestion("bad key", "x") }
        assertTrue(bad.isFailure)
        assertTrue(runCatching { ChoiceQuestion("ok", "x", mapOf("ONLY" to "one")) }.isFailure)
        assertTrue(runCatching { ScoreQuestion("ok", "x", listOf("single")) }.isFailure)
        assertNotNull(ScoreQuestion("ok-1_2", "x", listOf("low", "high")))
    }

    @Test
    fun duplicate_question_keys_are_rejected() {
        try {
            runBlocking {
                Decision2Client(enabledConfig, RecordingTransport { ok() })
                    .decide("task", listOf(BooleanQuestion("same", "a"), BooleanQuestion("same", "b")))
            }
            fail("duplicate keys must be rejected")
        } catch (e: IllegalArgumentException) {
            assertEquals("question keys must be unique", e.message)
        }
    }
}
