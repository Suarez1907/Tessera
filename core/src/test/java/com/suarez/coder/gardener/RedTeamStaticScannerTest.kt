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

    @Test fun commentOnlyLinesDoNotEmitRedTeamFindings() {
        val secret = "ghp_" + "A".repeat(24)
        val src =
            "// val apiKey = \"supersecretvalue123\" $secret\n" +
                "/* Runtime.getRuntime().exec(cmd) ALLOW_ALL_HOSTNAME_VERIFIER */\n" +
                " * val token = \"$secret\" ObjectInputStream(input)\n" +
                " * checkServerTrusted(c, a) {}"
        val findings = scanner.scanText("A.kt", src)
        assertTrue(findings.none { it.category == GardenerCategory.SECRET_LEAK && it.severity == GardenerSeverity.CRITICAL })
        assertTrue(findings.none { it.category == GardenerCategory.COMMAND_INJECTION })
        assertTrue(findings.none { it.category == GardenerCategory.UNSAFE_DESERIALIZATION })
        assertTrue(findings.none { it.category == GardenerCategory.INSECURE_TLS })
        // Production code on same file still flagged.
        val prod = scanner.scanText("A.kt", "val apiKey = \"supersecretvalue123\" // trailing comment")
        assertEquals(GardenerCategory.SECRET_LEAK, prod.single().category)
    }

    @Test fun scanExcludesTestFixturesAndRuleFilesFromSecretAndTlsButKeepsProduction() {
        val root = Files.createTempDirectory("gardener-fixture").toFile()
        try {
            val secret = "ghp_" + "B".repeat(24)
            val testDir = File(root, "app/src/test/java/com/example").apply { mkdirs() }
            File(testDir, "FakeTokenTest.kt").writeText(
                "val apiKey = \"supersecretvalue123\"\nval t = \"$secret\"\nval v = ALLOW_ALL_HOSTNAME_VERIFIER\nRuntime.getRuntime().exec(cmd)",
            )
            val androidTestDir = File(root, "app/src/androidTest/java/com/example").apply { mkdirs() }
            File(androidTestDir, "FakeTokenTest.kt").writeText("val apiKey = \"supersecretvalue123\"")
            val ruleDir = File(root, "core/src/main/java/com/suarez/coder/gardener").apply { mkdirs() }
            File(ruleDir, "RedTeamStaticScanner.kt").writeText(
                "val apiKey = \"supersecretvalue123\"\nval v = ALLOW_ALL_HOSTNAME_VERIFIER",
            )
            File(ruleDir, "StoreComplianceAuditor.kt").writeText(
                "val apiKey = \"supersecretvalue123\"\nval v = ALLOW_ALL_HOSTNAME_VERIFIER",
            )
            val mainDir = File(root, "app/src/main/java/com/example").apply { mkdirs() }
            File(mainDir, "RealClient.kt").writeText(
                "// val apiKey = \"commentsecret123\"\n" +
                    "val apiKey = \"supersecretvalue123\"\n" +
                    "val v = ALLOW_ALL_HOSTNAME_VERIFIER",
            )
            val findings = scanner.scan(root, GardenerRunConfig(repo = "o/r"))
            // No CRITICAL SECRET_LEAK from test fixtures / rule-definition files.
            assertTrue(
                findings.none {
                    it.category == GardenerCategory.SECRET_LEAK &&
                        (
                            it.filePath.contains("src/test") || it.filePath.contains("src/androidTest") ||
                                it.filePath.endsWith("RedTeamStaticScanner.kt") ||
                                it.filePath.endsWith("StoreComplianceAuditor.kt")
                        )
                },
            )
            assertTrue(
                findings.none {
                    it.category == GardenerCategory.INSECURE_TLS &&
                        (
                            it.filePath.contains("src/test") || it.filePath.endsWith("RedTeamStaticScanner.kt") ||
                                it.filePath.endsWith("StoreComplianceAuditor.kt")
                        )
                },
            )
            // Test source sets are excluded from repository scans entirely.
            assertTrue(
                findings.none {
                    it.filePath.contains("src/test") || it.filePath.contains("src/androidTest") ||
                        it.filePath.endsWith("Test.kt") || it.filePath.endsWith("Test.java")
                },
            )
            // Real production file still triggers CRITICAL SECRET_LEAK and WEAK_TLS (INSECURE_TLS).
            val prod = findings.filter { it.filePath.endsWith("RealClient.kt") }
            assertTrue(prod.any { it.category == GardenerCategory.SECRET_LEAK && it.severity == GardenerSeverity.CRITICAL })
            assertTrue(prod.any { it.category == GardenerCategory.INSECURE_TLS && it.severity == GardenerSeverity.CRITICAL })
            assertEquals(1, prod.count { it.category == GardenerCategory.SECRET_LEAK })
            // Direct scanText behavior intact for unit tests.
            assertEquals(
                GardenerCategory.SECRET_LEAK,
                scanner.scanText("Foo.kt", "val apiKey = \"supersecretvalue123\"").single().category,
            )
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

    @Test fun scanDirectorySkipsTestFixturesByDefaultAndIncludesWhenOptedIn() {
        val root = Files.createTempDirectory("gardener-dir-opt-in").toFile()
        try {
            val secret = "ghp_" + "D".repeat(24)
            val testDir = File(root, "core/src/test/java/com/example").apply { mkdirs() }
            File(testDir, "FixtureTest.kt").writeText(
                "val token = \"$secret\"\n" +
                    "val v = ALLOW_ALL_HOSTNAME_VERIFIER\n" +
                    "val f = File(userPath)\n" +
                    "Runtime.getRuntime().exec(cmd)\n" +
                    "// TODO clean fixture",
            )
            val androidTestDir = File(root, "app/src/androidTest/java/com/example").apply { mkdirs() }
            File(androidTestDir, "UiFixture.kt").writeText("Runtime.getRuntime().exec(cmd)")

            val mainDir = File(root, "core/src/main/java/com/example").apply { mkdirs() }
            File(mainDir, "ProdService.kt").writeText("val f = File(userPath)")

            val config = GardenerRunConfig(repo = "o/r")
            val defaultFindings = scanner.scanDirectory(root, config)
            assertEquals(listOf("core/src/main/java/com/example/ProdService.kt"), defaultFindings.map { it.filePath })
            assertEquals(GardenerCategory.PATH_TRAVERSAL, defaultFindings.single().category)

            val withTests = scanner.scanDirectory(root, config, includeTestFiles = true)
            val testFindings = withTests.filter { it.filePath.contains("src/test/") }
            assertEquals(
                setOf(
                    GardenerCategory.SECRET_LEAK,
                    GardenerCategory.INSECURE_TLS,
                    GardenerCategory.PATH_TRAVERSAL,
                    GardenerCategory.COMMAND_INJECTION,
                    GardenerCategory.STALE_TODO,
                ),
                testFindings.map { it.category }.toSet(),
            )
            assertTrue(withTests.any { it.filePath.contains("src/androidTest/") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun detectorPredicatesAndCanonicalizedPathsDoNotFalsePositive() {
        val detectorSource =
            "if (line.contains(\"TrustAll\")) return true\n" +
                "if (line.contains(\"Runtime.getRuntime().exec(\")) flag()\n" +
                "if (line.contains(\"BEGIN\") && line.contains(\"PRIVATE KEY\")) flag()\n" +
                "val r = Regex(\"ObjectInputStream\")\n" +
                "val p = Pattern.compile(\"ALLOW_ALL_HOSTNAME_VERIFIER\")\n" +
                "val cat = GardenerCategory.STALE_TODO\n" +
                "\"Güvensiz deserialization (ObjectInputStream/readObject)\","
        assertTrue(scanner.scanText("RedTeamStaticScanner.kt", detectorSource).isEmpty())

        val safePaths =
            "val a = File(path).canonicalFile\n" +
                "val b = File(userPath).canonicalPath\n" +
                "val c = File(inputPath).toPath().toRealPath()\n" +
                "val d = File(requestPath).getCanonicalFile()\n" +
                "val e = File(paramPath).getCanonicalPath()"
        assertTrue(scanner.scanText("SafePath.kt", safePaths).isEmpty())

        // Unvalidated File(path) is still caught.
        assertEquals(
            GardenerCategory.PATH_TRAVERSAL,
            scanner.scanText("UnsafePath.kt", "val f = File(path)").single().category,
        )
    }

    @Test fun productionVulnerabilitiesInSrcMainAreStillCaught100Percent() {
        val root = Files.createTempDirectory("gardener-prod-coverage").toFile()
        try {
            val secret = "ghp_" + "E".repeat(24)
            val mainDir = File(root, "core/src/main/java/com/example").apply { mkdirs() }
            File(mainDir, "VulnerableProd.kt").writeText(
                "val token = \"$secret\"\n" +
                    "val verifier = ALLOW_ALL_HOSTNAME_VERIFIER\n" +
                    "Runtime.getRuntime().exec(cmd)\n" +
                    "val o = ObjectInputStream(input)\n" +
                    "val f = File(userPath)\n" +
                    "val safe = File(userPath).canonicalFile",
            )

            val findings = scanner.scanDirectory(root, GardenerRunConfig(repo = "o/r"))
            assertEquals(
                setOf(
                    GardenerCategory.SECRET_LEAK,
                    GardenerCategory.INSECURE_TLS,
                    GardenerCategory.COMMAND_INJECTION,
                    GardenerCategory.UNSAFE_DESERIALIZATION,
                    GardenerCategory.PATH_TRAVERSAL,
                ),
                findings.map { it.category }.toSet(),
            )
            // Only the unvalidated File(userPath) line triggers PATH_TRAVERSAL, not the canonicalized line.
            assertEquals(1, findings.count { it.category == GardenerCategory.PATH_TRAVERSAL })
            assertEquals(5, findings.single { it.category == GardenerCategory.PATH_TRAVERSAL }.lineNumber)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun scannerSourceDoesNotSelfMatchInDirectoryScan() {
        val scannerFile =
            listOf(
                File("src/main/java/com/suarez/coder/gardener/RedTeamStaticScanner.kt"),
                File("core/src/main/java/com/suarez/coder/gardener/RedTeamStaticScanner.kt"),
            ).firstOrNull { it.isFile }
        assertTrue("Expected RedTeamStaticScanner.kt to exist", scannerFile != null)
        val findings = scanner.scanText("RedTeamStaticScanner.kt", scannerFile!!.readText(Charsets.UTF_8))
        assertTrue("Expected no self-matches in RedTeamStaticScanner.kt, got: $findings", findings.isEmpty())
    }
}
