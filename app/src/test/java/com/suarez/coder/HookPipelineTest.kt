package com.suarez.coder

import com.suarez.coder.agent.HookEvent
import com.suarez.coder.agent.HookPipeline
import com.suarez.coder.agent.HookVerdict
import com.suarez.coder.agent.InterceptionHook
import com.suarez.coder.agent.NotificationHook
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HookPipelineTest {

    private fun event(name: String = "test") = HookEvent(name)

    @Test
    fun notificationHookThrowingDoesNotBreakLoop() {
        var count = 0
        val throwing = NotificationHook { throw RuntimeException("boom") }
        val counting = NotificationHook { count++ }
        val pipeline = HookPipeline(notifications = listOf(throwing, counting))

        pipeline.notify(event())

        assertEquals(1, count)
    }

    @Test
    fun notifyReturnsErrorRecords() {
        val throwing = NotificationHook { throw RuntimeException("boom") }
        val pipeline = HookPipeline(notifications = listOf(throwing))

        val errors = pipeline.notify(event())

        assertEquals(1, errors.size)
        assertTrue(errors[0].startsWith("0: "))
        assertTrue(errors[0].contains("boom"))
    }

    @Test
    fun interceptFollowsPriorityOrder() {
        val order = mutableListOf<String>()
        val low = InterceptionHook { order.add("low"); HookVerdict.Allow }
        val high = InterceptionHook { order.add("high"); HookVerdict.Allow }
        val pipeline = HookPipeline(
            interceptions = listOf(100 to low, 10 to high),
        )

        val verdict = pipeline.intercept(event())

        assertEquals(HookVerdict.Allow, verdict)
        assertEquals(listOf("high", "low"), order)
    }

    @Test
    fun firstRejectStopsSubsequentHooks() {
        var secondRan = false
        val rejecting = InterceptionHook { HookVerdict.Reject("no", "rule1") }
        val second = InterceptionHook { secondRan = true; HookVerdict.Allow }
        val pipeline = HookPipeline(interceptions = listOf(10 to rejecting, 20 to second))

        val verdict = pipeline.intercept(event())

        assertTrue(verdict is HookVerdict.Reject)
        assertEquals("no", (verdict as HookVerdict.Reject).reason)
        assertFalse(secondRan)
    }

    @Test
    fun interceptorExceptionFailsClosed() {
        val throwing = InterceptionHook { throw RuntimeException("kaboom") }
        val pipeline = HookPipeline(interceptions = listOf(10 to throwing))

        val verdict = pipeline.intercept(event())

        assertTrue(verdict is HookVerdict.Reject)
        assertTrue((verdict as HookVerdict.Reject).reason.contains("hook hatası"))
    }

    @Test
    fun emptyPipelineAllows() {
        val pipeline = HookPipeline()

        assertEquals(HookVerdict.Allow, pipeline.intercept(event()))
        assertTrue(pipeline.notify(event()).isEmpty())
    }
}
