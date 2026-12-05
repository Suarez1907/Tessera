package com.suarez.coder.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VpsBaseBranchResolverTest {
    @Test
    fun configuredRefWinsWithoutCallingRemote() {
        assertEquals("release", VpsBaseBranchResolver.resolve("release", "", "develop"))
        assertEquals("trunk", VpsBaseBranchResolver.resolve("  ", "trunk", "develop"))
    }

    @Test
    fun blankConfigUsesRemoteDefaultBranchInsteadOfMain() {
        assertEquals("develop", VpsBaseBranchResolver.resolve("", "", "develop"))
        assertEquals("develop", VpsBaseBranchResolver.resolve("   ", " ", " develop "))
    }

    @Test
    fun mainIsOnlyTheLastResort() {
        assertEquals("main", VpsBaseBranchResolver.resolve("", "", null))
        assertEquals("main", VpsBaseBranchResolver.resolve("", "", "   "))
        assertNull(VpsBaseBranchResolver.sanitize("has space"))
        assertNull(VpsBaseBranchResolver.configured("", " "))
    }
}
