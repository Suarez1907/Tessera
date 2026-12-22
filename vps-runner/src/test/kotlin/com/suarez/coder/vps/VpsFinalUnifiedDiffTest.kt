package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** S3: the diff the final critic reads, against a real git repository. */
class VpsFinalUnifiedDiffTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun git(vararg args: String) {
        val cmd = listOf("git", "-c", "user.name=t", "-c", "user.email=t@example.com", "-c", "commit.gpgsign=false") + args
        val p = ProcessBuilder(cmd).directory(tmp.root).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        assertEquals(out, 0, p.waitFor())
    }

    @Before
    fun setUp() {
        git("init", "-q", "-b", "main")
        File(tmp.root, "A.kt").writeText("fun a() = 1\n")
        git("add", ".")
        git("commit", "-q", "-m", "base")
        git("checkout", "-q", "-b", "feat/x")
    }

    private fun diff(secrets: List<String> = emptyList()) = VpsLocalTools(root = tmp.root).finalUnifiedDiff("main", secrets)

    @Test
    fun no_change_is_blank() {
        assertEquals("", diff())
    }

    @Test
    fun committed_uncommitted_and_new_files_are_all_included() {
        File(tmp.root, "B.kt").writeText("fun committed() = 1\n")
        git("add", ".")
        git("commit", "-q", "-m", "work")
        File(tmp.root, "A.kt").writeText("fun edited() = 2\n")
        File(tmp.root, "pkg/sub").mkdirs()
        File(tmp.root, "pkg/sub/C.kt").writeText("fun untracked() = 3\n")
        val out = diff()
        assertTrue(out, out.contains("+fun committed()"))
        assertTrue(out, out.contains("+fun edited()"))
        assertTrue(out, out.contains("+fun untracked()"))
    }

    @Test
    fun job_secrets_are_redacted() {
        File(tmp.root, "K.kt").writeText("val k = \"job-secret-value-123\"\n")
        assertFalse(diff(listOf("job-secret-value-123")).contains("job-secret-value-123"))
    }
}
