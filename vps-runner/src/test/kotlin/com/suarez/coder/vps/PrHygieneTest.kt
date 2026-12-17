package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrHygieneTest {
    @Test
    fun title_is_single_line_and_at_most_72_chars() {
        val raw =
            """
            Prompt:
            Please implement a very long multi-line request that would otherwise
            become a huge PR title with boilerplate from the original user prompt.
            """.trimIndent()
        val title = PrHygiene.sanitizeTitle(raw)
        assertFalse(title.contains('\n'))
        assertTrue(title.length <= 72)
        assertFalse(title.startsWith("Prompt:", ignoreCase = true))
    }

    @Test
    fun explicit_feature_or_fix_line_wins_over_resume_boilerplate() {
        assertEquals(
            "feat: add automatic build-root detection",
            PrHygiene.sanitizeTitle("RESUME previous attempt\nFEATURE: add automatic build-root detection"),
        )
        assertEquals(
            "fix: prevent verifier loop",
            PrHygiene.sanitizeTitle("(fifth resume of same job)\nFIX: prevent verifier loop"),
        )
    }

    @Test
    fun boilerplate_uses_clean_branch_fallback() {
        val title =
            PrHygiene.sanitizeTitle(
                "FINISH the prior work now\nSHELL RULES: never stop",
                branchName = "feat/build-root-detection",
            )
        assertEquals("feat: build root detection", title)
        assertFalse(title.contains("FINISH"))
        assertFalse(title.contains("SHELL RULES"))
    }

    @Test
    fun repo_and_shell_boilerplate_never_leaks_without_branch() {
        for (prompt in listOf("RETRY everything", "Your repo is a monorepo", "SHELL RULES: use bash")) {
            val title = PrHygiene.sanitizeTitle(prompt)
            assertEquals("feat(vps): apply requested changes", title)
        }
    }

    @Test
    fun excludes_temporary_tool_artifacts_from_staging() {
        assertTrue(PrHygiene.shouldExcludeFromStaging("pr-body.md"))
        assertTrue(PrHygiene.shouldExcludeFromStaging("docs/pr-body.md"))
        assertTrue(PrHygiene.shouldExcludeFromStaging(".local/state/gh/pr.json"))
        assertTrue(PrHygiene.shouldExcludeFromStaging("scratch.tmp"))
        assertTrue(PrHygiene.shouldExcludeFromStaging(".tessera-tmp-abc"))
        assertTrue(PrHygiene.shouldExcludeFromStaging("out/.tessera-tmp/x"))
        assertFalse(PrHygiene.shouldExcludeFromStaging("Hello.kt"))
        assertFalse(PrHygiene.shouldExcludeFromStaging("src/main/kotlin/App.kt"))
    }

    @Test
    fun extra_unstage_args_are_only_artifacts() {
        val extra =
            PrHygiene.extraUnstageArgs(
                listOf("Hello.kt", "pr-body.md", "notes.tmp", "src/Ok.kt"),
            )
        assertEquals(listOf("pr-body.md", "notes.tmp"), extra)
    }
}
