package com.suarez.coder.council

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CouncilEvidenceLoaderTest {
    private class FakeFetcher(
        val files: Map<String, String>,
        val failRepo: String? = null,
    ) : CouncilSourceFetcher {
        val reads = ArrayList<List<String>>()

        override suspend fun listFiles(
            repo: String,
            ref: String?,
        ): List<Pair<String, Long>> {
            if (repo == failRepo) error("404")
            return files.map { it.key to it.value.length.toLong() } + ("app/logo.png" to 10L) + ("build/gen/X.kt" to 5L)
        }

        override suspend fun readFiles(
            repo: String,
            ref: String?,
            paths: List<String>,
        ): Map<String, String?> {
            reads += paths
            return paths.associateWith { files[it] }
        }

        override suspend fun pullRequest(
            repo: String,
            number: Int,
        ): Pair<String?, String> = "feat/x" to "--- a/core/A.kt\n+++ b/core/A.kt\n+val a = 2"

        override suspend fun pullRequestFiles(
            repo: String,
            number: Int,
        ): List<String> = listOf("core/A.kt")
    }

    @Test
    fun parsesSourceLinesAndLinksAndKeepsTheTopic() {
        val (topic, sources) =
            CouncilEvidenceLoader.parse(
                """
                Bu paketi incele
                kaynak: github Suarez1907/Tessera@main core/src
                https://github.com/Suarez1907/Tessera/pull/347
                https://github.com/Suarez1907/Tessera/tree/main/bench
                https://github.com/Suarez1907/Tessera/blob/dev/README.md
                kaynak: pr Suarez1907/Tessera#12
                """.trimIndent(),
            )
        assertEquals("Bu paketi incele", topic)
        assertEquals(
            listOf(
                CouncilSource.Repo("Suarez1907/Tessera", "main", "core/src"),
                CouncilSource.PullRequest("Suarez1907/Tessera", 347),
                CouncilSource.Repo("Suarez1907/Tessera", "main", "bench"),
                CouncilSource.Repo("Suarez1907/Tessera", "dev", "README.md"),
                CouncilSource.PullRequest("Suarez1907/Tessera", 12),
            ),
            sources,
        )
    }

    @Test
    fun plainMessageHasNoSources() {
        val (topic, sources) = CouncilEvidenceLoader.parse("Fiyatı nasıl konumlandıralım?\nhttps://example.com/x")
        assertTrue(sources.isEmpty())
        assertTrue(topic.contains("example.com"))
    }

    @Test
    fun loadsWholeFolderWithoutBinariesOrGeneratedFiles() =
        runBlocking {
            val big = "x".repeat(900_000)
            val f = FakeFetcher(mapOf("core/A.kt" to "val a = 1", "core/Big.kt" to big, "docs/N.md" to "# n"))
            val load = CouncilEvidenceLoader.load("İncele\nkaynak: github o/r core", f)
            val paths = load.pack!!.docs.map { it.path }
            assertEquals(listOf("o/r/core/A.kt", "o/r/core/Big.kt"), paths)
            assertEquals(big, load.pack!!.docs[1].content)
            assertEquals("İncele", load.topic)
        }

    @Test
    fun pullRequestGivesDiffAndChangedFiles() =
        runBlocking {
            val f = FakeFetcher(mapOf("core/A.kt" to "val a = 2"))
            val load = CouncilEvidenceLoader.load("https://github.com/o/r/pull/5", f)
            val paths = load.pack!!.docs.map { it.path }
            assertEquals(listOf("o/r#5/diff.patch", "o/r#5/core/A.kt"), paths)
            assertEquals(CouncilEvidenceLoader.DEFAULT_TOPIC, load.topic)
        }

    @Test
    fun aFailingSourceIsReportedAndOthersStillLoad() =
        runBlocking {
            val f = FakeFetcher(mapOf("core/A.kt" to "a"), failRepo = "bad/repo")
            val load = CouncilEvidenceLoader.load("kaynak: github bad/repo\nkaynak: github o/r", f, listOf("not.txt" to "ek"))
            assertEquals(1, load.failures.size)
            assertTrue(load.failures[0].startsWith("bad/repo"))
            assertTrue(load.pack!!.docs.any { it.path == "ek/not.txt" })
            assertTrue(load.pack!!.docs.any { it.path == "o/r/core/A.kt" })
        }

    @Test
    fun noSourcesAndNoAttachmentsMeansNoPack() =
        runBlocking {
            val load = CouncilEvidenceLoader.load("Sadece soru", null)
            assertNull(load.pack)
            assertFalse(load.topic.isBlank())
        }

    @Test
    fun missingGitHubIsAFailureNotACrash() =
        runBlocking {
            val load = CouncilEvidenceLoader.load("kaynak: github o/r", null)
            assertNull(load.pack)
            assertEquals(1, load.failures.size)
        }
}
