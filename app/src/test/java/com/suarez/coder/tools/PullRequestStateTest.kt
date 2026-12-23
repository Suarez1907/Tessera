package com.suarez.coder.tools

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class PullRequestStateTest {
    private fun state(vararg checks: Triple<String, String, String?>) =
        GitHub.stateOfChecks(
            JSONArray(checks.map { (name, status, end) -> JSONObject().put("name", name).put("status", status).put("conclusion", end ?: JSONObject.NULL) }),
        )

    @Test
    fun allChecksHaveToEndWell() {
        assertEquals("GREEN", state(Triple("test", "completed", "success"), Triple("apk", "completed", "skipped")).ci)
        assertEquals("PENDING", state(Triple("test", "completed", "success"), Triple("app", "in_progress", null)).ci)
        assertEquals("", state().ci)
    }

    @Test
    fun aFailedCheckIsNamedEvenWhileOthersRun() {
        val now = state(Triple("test", "completed", "failure"), Triple("app", "queued", null), Triple("lint", "completed", "cancelled"))
        assertEquals("FAILED", now.ci)
        assertEquals(listOf("test", "lint"), now.failing)
    }
}
