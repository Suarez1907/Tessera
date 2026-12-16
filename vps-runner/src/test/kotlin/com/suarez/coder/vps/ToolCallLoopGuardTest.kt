package com.suarez.coder.vps

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolCallLoopGuardTest {
    @Test
    fun thirdIdenticalReadIsBlockedWithDeterministicWarning() {
        val guard = ToolCallLoopGuard()
        val args = JSONObject().put("path", "src/A.kt").put("start_line", 10).put("end_line", 20)

        assertNull(guard.check("read_file", args))
        assertNull(guard.check("read_file", args))
        assertEquals(ToolCallLoopGuard.READ_LOOP_BREAKER_WARNING, guard.check("read_file", args))
        assertEquals(ToolCallLoopGuard.READ_LOOP_BREAKER_WARNING, guard.check("read_file", args))
    }

    @Test
    fun readNormalizationTreatsPathSpellingAndJsonKeyOrderAsIdentical() {
        val guard = ToolCallLoopGuard()
        val first = JSONObject().put("path", "./src/A.kt").put("start_line", 1).put("end_line", 40)
        val second = JSONObject().put("end_line", 40).put("start_line", 1).put("path", "src/A.kt")

        assertNull(guard.check("read_file", first))
        assertNull(guard.check("read_file", second))
        assertEquals(ToolCallLoopGuard.READ_LOOP_BREAKER_WARNING, guard.check("read_file", first))
    }

    @Test
    fun differentRangesAndInterleavedCallsHaveIndependentCounts() {
        val guard = ToolCallLoopGuard()
        val first = JSONObject().put("path", "A.kt").put("start_line", 1).put("end_line", 10)
        val second = JSONObject().put("path", "A.kt").put("start_line", 11).put("end_line", 20)

        assertNull(guard.check("read_file", first))
        assertNull(guard.check("read_file", second))
        assertNull(guard.check("read_file", first))
        assertNull(guard.check("read_file", second))
        assertEquals(ToolCallLoopGuard.READ_LOOP_BREAKER_WARNING, guard.check("read_file", first))
        assertEquals(ToolCallLoopGuard.READ_LOOP_BREAKER_WARNING, guard.check("read_file", second))
    }

    @Test
    fun genericToolWarningTellsWorkerToChangeAction() {
        val guard = ToolCallLoopGuard()
        val args = JSONObject().put("command", "git status")

        assertNull(guard.check("run_shell", args))
        assertNull(guard.check("run_shell", args))
        val warning = guard.check("run_shell", args)
        assertTrue(warning!!.contains("LOOP-BREAKER:run_shell"))
        assertTrue(warning.contains("Stop repeating"))
        assertTrue(warning.contains("different action"))
    }

    @Test
    fun fileMutationRearmsReadsButDoesNotHideShellLoops() {
        val guard = ToolCallLoopGuard()
        val read = JSONObject().put("path", "A.kt")
        val shell = JSONObject().put("command", "git status")
        repeat(2) {
            assertNull(guard.check("read_file", read))
            assertNull(guard.check("run_shell", shell))
        }

        guard.onFilesChanged()

        assertNull(guard.check("read_file", read))
        assertTrue(guard.check("run_shell", shell)!!.contains("LOOP-BREAKER"))
    }
}
