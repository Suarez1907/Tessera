package com.suarez.coder.prompt

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** P2-3: the tail returns copies, and prefixes are compared on canonical JSON. */
class AppendOnlyTailCanonicalTest {
    @Test
    fun returned_messages_are_copies_so_editing_them_cannot_change_the_prefix() {
        val tail = AppendOnlyTail.of(listOf(JSONObject().put("role", "system").put("content", "sys")))
        tail[0].put("content", "edited by a caller")
        assertEquals("sys", tail[0].getString("content"))
        assertTrue(tail.verify().ok)
    }

    @Test
    fun appended_message_is_a_copy_of_the_caller_object() {
        val tail = AppendOnlyTail.of(listOf(JSONObject().put("role", "system").put("content", "sys")))
        val original = JSONObject().put("role", "user").put("content", "first")
        tail += original
        original.put("content", "mutated after append")
        assertEquals("first", tail[1].getString("content"))
    }

    @Test
    fun prefix_comparison_uses_canonical_json_so_key_order_is_not_a_change() {
        val a = JSONObject().put("role", "system").put("content", "sys")
        val b = JSONObject().put("content", "sys").put("role", "system")
        // Same content with different key order: canonical text matches, so the frozen prefix is not violated.
        val report = PrefixInvariants.verify(listOf(CanonicalJson.write(a)), listOf(b))
        assertTrue(report.ok)
    }

    @Test
    fun a_real_content_change_is_still_reported() {
        val a = JSONObject().put("role", "system").put("content", "sys")
        val b = JSONObject().put("role", "system").put("content", "changed")
        val report = PrefixInvariants.verify(listOf(CanonicalJson.write(a)), listOf(b))
        assertTrue(!report.ok)
    }
}
