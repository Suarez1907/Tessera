package com.suarez.coder.gardener

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RedTeamStaticScannerTest {
    private val scanner = RedTeamStaticScanner()

    @Test fun secretLeakIsRedacted() {
        val secret = "ghp_" + "A".repeat(24)
        val findings = scanner.scanText("A.kt", "val token = \"$secret\"")
        assertEquals(1, findings.size)
        assertEquals(GardenerCategory.SECRET_LEAK, findings[0].category)
        assertEquals(GardenerSeverity.CRITICAL, findings[0].severity)
        assertTrue(findings[0].evidenceSnippet.contains("***REDACTED***"))
        assertFalse(findings[0].evidenceSnippet.contains(secret))
        assertFalse(findings[0].fingerprint.contains(secret))
    }

    @Test fun assignmentSecretRedactedAndPlaceholderSkipped() {
        val f = scanner.scanText("A.kt", "val apiKey = \"supersecretvalue123\"")
        assertEquals(GardenerCategory.SECRET_LEAK, f.single().category)
        assertFalse(f.single().evidenceSnippet.contains("supersecretvalue123"))
        assertTrue(scanner.scanText("A.kt", "val apiKey = \"your-api-key-here\"").isEmpty())
    }

    @Test fun commandInjectionAndDeserializationAndTls() {
        assertEquals(
            GardenerCategory.COMMAND_INJECTION,
            scanner.scanText("A.kt", "Runtime.getRuntime().exec(cmd)").single().category,
        )
        assertEquals(
            GardenerCategory.COMMAND_INJECTION,
            scanner.scanText("A.kt", "ProcessBuilder(\"sh\", \"-c\", cmd)").single().category,
        )
        assertEquals(
            GardenerCategory.UNSAFE_DESERIALIZATION,
            scanner.scanText("A.kt", "val o = ObjectInputStream(input)").single().category,
        )
        assertEquals(
            GardenerCategory.INSECURE_TLS,
            scanner.scanText("A.kt", "val v = ALLOW_ALL_HOSTNAME_VERIFIER").single().category,
        )
        assertEquals(
            GardenerCategory.INSECURE_TLS,
            scanner.scanText("A.kt", "override fun checkServerTrusted(c: Array<X509Certificate>?, a: String?) {}").single().category,
        )
    }

    @Test fun pathTraversalOnlyForUserControlled() {
        assertEquals(
            GardenerCategory.PATH_TRAVERSAL,
            scanner.scanText("A.kt", "val f = File(userPath)").single().category,
        )
        assertTrue(scanner.scanText("A.kt", "val f = File(\"/tmp/x\")").isEmpty())
    }

    @Test fun hygieneFindingsAndModeFilter() {
        val src = "@Ignore\n// TODO fix this\nif (false) { }"
        val all = scanner.scanText("T.kt", src)
        assertEquals(
            setOf(GardenerCategory.IGNORED_TEST, GardenerCategory.STALE_TODO, GardenerCategory.DEAD_CODE),
            all.map { it.category }.toSet(),
        )
        assertTrue(scanner.scanText("T.kt", src, GardenerRunMode.RED_TEAM_ONLY).isEmpty())
        assertTrue(scanner.scanText("A.kt", "Runtime.getRuntime().exec(x)", GardenerRunMode.REPO_HYGIENE_ONLY).isEmpty())
    }

    @Test fun deterministicFingerprintAndOrdering() {
        val a = scanner.scanText("A.kt", "val apiKey = \"supersecretvalue123\"")
        val b = scanner.scanText("A.kt", "val apiKey = \"supersecretvalue123\"")
        assertEquals(a, b)
        assertEquals(64, a.single().fingerprint.length)
    }

    @Test fun configClamping() {
        val c = GardenerRunConfig(repo = "o/r", maxDraftPrs = 99, maxFindingsPerCategory = 0)
        assertEquals(3, c.maxDraftPrs)
        assertEquals(1, c.maxFindingsPerCategory)
        assertEquals(0, GardenerRunConfig(repo = "o/r", maxDraftPrs = -5).maxDraftPrs)
        assertEquals(50, GardenerRunConfig(repo = "o/r", maxFindingsPerCategory = 500).maxFindingsPerCategory)
    }

    @Test fun scanSkipsBuildAndGitDirs() {
        val root = Files.createTempDirectory("gardener-test").toFile()
        try {
            File(root, "src").mkdirs()
            File(root, "build").mkdirs()
            File(root, ".git").mkdirs()
            File(root, "src/Main.kt").writeText("Runtime.getRuntime().exec(cmd)")
            File(root, "build/Skip.kt").writeText("Runtime.getRuntime().exec(cmd)")
            File(root, ".git/Skip.kt").writeText("Runtime.getRuntime().exec(cmd)")
            File(root, "src/notes.txt").writeText("Runtime.getRuntime().exec(cmd)")
            val findings = scanner.scan(root, GardenerRunConfig(repo = "o/r"))
            assertEquals(1, findings.size)
            assertEquals("src/Main.kt", findings[0].filePath)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun morningBriefGroupsBySeverity() {
        val findings = scanner.scanText("A.kt", "val apiKey = \"supersecretvalue123\"\n// TODO x")
        val report =
            GardenerRunReport(
                runId = "r1",
                repo = "o/r",
                baseBranch = "main",
                mode = GardenerRunMode.FULL_OVERNIGHT,
                startedAtMs = 0,
                finishedAtMs = 1,
                scannedFiles = 1,
                findings = findings,
                newFindingCount = findings.size,
                suppressedDuplicateCount = 0,
                summary = "s",
                morningBriefMarkdown = "",
            )
        val brief = buildMorningBriefMarkdown(report)
        assertTrue(brief.contains("CRITICAL"))
        assertTrue(brief.contains("A.kt:1"))
        assertFalse(brief.contains("supersecretvalue123"))
    }
}
