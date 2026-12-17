package com.suarez.coder.vps

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RepoRulesLoaderTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun missingRulesAreNonFatalAndEmpty() {
        assertEquals("", RepoRulesLoader.load(tmp.newFolder("empty")))
    }

    @Test
    fun loadsRulesInDocumentedPriorityOrder() {
        val repo = tmp.newFolder("repo")
        File(repo, "CLAUDE.md").writeText("claude rule")
        File(repo, "TESSERA.md").writeText("tessera rule")
        File(repo, "AGENTS.md").writeText("agents rule")

        val block = RepoRulesLoader.load(repo)
        assertTrue(block.startsWith("[REPO_RULES]"))
        assertTrue(block.indexOf("AGENTS.md") < block.indexOf("TESSERA.md"))
        assertTrue(block.indexOf("TESSERA.md") < block.indexOf("CLAUDE.md"))
        assertTrue(block.contains("agents rule"))
        assertTrue(block.contains("tessera rule"))
        assertTrue(block.contains("claude rule"))
    }

    @Test
    fun totalContextIsBoundedToEightThousandChars() {
        val repo = tmp.newFolder("large")
        File(repo, "AGENTS.md").writeText("a".repeat(10_000))
        File(repo, "TESSERA.md").writeText("b".repeat(10_000))

        val block = RepoRulesLoader.load(repo)
        assertTrue(block.length <= 8_000)
        assertTrue(block.startsWith("[REPO_RULES]"))
        assertFalse(block.contains("TESSERA.md"))
    }
}
