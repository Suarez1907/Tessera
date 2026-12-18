package com.suarez.coder.vps

import com.suarez.coder.vps.PreCriticStaticGuard.Action
import com.suarez.coder.vps.PreCriticStaticGuard.Code
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PreCriticStaticGuardTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val awsKey = "AKIA" + "ABCDEFGHIJKLMNOP"
    private val githubToken = "ghp_" + "a".repeat(36)

    /** One file section; [hunks] are the raw lines after the `+++` header, including each `@@` line. */
    private fun diffOf(
        path: String,
        vararg hunks: String,
    ): String =
        buildString {
            appendLine("diff --git a/$path b/$path")
            appendLine("index 1111111..2222222 100644")
            appendLine("--- a/$path")
            appendLine("+++ b/$path")
            hunks.forEach { appendLine(it) }
        }

    private fun findingsOf(diff: String): List<PreCriticStaticGuard.Finding> = PreCriticStaticGuard.inspect(diff).findings

    private fun codesOf(diff: String): List<Code> = findingsOf(diff).map { it.code }

    @Test
    fun empty_or_blank_diff_returns_to_worker() {
        for (diff in listOf("", "   \n\n", "random text without a diff header\n")) {
            val report = PreCriticStaticGuard.inspect(diff)
            assertEquals(listOf(Code.EMPTY_DIFF), report.findings.map { it.code })
            assertEquals(Action.RETURN_TO_WORKER, report.findings.single().action)
            assertTrue(report.shortCircuit)
        }
    }

    @Test
    fun clean_change_produces_no_findings() {
        val diff =
            diffOf(
                "src/A.kt",
                "@@ -1,2 +1,2 @@",
                " fun a() = 1",
                "-fun b() = 2",
                "+fun b() = 3",
                "\\ No newline at end of file",
            )
        val report = PreCriticStaticGuard.inspect(diff)
        assertTrue(report.findings.isEmpty())
        assertFalse(report.shortCircuit)
        assertEquals("", report.criticHints())
    }

    @Test
    fun whitespace_only_rewrite_is_a_no_op_and_returns_to_worker() {
        val diff = diffOf("src/A.kt", "@@ -1 +1 @@", "-val x = 1  ", "+val x = 1")
        val report = PreCriticStaticGuard.inspect(diff)
        assertEquals(listOf(Code.NO_OP_DIFF), report.findings.map { it.code })
        assertTrue(report.shortCircuit)
    }

    @Test
    fun reordered_lines_are_not_a_no_op() {
        val diff = diffOf("src/A.kt", "@@ -1,2 +1,2 @@", "-import a", "-import b", "+import b", "+import a")
        assertTrue(codesOf(diff).none { it == Code.NO_OP_DIFF })
    }

    @Test
    fun binary_change_with_no_text_hunks_is_not_a_no_op() {
        val diff =
            buildString {
                appendLine("diff --git a/docs/logo.png b/docs/logo.png")
                appendLine("index 1111111..2222222 100644")
                appendLine("Binary files a/docs/logo.png and b/docs/logo.png differ")
            }
        assertEquals(emptyList<Code>(), codesOf(diff))
    }

    @Test
    fun debug_print_is_a_hint_with_the_new_side_line_number() {
        val diff =
            diffOf(
                "vps-runner/src/main/kotlin/Foo.kt",
                "@@ -10,1 +10,2 @@",
                " val start = 1",
                "+    println(\"debug \" + start)",
            )
        val finding = findingsOf(diff).single()
        assertEquals(Code.DEBUG_OUTPUT, finding.code)
        assertEquals(Action.HINT_CRITIC, finding.action)
        assertEquals("vps-runner/src/main/kotlin/Foo.kt", finding.path)
        assertEquals(11, finding.line)
        assertFalse(PreCriticStaticGuard.inspect(diff).shortCircuit)
    }

    @Test
    fun debug_print_kinds_are_detected() {
        val samples =
            listOf(
                "System.out.println(x)",
                "System.err.print(x)",
                "e.printStackTrace()",
                "Log.d(TAG, msg)",
                "console.log(value)",
                "breakpoint()",
                "pdb.set_trace()",
                "let v = dbg!(x);",
            )
        for (sample in samples) {
            assertEquals("sample: $sample", listOf(Code.DEBUG_OUTPUT), codesOf(diffOf("src/A.kt", "@@ -1 +1,2 @@", " x", "+$sample")))
        }
    }

    @Test
    fun identifiers_that_only_contain_print_are_not_debug_output() {
        val diff = diffOf("src/A.kt", "@@ -1 +1,2 @@", " x", "+val fingerprint(value)")
        assertEquals(emptyList<Code>(), codesOf(diff))
    }

    @Test
    fun removed_debug_print_is_not_reported() {
        val diff = diffOf("src/A.kt", "@@ -1,2 +1,1 @@", "-println(\"old\")", "-val a = 1", "+val a = 2")
        assertEquals(emptyList<Code>(), codesOf(diff))
    }

    @Test
    fun debug_and_todo_checks_skip_documentation() {
        val diff = diffOf("docs/notes.md", "@@ -1 +1,2 @@", " intro", "+TODO: explain println(x) in the guide")
        assertEquals(emptyList<Code>(), codesOf(diff))
    }

    @Test
    fun uppercase_todo_marker_is_a_hint_and_lowercase_prose_is_not() {
        val marker = diffOf("src/A.kt", "@@ -1 +1,2 @@", " x", "+// TODO handle empty input")
        assertEquals(listOf(Code.TODO_MARKER), codesOf(marker))
        assertEquals(Action.HINT_CRITIC, findingsOf(marker).single().action)

        val prose = diffOf("src/A.kt", "@@ -1 +1,2 @@", " x", "+val todo = listOf(\"todo list\")")
        assertEquals(emptyList<Code>(), codesOf(prose))
    }

    @Test
    fun aws_access_key_returns_to_worker_without_echoing_the_value() {
        val diff = diffOf("src/Config.kt", "@@ -1 +1,2 @@", " x", "+val key = \"$awsKey\"")
        val report = PreCriticStaticGuard.inspect(diff)
        val finding = report.findings.single()
        assertEquals(Code.SECRET_LIKE, finding.code)
        assertEquals(Action.RETURN_TO_WORKER, finding.action)
        assertEquals("src/Config.kt", finding.path)
        assertEquals(2, finding.line)
        assertSecretNotLeaked(report, awsKey)
    }

    @Test
    fun github_token_private_key_and_vendor_key_are_secret_like() {
        val samples =
            listOf(
                githubToken,
                "-----BEGIN RSA PRIVATE KEY-----",
                "-----BEGIN OPENSSH PRIVATE KEY-----",
                "sk-" + "x".repeat(24),
                "https://user:hunter2hunter2@example.org/repo.git",
                "Authorization: Bearer " + "b".repeat(24),
            )
        for (sample in samples) {
            val report = PreCriticStaticGuard.inspect(diffOf("src/A.kt", "@@ -1 +1,2 @@", " x", "+val s = \"$sample\""))
            assertTrue("sample: $sample", report.shortCircuit)
            assertEquals("sample: $sample", Code.SECRET_LIKE, report.findings.single().code)
            assertSecretNotLeaked(report, sample)
        }
    }

    @Test
    fun quoted_literal_assigned_to_a_key_name_is_secret_like() {
        val report =
            PreCriticStaticGuard.inspect(
                diffOf("src/A.kt", "@@ -1 +1,2 @@", " x", "+    val apiKey = \"abcd1234efgh5678\""),
            )
        assertEquals(Code.SECRET_LIKE, report.findings.single().code)
        assertSecretNotLeaked(report, "abcd1234efgh5678")
    }

    @Test
    fun placeholder_templates_and_function_calls_are_not_secret_like() {
        val diff =
            diffOf(
                "src/A.kt",
                "@@ -1 +1,4 @@",
                " x",
                "+    val apiKey = \"your-example-key-here\"",
                "+    val token = \"\${BuildConfig.TOKEN}\"",
                "+    val secret = loadSecretFromStore()",
            )
        assertEquals(emptyList<Code>(), codesOf(diff))
    }

    @Test
    fun secret_in_a_removed_line_is_not_reported() {
        val diff = diffOf("src/A.kt", "@@ -1 +1 @@", "-val k = \"$awsKey\"", "+val k = System.getenv(\"K\")")
        assertEquals(emptyList<Code>(), codesOf(diff))
    }

    @Test
    fun test_and_fixture_paths_are_recognized() {
        val testPaths =
            listOf(
                "vps-runner/src/test/kotlin/Foo.kt",
                "app/src/androidTest/java/Foo.java",
                "src/test/resources/x.txt",
                "tests/unit/helper.py",
                "pkg/fixtures/key.json",
                "pkg/testdata/sample.env",
                "core/test/Util.kt",
                "lib/FooTest.kt",
                "lib/FooTests.kt",
                "lib/FooTest.java",
                "lib/FooSpec.kt",
                "svc/handler_test.go",
                "svc/handler_test.py",
                "web/button.test.ts",
                "web/button.spec.ts",
                "src\\test\\Windows.kt",
            )
        val productionPaths =
            listOf(
                "vps-runner/src/main/kotlin/Foo.kt",
                "src/Contest.kt",
                "src/latest/Foo.kt",
                "src/Testing.kt",
                "src/attestation.go",
                "web/button.ts",
                "docs/fixtures-guide.md",
            )
        for (path in testPaths) assertTrue("expected test path: $path", PreCriticStaticGuard.isTestOrFixturePath(path))
        for (path in productionPaths) assertFalse("expected production path: $path", PreCriticStaticGuard.isTestOrFixturePath(path))
    }

    @Test
    fun secret_in_a_test_or_fixture_file_is_advisory_and_does_not_block() {
        val samples = listOf(awsKey, githubToken, "-----BEGIN RSA PRIVATE KEY-----")
        val paths = listOf("src/test/kotlin/AuthTest.kt", "app/src/androidTest/Login.kt", "tests/conftest.py", "pkg/fixtures/creds.json")
        for (path in paths) {
            for (sample in samples) {
                val report = PreCriticStaticGuard.inspect(diffOf(path, "@@ -1 +1,2 @@", " x", "+val k = \"$sample\""))
                val finding = report.findings.single()
                assertEquals("path: $path", Code.SECRET_LIKE, finding.code)
                assertEquals("path: $path", Action.HINT_CRITIC, finding.action)
                assertEquals("path: $path", path, finding.path)
                assertFalse("path: $path", report.shortCircuit)
                assertSecretNotLeaked(report, sample)
            }
        }
    }

    @Test
    fun same_secret_in_a_production_path_still_blocks() {
        // Each pair is an added line and the secret value that must not appear in any guard output.
        val samples =
            listOf(
                "val k = \"$awsKey\"" to awsKey,
                "val t = \"$githubToken\"" to githubToken,
                "-----BEGIN RSA PRIVATE KEY-----" to "-----BEGIN RSA PRIVATE KEY-----",
                "val apiKey = \"abcd1234efgh5678\"" to "abcd1234efgh5678",
            )
        val paths = listOf("vps-runner/src/main/kotlin/Config.kt", "app/src/main/java/Config.kt", "README.md", "src/Testing.kt")
        for (path in paths) {
            for ((line, secret) in samples) {
                val report = PreCriticStaticGuard.inspect(diffOf(path, "@@ -1 +1,2 @@", " x", "+$line"))
                val finding = report.findings.single()
                assertEquals("path: $path", Code.SECRET_LIKE, finding.code)
                assertEquals("path: $path", Action.RETURN_TO_WORKER, finding.action)
                assertTrue("path: $path", report.shortCircuit)
                assertSecretNotLeaked(report, secret)
            }
        }
    }

    @Test
    fun test_path_does_not_relax_other_blocking_checks() {
        val keystore =
            buildString {
                appendLine("diff --git a/src/test/keys/debug.keystore b/src/test/keys/debug.keystore")
                appendLine("Binary files a/src/test/keys/debug.keystore and b/src/test/keys/debug.keystore differ")
            }
        val noOp = diffOf("src/test/kotlin/FooTest.kt", "@@ -1 +1 @@", "-val x = 1  ", "+val x = 1")
        val empty = PreCriticStaticGuard.inspect("")

        assertEquals(listOf(Code.PROTECTED_PATH), codesOf(keystore))
        assertTrue(PreCriticStaticGuard.inspect(keystore).shortCircuit)
        assertEquals(listOf(Code.NO_OP_DIFF), codesOf(noOp))
        assertTrue(PreCriticStaticGuard.inspect(noOp).shortCircuit)
        assertTrue(empty.shortCircuit)
    }

    @Test
    fun secret_is_reported_even_in_documentation() {
        val report = PreCriticStaticGuard.inspect(diffOf("README.md", "@@ -1 +1,2 @@", " x", "+token $githubToken"))
        assertEquals(Code.SECRET_LIKE, report.findings.single().code)
        assertTrue(report.shortCircuit)
    }

    @Test
    fun keystore_build_output_and_local_files_are_protected_paths() {
        val keystore =
            buildString {
                appendLine("diff --git a/app/coder.keystore b/app/coder.keystore")
                appendLine("Binary files a/app/coder.keystore and b/app/coder.keystore differ")
            }
        val build = diffOf("vps-runner/build/outputs/log.txt", "@@ -1 +1 @@", "-a", "+b")
        val local = diffOf("local.properties", "@@ -1 +1 @@", "-sdk.dir=/a", "+sdk.dir=/b")

        for (diff in listOf(keystore, build, local)) {
            val report = PreCriticStaticGuard.inspect(diff)
            assertEquals(Code.PROTECTED_PATH, report.findings.single().code)
            assertTrue(report.shortCircuit)
        }
    }

    @Test
    fun oversized_change_is_a_bloat_hint_not_a_blocker() {
        val added = (1..PreCriticStaticGuard.MAX_CHANGED_LINES + 1).map { "+val v$it = $it" }
        val diff = diffOf("src/Big.kt", "@@ -0,0 +1,${added.size} @@", *added.toTypedArray())
        val report = PreCriticStaticGuard.inspect(diff)
        assertEquals(listOf(Code.BLOAT), report.findings.map { it.code })
        assertEquals(Action.HINT_CRITIC, report.findings.single().action)
        assertFalse(report.shortCircuit)
    }

    @Test
    fun too_many_files_is_a_bloat_hint() {
        val diff =
            buildString {
                for (i in 1..PreCriticStaticGuard.MAX_CHANGED_FILES + 1) {
                    append(diffOf("src/F$i.kt", "@@ -1 +1 @@", "-a", "+b"))
                }
            }
        assertEquals(listOf(Code.BLOAT), codesOf(diff))
    }

    @Test
    fun added_line_that_looks_like_a_file_header_stays_inside_its_hunk() {
        // The added content `++ b/fake.kt` is shown as `+++ b/fake.kt`. Hunk counts keep it out of the header logic.
        val secretLine = "+val k = \"$awsKey\""
        val diff =
            diffOf(
                "src/Foo.kt",
                "@@ -1,1 +1,3 @@",
                " val a = 1",
                "+++ b/fake.kt",
                secretLine,
            )
        val finding = findingsOf(diff).single()
        assertEquals(Code.SECRET_LIKE, finding.code)
        assertEquals("src/Foo.kt", finding.path)
        assertEquals(3, finding.line)
    }

    @Test
    fun findings_are_attributed_to_the_right_file_across_sections() {
        val diff =
            diffOf("src/A.kt", "@@ -1 +1,2 @@", " x", "+// TODO a") +
                diffOf("src/B.kt", "@@ -5 +5,2 @@", " y", "+println(\"b\")")
        val byCode = findingsOf(diff).associateBy { it.code }
        assertEquals("src/A.kt:2", byCode.getValue(Code.TODO_MARKER).let { "${it.path}:${it.line}" })
        assertEquals("src/B.kt:6", byCode.getValue(Code.DEBUG_OUTPUT).let { "${it.path}:${it.line}" })
    }

    @Test
    fun worker_message_lists_blocking_findings_only() {
        val diff =
            diffOf("src/A.kt", "@@ -1 +1,3 @@", " x", "+// TODO later", "+val k = \"$awsKey\"")
        val report = PreCriticStaticGuard.inspect(diff)
        val message = report.workerMessage()
        assertTrue(message, message.contains("[SECRET_LIKE]"))
        assertFalse(message, message.contains("TODO_MARKER"))
        assertSecretNotLeaked(report, awsKey)
    }

    @Test
    fun critic_hints_are_capped_and_summarize_the_rest() {
        val lines = (1..15).map { "+// TODO item $it" }
        val diff = diffOf("src/A.kt", "@@ -1 +1,${lines.size + 1} @@", " x", *lines.toTypedArray())
        val hints = PreCriticStaticGuard.inspect(diff).criticHints()
        val bullets = hints.lines().filter { it.startsWith("- ") }
        assertEquals(13, bullets.size)
        assertEquals("- ... and 3 more", bullets.last())
        assertTrue(hints.startsWith("PRE-CRITIC STATIC HINTS"))
    }

    @Test
    fun critic_hints_keep_blocking_findings_when_the_worker_cannot_repair_them() {
        val diff = diffOf("src/A.kt", "@@ -1 +1,2 @@", " x", "+val k = \"$awsKey\"")
        val report = PreCriticStaticGuard.inspect(diff)
        assertTrue(report.criticHints().contains("[SECRET_LIKE]"))
        assertSecretNotLeaked(report, awsKey)
    }

    @Test
    fun inspection_is_deterministic() {
        val diff = diffOf("src/A.kt", "@@ -1 +1,3 @@", " x", "+// TODO a", "+println(1)")
        assertEquals(PreCriticStaticGuard.inspect(diff), PreCriticStaticGuard.inspect(diff))
    }

    @Test
    fun guard_reads_committed_and_uncommitted_changes_from_a_real_repo() {
        val repo = tempFolder.newFolder("guard-repo")
        git(repo, "init", "-q")
        git(repo, "symbolic-ref", "HEAD", "refs/heads/main")
        git(repo, "config", "user.email", "guard@test.invalid")
        git(repo, "config", "user.name", "guard")
        File(repo, "src").mkdirs()
        File(repo, "src/Core.kt").writeText("fun core() = 1\n")
        git(repo, "add", "-A")
        git(repo, "commit", "-q", "-m", "base")

        // Nothing changed yet: the guard reports an empty diff.
        val tools = VpsLocalTools(root = repo)
        assertEquals(listOf(Code.EMPTY_DIFF), PreCriticStaticGuard.inspect(tools.staticGuardDiff("main")).findings.map { it.code })

        // A committed change and an uncommitted secret: both are in the review diff.
        File(repo, "src/Core.kt").writeText("fun core() = 2\n")
        git(repo, "commit", "-q", "-am", "work")
        File(repo, "src/Extra.kt").writeText("val k = \"$awsKey\"\n")
        git(repo, "add", "src/Extra.kt")

        val report = PreCriticStaticGuard.inspect(tools.staticGuardDiff("main"))
        assertEquals(listOf(Code.SECRET_LIKE), report.findings.map { it.code })
        assertEquals("src/Extra.kt", report.findings.single().path)
        assertTrue(report.shortCircuit)
        assertSecretNotLeaked(report, awsKey)
    }

    private fun assertSecretNotLeaked(
        report: PreCriticStaticGuard.Report,
        secret: String,
    ) {
        val rendered = report.findings.joinToString("\n") { it.message + it.path.orEmpty() } + report.workerMessage() + report.criticHints()
        assertFalse("secret leaked into guard output", rendered.contains(secret))
    }

    private fun git(
        dir: File,
        vararg args: String,
    ) {
        val process = ProcessBuilder("git", *args).directory(dir).redirectErrorStream(true).start()
        val out = process.inputStream.bufferedReader().readText()
        val code = process.waitFor()
        if (code != 0) throw RuntimeException("git ${args.joinToString(" ")} failed (exit=$code): $out")
    }
}
