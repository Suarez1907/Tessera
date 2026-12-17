package com.suarez.coder.gardener

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RedTeamStaticScannerFalsePositiveTest {
    private val scanner = RedTeamStaticScanner()

    @Test
    fun directoryScanSkipsTestSourcesButKeepsProductionFindings() {
        val root = Files.createTempDirectory("gardener-false-positive").toFile()
        try {
            val prod = File(root, "app/src/main/java/com/example/Prod.kt").apply { parentFile.mkdirs() }
            prod.writeText("Runtime.getRuntime().exec(cmd)")
            val test = File(root, "app/src/test/java/com/example/ProdTest.kt").apply { parentFile.mkdirs() }
            test.writeText("Runtime.getRuntime().exec(cmd)\nval verifier = ALLOW_ALL_HOSTNAME_VERIFIER")
            val androidTest = File(root, "app/src/androidTest/java/com/example/ProdAndroidTest.kt").apply { parentFile.mkdirs() }
            androidTest.writeText("Runtime.getRuntime().exec(cmd)")
            val suffixTest = File(root, "app/src/main/java/com/example/ProdHelperTest.kt")
            suffixTest.writeText("Runtime.getRuntime().exec(cmd)")

            val findings = scanner.scan(root, GardenerRunConfig(repo = "o/r"))

            assertEquals(listOf("app/src/main/java/com/example/Prod.kt"), findings.map { it.filePath }.distinct())
            assertEquals(GardenerCategory.COMMAND_INJECTION, findings.single().category)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun patternMatcherLinesAreNotReportedAsVulnerabilities() {
        val source =
            "if (line.contains(\"ALLOW_ALL_HOSTNAME_VERIFIER\")) return true\n" +
                "val deserializationPattern = Regex(\"ObjectInputStream\")\n" +
                "val commandPattern = line.contains(\"Runtime.getRuntime().exec(\")"

        assertTrue(scanner.scanText("src/Main.kt", source).isEmpty())
    }

    @Test
    fun patternMatcherLineStillReportsRealSecret() {
        val secret = "ghp_" + "C".repeat(24)
        val source = "val token = \"$secret\"; if (line.contains(\"token\")) check()"

        val findings = scanner.scanText("src/Main.kt", source)

        assertEquals(GardenerCategory.SECRET_LEAK, findings.single().category)
        assertTrue(findings.single().evidenceSnippet.contains("***REDACTED***"))
        assertTrue(!findings.single().evidenceSnippet.contains(secret))
    }

    @Test
    fun scannerRuleDefinitionPatternsDoNotPolluteDirectoryReport() {
        val root = Files.createTempDirectory("gardener-rule-definitions").toFile()
        try {
            val rule = File(root, "core/src/main/java/com/suarez/coder/gardener/RedTeamStaticScanner.kt").apply { parentFile.mkdirs() }
            rule.writeText(
                "private fun insecure(line: String) = line.contains(\"ALLOW_ALL_HOSTNAME_VERIFIER\")\n" +
                    "private val command = Regex(\"Runtime.getRuntime().exec(\")",
            )
            val prod = File(root, "app/src/main/java/com/example/Prod.kt").apply { parentFile.mkdirs() }
            prod.writeText("val verifier = ALLOW_ALL_HOSTNAME_VERIFIER")

            val findings = scanner.scan(root, GardenerRunConfig(repo = "o/r"))

            assertEquals(listOf("app/src/main/java/com/example/Prod.kt"), findings.map { it.filePath })
            assertEquals(GardenerCategory.INSECURE_TLS, findings.single().category)
        } finally {
            root.deleteRecursively()
        }
    }
}
