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
