package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    private fun run(dir: java.io.File, vararg args: String): String {
        val p = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t") + args.toList())
            .directory(dir)
            .redirectErrorStream(true)
            .start()
        val out = p.inputStream.bufferedReader().use { it.readText() }.trim()
        check(p.waitFor() == 0) { "git ${args.joinToString(" ")} failed: $out" }
        return out
    }

    @Test
    fun gitLookupReturnsShortHeadOfARealRepo() {
        val dir = kotlin.io.path.createTempDirectory("commit-sha").toFile()
        try {
            run(dir, "init", "-q")
            java.io.File(dir, "a.txt").writeText("x")
            run(dir, "add", "a.txt")
            run(dir, "commit", "-q", "-m", "init")
            val expected = run(dir, "rev-parse", "--short", "HEAD")

            assertEquals(expected, VpsCommitSha.gitShortHead(dir))
            assertEquals(expected, VpsCommitSha.resolveWith(envValue = null) { VpsCommitSha.gitShortHead(dir) })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun gitLookupInANonRepoFallsBackToUnknown() {
        val dir = kotlin.io.path.createTempDirectory("not-a-repo").toFile()
        try {
            assertNull(VpsCommitSha.gitShortHead(dir))
            assertEquals(VpsCommitSha.UNKNOWN, VpsCommitSha.resolveWith(envValue = null) { VpsCommitSha.gitShortHead(dir) })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun gitLookupInAMissingDirectoryFallsBackToUnknown() {
        val missing = java.io.File(kotlin.io.path.createTempDirectory("gone").toFile(), "missing")
        assertNull(VpsCommitSha.gitShortHead(missing))
    }
}
