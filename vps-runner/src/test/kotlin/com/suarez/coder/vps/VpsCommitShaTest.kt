package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Test

class VpsCommitShaTest {
    private val fullSha = "0123456789abcdef0123456789abcdef01234567"

    @Test
    fun envValueWinsAndIsShortenedToTwelveChars() {
        val sha = VpsCommitSha.resolveWith(envValue = fullSha) { error("git must not run when the env var is set") }
        assertEquals("0123456789ab", sha)
    }

    @Test
    fun shortEnvValueIsKeptAsIs() {
        assertEquals("abc1234", VpsCommitSha.resolveWith(envValue = " ABC1234 ") { null })
    }

    @Test
    fun invalidEnvValueFallsBackToGit() {
        assertEquals("fedcba9", VpsCommitSha.resolveWith(envValue = "not-a-sha", gitShortHead = { "fedcba9" }))
    }

    @Test
    fun missingEnvAndGitYieldsUnknown() {
        assertEquals(VpsCommitSha.UNKNOWN, VpsCommitSha.resolveWith(envValue = null, gitShortHead = { null }))
    }

    @Test
    fun gitFailureNeverThrows() {
        val sha = VpsCommitSha.resolveWith(envValue = null, gitShortHead = { throw IllegalStateException("git missing") })
        assertEquals(VpsCommitSha.UNKNOWN, sha)
    }

    @Test
    fun liveValueIsNonEmpty() {
        assertEquals(true, VpsCommitSha.value.isNotBlank())
    }
}
