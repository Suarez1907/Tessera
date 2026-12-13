package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rocket speedup: Gradle --parallel, Gitleaks removed-line filter,
 * concurrent security/lint gate, and read-only batching bounds.
 */
class VpsRocketSpeedupTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun fixtureSecret(): String = "ghp_" + "ZZ99aa" + "LeakGate" + "0123456789"

    @Test
    fun buildGradleCommand_parallel_added_once_and_noParallel_respected() {
        val added = VpsLocalTools.buildGradleCommand(":vps-runner:test")
        assertEquals(1, added.count { it == "--parallel" })
        assertEquals(1, added.count { it == "--build-cache" })
        assertFalse(added.contains("--no-daemon"))

        val already = VpsLocalTools.buildGradleCommand(":vps-runner:test --parallel")
        assertEquals(1, already.count { it == "--parallel" })

        val alreadyExtra = VpsLocalTools.buildGradleCommand(":vps-runner:test", listOf("--parallel"))
        assertEquals(1, alreadyExtra.count { it == "--parallel" })

        val noParallel = VpsLocalTools.buildGradleCommand(":vps-runner:test --no-parallel")
        assertFalse(noParallel.contains("--parallel"))
        assertTrue(noParallel.contains("--no-parallel"))

        val noParallelExtra = VpsLocalTools.buildGradleCommand(":vps-runner:test", listOf("--no-parallel"))
        assertFalse(noParallelExtra.contains("--parallel"))
    }

    @Test
    fun filterDiffAddedLinesOnly_dropsRemovedSecret_keepsAddedSecretAndHeaders() {
        val secret = fixtureSecret()
        val removedOnly =
            """
            diff --git a/src/Cfg.kt b/src/Cfg.kt
            --- a/src/Cfg.kt
            +++ b/src/Cfg.kt
            @@ -1,2 +1,2 @@
            -val token = "$secret"
            +val token = "cleared"
             val other = 1
            """.trimIndent()
        val filtered = VpsLocalTools.filterDiffAddedLinesOnly(removedOnly)
        assertFalse("removed secret must not survive filter", filtered.contains(secret))
        assertTrue(filtered.contains("diff --git"))
        assertTrue(filtered.contains("+++ b/src/Cfg.kt"))
        assertTrue(filtered.contains("@@"))
        assertTrue(filtered.contains("+val token = \"cleared\""))
        assertFalse(filtered.contains("--- a/src/Cfg.kt"))

        val addedSecret =
            """
            diff --git a/src/Cfg.kt b/src/Cfg.kt
            --- a/src/Cfg.kt
            +++ b/src/Cfg.kt
            @@ -1 +1,2 @@
             val other = 1
            +val token = "$secret"
            """.trimIndent()
        val filteredAdded = VpsLocalTools.filterDiffAddedLinesOnly(addedSecret)
        assertTrue("added secret must still be scanned", filteredAdded.contains(secret))
        assertTrue(filteredAdded.contains("+val token"))

        assertEquals("", VpsLocalTools.filterDiffAddedLinesOnly(""))
        // Context lines (leading space) are dropped too: only added content is scanned.
        assertFalse(filtered.contains("val other"))
    }

    @Test
    fun materializeScan_removedSecretDiffDoesNotBlock_butTouchedFileSecretStillBlocks() {
        val secret = fixtureSecret()
        // Case 1: committed diff only removes the secret; touched file is now safe.
        val dir1 = tmp.newFolder("removed-only")
        val calls1 = CopyOnWriteArrayList<List<String>>()
        val tools1 =
            VpsLocalTools(
                root = dir1,
                commandRunner = { args, _ ->
                    calls1 += args
                    when {
                        args.firstOrNull() == "gitleaks" -> {
                            // Simulate real gitleaks: scan the materialized dir.
                            val src = args.getOrElse(args.indexOf("--source") + 1) { "" }
                            val diffText = File(src, "committed.diff").let { if (it.isFile) it.readText() else "" }
                            if (diffText.contains(secret)) {
                                VpsLocalTools.CommandResult(1, "leak found")
                            } else {
                                VpsLocalTools.CommandResult(0, "[]")
                            }
                        }

                        args.take(3) == listOf("git", "diff", "--name-only") -> {
                            VpsLocalTools.CommandResult(0, "src/Cfg.kt\n")
                        }

                        args.take(3) == listOf("git", "diff", "main...HEAD") -> {
                            VpsLocalTools.CommandResult(
                                0,
                                "diff --git a/src/Cfg.kt b/src/Cfg.kt\n--- a/src/Cfg.kt\n+++ b/src/Cfg.kt\n" +
                                    "@@ -1 +1 @@\n-val token = \"$secret\"\n+val token = \"cleared\"\n",
                            )
                        }

                        else -> {
                            VpsLocalTools.CommandResult(0, "")
                        }
                    }
                },
                envProvider = { null },
                toolLookup = { it == "gitleaks" },
            )
        tools1.writeFile("src/Cfg.kt", "val token = \"cleared\"\n")
        val gate1 = tools1.runSecurityLintGate(baselineBranch = "main")
        assertFalse("removed-line secret must not block: ${gate1.feedback}", gate1.blocked)
        assertTrue(gate1.checklist.contains("- Gitleaks: pass"))

        // Case 2: added secret in + lines still blocks via committed diff.
        val dir2 = tmp.newFolder("added-secret")
        val tools2 =
            VpsLocalTools(
                root = dir2,
                commandRunner = { args, _ ->
                    when {
                        args.firstOrNull() == "gitleaks" -> {
                            val src = args.getOrElse(args.indexOf("--source") + 1) { "" }
                            val diffText = File(src, "committed.diff").let { if (it.isFile) it.readText() else "" }
                            if (diffText.contains(secret)) {
                                VpsLocalTools.CommandResult(1, "leak found")
                            } else {
                                VpsLocalTools.CommandResult(0, "[]")
                            }
                        }

                        args.take(3) == listOf("git", "diff", "--name-only") -> {
                            VpsLocalTools.CommandResult(0, "src/Cfg.kt\n")
                        }

                        args.take(3) == listOf("git", "diff", "main...HEAD") -> {
                            VpsLocalTools.CommandResult(
                                0,
                                "diff --git a/src/Cfg.kt b/src/Cfg.kt\n--- a/src/Cfg.kt\n+++ b/src/Cfg.kt\n" +
                                    "@@ -1 +1,2 @@\n val x = 1\n+val token = \"$secret\"\n",
                            )
                        }

                        else -> {
                            VpsLocalTools.CommandResult(0, "")
                        }
                    }
                },
                envProvider = { null },
                toolLookup = { it == "gitleaks" },
            )
        tools2.writeFile("src/Cfg.kt", "val x = 1\n")
        val gate2 = tools2.runSecurityLintGate(baselineBranch = "main")
        assertTrue("added secret in + lines must block", gate2.blocked)
    }

    @Test
    fun securityGate_gitleaksAndKtlintRunConcurrently_andBlockIdentically() {
        val dir = tmp.newFolder("concurrent-gate")
        markKtlintEnforced(dir)
        val gitleaksStarted = CountDownLatch(1)
        val ktlintStarted = CountDownLatch(1)
        val overlapped = AtomicInteger(0)
        val tools =
            VpsLocalTools(
                root = dir,
                commandRunner = { args, _ ->
                    when (args.firstOrNull()) {
                        "gitleaks" -> {
                            gitleaksStarted.countDown()
                            if (ktlintStarted.await(5, TimeUnit.SECONDS)) overlapped.incrementAndGet()
                            VpsLocalTools.CommandResult(0, "[]")
                        }

                        "ktlint" -> {
                            ktlintStarted.countDown()
                            if (gitleaksStarted.await(5, TimeUnit.SECONDS)) overlapped.incrementAndGet()
                            VpsLocalTools.CommandResult(1, "src/A.kt:2:1: Unexpected indentation")
                        }

                        else -> {
                            VpsLocalTools.CommandResult(0, "")
                        }
                    }
                },
                envProvider = { null },
                toolLookup = { it == "gitleaks" || it == "ktlint" },
            )
        tools.writeFile("src/A.kt", "class A\n")
        tools.writeFile("README.md", "text\n")

        val gate = tools.runSecurityLintGate(gradleSummary = "exit=0", autoFormatKtlint = false)
        assertTrue("gitleaks and ktlint must overlap (overlapped=${overlapped.get()})", overlapped.get() >= 1)
        assertTrue(gate.blocked)
        assertTrue(gate.blockedOnlyByKtlint)
        assertEquals("fail", gate.findings.first { it.tool == "ktlint" }.status)
        assertEquals("pass", gate.findings.first { it.tool == "gitleaks" }.status)
        assertTrue(gate.checklist.contains("- KtLint: fail"))
        assertTrue(gate.checklist.contains("- Gitleaks: pass"))
        assertTrue(gate.feedback.contains("KtLint BLOCKED"))
    }

    @Test
    fun securityGate_ktlintWarnOnlyPreservedWhenGitleaksPassesConcurrently() {
        val dir = tmp.newFolder("warn-only")
        val tools =
            VpsLocalTools(
                root = dir,
                commandRunner = { args, _ ->
                    when (args.firstOrNull()) {
                        "gitleaks" -> VpsLocalTools.CommandResult(0, "[]")
                        "ktlint" -> VpsLocalTools.CommandResult(1, "src/A.kt:2:1: Unexpected indentation")
                        else -> VpsLocalTools.CommandResult(0, "")
                    }
                },
                envProvider = { null },
                toolLookup = { it == "gitleaks" || it == "ktlint" },
            )
        tools.writeFile("src/A.kt", "class A\n")
        val gate = tools.runSecurityLintGate(autoFormatKtlint = false, allowKtlintWarnOnly = true)
        assertFalse(gate.blocked)
        assertTrue(gate.ktlintWarnOnly)
        assertEquals("warn", gate.findings.first { it.tool == "ktlint" }.status)
    }

    @Test
    fun securityGate_ktsFilesAreKtlintScoped() {
        val dir = tmp.newFolder("kts-scope")
        markKtlintEnforced(dir)
        val calls = CopyOnWriteArrayList<List<String>>()
        val tools =
            VpsLocalTools(
                root = dir,
                commandRunner = { args, _ ->
                    calls += args
                    if (args.firstOrNull() == "ktlint") {
                        VpsLocalTools.CommandResult(1, "build.gradle.kts:1:1: bad")
                    } else {
                        VpsLocalTools.CommandResult(0, "")
                    }
                },
                envProvider = { null },
                toolLookup = { it == "ktlint" },
            )
        tools.writeFile("build.gradle.kts", "plugins {}\n")
        tools.writeFile("README.md", "text\n")
        val gate = tools.runSecurityLintGate(autoFormatKtlint = false)
        assertTrue(gate.blocked)
        assertTrue(calls.any { it.firstOrNull() == "ktlint" && it.contains("build.gradle.kts") })
        assertFalse(calls.any { it.firstOrNull() == "ktlint" && it.contains("README.md") })
    }

    @Test
    fun readOnlyBatching_boundIsFour_andMutatingIsBarrier() {
        assertEquals(4, VpsWheelJobRunner.MAX_PARALLEL_READ_TOOLS)
        assertEquals(
            listOf(listOf(0, 1), listOf(2), listOf(3, 4)),
            VpsWheelJobRunner.partitionToolCallBatches(
                listOf("read_file", "rg_search", "write_file", "list_files", "git_inspect"),
            ),
        )
        // Unknown / shell / gradle / web tools are barriers too.
        assertEquals(
            listOf(listOf(0), listOf(1), listOf(2), listOf(3), listOf(4), listOf(5)),
            VpsWheelJobRunner.partitionToolCallBatches(
                listOf("read_file", "run_shell", "read_file", "run_gradle", "verify_web_ui", "unknown_tool"),
            ),
        )
        assertEquals(
            listOf(listOf(0, 1, 2, 3)),
            VpsWheelJobRunner.partitionToolCallBatches(
                listOf("read_file", "git_inspect", "list_files", "rg_search"),
            ),
        )
    }
}
