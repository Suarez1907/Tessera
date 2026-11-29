package com.suarez.coder.decision

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.*

class LocalRouterTest {

    @Test
    fun godotCiPipelineRoutesToComplex() {
        val router = LocalRouter

        // Test lowercase variant
        val result1 = router.classify("fix godot ci pipeline fontconfig shell script validation", 0)
        assertNotNull(result1)
        assertEquals(Route.COMPLEX_ARCHITECT, result1.route)

        // Test mixed-case variant
        val result2 = router.classify("Fix Godot CI Pipeline Fontconfig Shell Script Validation", 0)
        assertNotNull(result2)
        assertEquals(Route.COMPLEX_ARCHITECT, result2.route)

        // Test uppercase variant
        val result3 = router.classify("FIX GODOT CI PIPELINE FONTCONFIG SHELL SCRIPT VALIDATION", 0)
        assertNotNull(result3)
        assertEquals(Route.COMPLEX_ARCHITECT, result3.route)
    }
}
