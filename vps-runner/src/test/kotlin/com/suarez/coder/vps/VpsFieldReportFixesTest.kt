package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/** Fixes from the first field diagnostics bundle (Godot repo, swarm chain plans). */
class VpsFieldReportFixesTest {
    @Test
    fun repo_without_gradle_wrapper_is_detected() {
        val root = Files.createTempDirectory("nogradle").toFile()
        try {
            root.resolve("project.godot").writeText("[application]\n")
            assertFalse(VpsLocalTools(root).hasGradleWrapper())
            root.resolve("gradlew").writeText("#!/bin/sh\n")
            assertTrue(VpsLocalTools(root).hasGradleWrapper())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun injected_gradle_runner_counts_as_a_wrapper() {
        val root = Files.createTempDirectory("fakegradle").toFile()
        try {
            val tools = VpsLocalTools(root, gradleRunner = { VpsLocalTools.GradleResult(0, "ok") })
            assertTrue(tools.hasGradleWrapper())
        } finally {
            root.deleteRecursively()
        }
    }

    private fun sub(id: String, path: String, deps: List<String> = emptyList()) =
        """{"id":"$id","title":"$id","ownedPaths":["$path"],"moduleScope":"core","instructions":"do $id","verifyCommand":"v","dependsOn":[${deps.joinToString(",") { "\"$it\"" }}]}"""

    @Test
    fun fully_serial_plan_is_sent_to_the_single_branch_worker() {
        val json = """{"sharedInterfaceContract":"c","integrationVerifyCommand":"v","subtasks":[${sub("a", "core/A.kt")},${sub("b", "core/B.kt", listOf("a"))}]}"""
        val reason = serialChainReason(json)
        assertNotNull(reason)
        assertTrue(reason!!, reason.contains("a → b"))
    }

    @Test
    fun plan_with_a_parallel_wave_keeps_the_swarm() {
        val json =
            """{"sharedInterfaceContract":"c","integrationVerifyCommand":"v","subtasks":[${sub("a", "core/A.kt")},${sub("b", "core/B.kt")},${sub("c", "core/C.kt", listOf("a", "b"))}]}"""
        assertNull(serialChainReason(json))
        assertEquals(null, serialChainReason("not json"))
    }

    @Test
    fun kotlin_daemon_session_files_are_never_staged() {
        val root = Files.createTempDirectory("salive").toFile()
        fun git(vararg a: String): String {
            val p = ProcessBuilder(listOf("git", *a)).directory(root).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            return out
        }
        try {
            git("init", "-q")
            git("-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", "i")
            root.resolve(".kotlin/sessions").mkdirs()
            root.resolve(".kotlin/sessions/kotlin-compiler-1.salive").writeText("")
            root.resolve("app/.gradle").mkdirs()
            root.resolve("app/.gradle/cache.bin").writeText("x")
            root.resolve("app/src").mkdirs()
            root.resolve("app/src/Fix.kt").writeText("fun fix() = 1\n")
            git(*VpsLocalTools.GIT_ADD_ALL_ARGS.drop(1).toTypedArray())
            git(*VpsLocalTools.GIT_UNSTAGE_EXCLUDED_ARGS.drop(1).toTypedArray())
            assertEquals("app/src/Fix.kt", git("diff", "--cached", "--name-only").trim())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun secret_scan_of_an_edited_file_sees_only_the_lines_the_job_added() {
        val root = Files.createTempDirectory("scanscope").toFile()
        fun git(vararg a: String) {
            ProcessBuilder(listOf("git", *a)).directory(root).redirectErrorStream(true).start().apply {
                inputStream.readBytes()
                waitFor()
            }
        }
        try {
            git("init", "-q")
            root.resolve("main.js").writeText("const SAVE_KEY = 'kayipKuleler.v2';\nlet a = 1;\n")
            git("add", "-A")
            git("-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-m", "i")
            val edited = "const SAVE_KEY = 'kayipKuleler.v2';\nlet a = 1;\nconst token = 'new-line';\n"
            root.resolve("main.js").writeText(edited)

            val scanned = VpsLocalTools(root).onlyLinesNewSinceHead("main.js", edited)

            assertEquals(listOf("", "", "const token = 'new-line';", ""), scanned.lines())
            assertEquals("a brand-new file is scanned whole", "x = 1\n", VpsLocalTools(root).onlyLinesNewSinceHead("new.js", "x = 1\n"))
        } finally {
            root.deleteRecursively()
        }
    }
}
