package com.suarez.coder.vps

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolCallLoopGuardNeutralWarningTest {
    @Test
    fun readWarningIsNeutralAndNamesTheStepTheResultWasShown() {
        val msg = ToolCallLoopGuard.readLoopWarning(3)
        assertTrue(msg.contains("3. adımda"))
        assertFalse(msg.contains("write_file"))
        assertFalse(msg.contains("patch_file"))
        assertFalse(msg.contains("run_gradle"))
        assertFalse(msg.contains("tekrar okuma"))
    }

    @Test
    fun warningReferencesTheStepOfTheFirstIdenticalCallNotTheLoopHit() {
        val guard = ToolCallLoopGuard()
        val read = JSONObject().put("path", "A.kt")
        val other = JSONObject().put("path", "B.kt")

        assertNull(guard.check("read_file", read)) // step 1
        assertNull(guard.check("read_file", other)) // step 2
        assertNull(guard.check("rg_search", JSONObject().put("query", "x"))) // step 3
        assertNull(guard.check("read_file", read)) // step 4
        assertEquals(ToolCallLoopGuard.readLoopWarning(1), guard.check("read_file", read)) // step 5
    }
}
