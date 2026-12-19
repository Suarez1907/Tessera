package com.suarez.coder.edge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ZeroTokenDecisionRouterTest {
    private val router = ZeroTokenDecisionRouter()

    @Test
    fun `vps prompt routes to VPS_OPS`() {
        val d = router.route("deploy this to the vps and restart nginx with systemctl")
        assertEquals(Route.VPS_OPS, d.route)
        assertTrue(d.confidence in 0.0..1.0)
        assertTrue(d.toolSubset.isNotEmpty())
        assertTrue(d.estimatedCloudTokensSaved >= 0)
    }

    @Test
    fun `complex refactor prompt routes to CODE_COMPLEX`() {
        val d = router.route("please refactor the architecture and migrate the whole project to a new module layout")
        assertEquals(Route.CODE_COMPLEX, d.route)
    }

    @Test
    fun `small bug fix prompt routes to CODE_SMALL`() {
        val d = router.route("fix the typo in the error message, small change")
        assertEquals(Route.CODE_SMALL, d.route)
    }

    @Test
    fun `simple greeting routes to CHAT_SIMPLE`() {
        val d = router.route("hello, thanks!")
        assertEquals(Route.CHAT_SIMPLE, d.route)
    }

    @Test
    fun `blank prompt fails open to AMBIGUOUS with zero savings`() {
        val d = router.route("   ")
        assertEquals(Route.AMBIGUOUS, d.route)
        assertEquals(0.0, d.confidence, 1e-9)
        assertEquals(0, d.estimatedCloudTokensSaved)
        assertTrue(d.matchedSignals.any { it.startsWith("fail-open") })
    }

    @Test
    fun `null prompt fails open`() {
        val d = router.route(null)
        assertEquals(Route.AMBIGUOUS, d.route)
        assertEquals(0, d.estimatedCloudTokensSaved)
    }

    @Test
    fun `disabled flag fails open`() {
        val off = ZeroTokenDecisionRouter(ZeroTokenRouterConfig(enabled = false))
        val d = off.route("deploy to vps now")
        assertEquals(Route.AMBIGUOUS, d.route)
        assertEquals(0.0, d.confidence, 1e-9)
        assertEquals(0, d.estimatedCloudTokensSaved)
    }

    @Test
    fun `unrecognized prompt is AMBIGUOUS with low confidence`() {
        val d = router.route("qwertyuiop zxcvbnm")
        assertEquals(Route.AMBIGUOUS, d.route)
        assertTrue(d.confidence < 0.5)
    }

    @Test
    fun `confidence is clamped to unit interval`() {
        val d = router.route("fix bug error exception crash null\nval x = 1 {}(); ```")
        assertTrue(d.confidence in 0.0..1.0)
    }

    @Test
    fun `routing is deterministic for the same input`() {
        val a = router.route("fix the crash in the parser")
        val b = router.route("fix the crash in the parser")
        assertEquals(a, b)
    }

    @Test
    fun `tool subset differs per route`() {
        val chat = router.route("hello there")
        val vps = router.route("deploy to the vps server")
        assertTrue(chat.toolSubset != vps.toolSubset)
    }
}
