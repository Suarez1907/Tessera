package com.suarez.coder.evolution

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfRepoNameTest {
    @Test
    fun currentAndPreviousNamesAreTheAppsOwnRepo() {
        assertEquals("Suarez1907/Tessera", EvolutionGuard.SELF_REPO)
        assertTrue(EvolutionGuard.isSelfRepo("Suarez1907/Tessera"))
        assertTrue(EvolutionGuard.isSelfRepo("suarez1907/coder"))
        assertTrue(EvolutionGuard.isSelfRepo(" https://github.com/Suarez1907/Tessera.git "))
    }

    @Test
    fun otherReposAreNotTheAppsOwn() {
        assertFalse(EvolutionGuard.isSelfRepo(""))
        assertFalse(EvolutionGuard.isSelfRepo(null))
        assertFalse(EvolutionGuard.isSelfRepo("Suarez1907/dino"))
        assertFalse(EvolutionGuard.isSelfRepo("someone/Tessera"))
    }

    @Test
    fun oldNameStillPinsTheEvolutionBaseBranch() {
        assertEquals(
            EvolutionPrPublisher.DEFAULT_TARGET_BRANCH,
            EvolutionPrPublisher.resolveTargetBaseBranch("Suarez1907/coder", "master"),
        )
    }
}
