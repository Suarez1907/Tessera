package com.suarez.coder.vps.codegraph

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CodeGraphCliTest {
    @get:Rule
    val worktreeDir = TemporaryFolder()

    @get:Rule
    val scriptDir = TemporaryFolder()

    /** A fake `codegraph` that logs each call and answers with JSON. Modes: `fail-init` file makes `init` exit 3. */
    private fun fakeBinary(): File {
        val script = File(scriptDir.root, "codegraph")
        script.writeText(
            """
            #!/usr/bin/env bash
            dir="$(cd "$(dirname "$0")" && pwd)"
            echo "${'$'}*" >> "${'$'}dir/calls.log"
            case "${'$'}1" in
              init) if [ -f "${'$'}dir/fail-init" ]; then exit 3; fi; exit 0 ;;
              sync) exit 0 ;;
              explore)
                if [ "${'$'}2" = "SLOW" ]; then sleep 5; fi
                if [ "${'$'}2" = "BIG" ]; then head -c 20000 /dev/zero | tr '\0' 'a'; echo; exit 0; fi
                echo "{\"query\":\"${'$'}2\",\"telemetry\":\"${'$'}CODEGRAPH_TELEMETRY\"}" ;;
              callers|impact) echo "[{\"symbol\":\"${'$'}2\"}]" ;;
              *) exit 2 ;;
            esac
            """.trimIndent() + "\n",
        )
        script.setExecutable(true)
        return script
    }

    private fun gitWorktree(): File {
        val dir = worktreeDir.root
        val proc = ProcessBuilder("git", "init", "-q", dir.absolutePath).redirectErrorStream(true).start()
        proc.inputStream.readBytes()
        assumeTrue("git is required", proc.waitFor() == 0)
        return dir
    }

    private fun callLog(): List<String> = File(scriptDir.root, "calls.log").takeIf { it.isFile }?.readLines().orEmpty()

    /** Waits until the background init has finished (a query stops saying "still building"). */
    private fun awaitReady(cli: CodeGraphCli) {
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            if (!cli.explore("probe").contains("still building")) return
            Thread.sleep(50)
        }
        throw AssertionError("codegraph init did not finish in time")
    }

    @Test
    fun missingBinaryGivesOneLineFallbackAndNothingRuns() {
        val worktree = gitWorktree()
        val cli = CodeGraphCli(worktree, binary = null)
        assertFalse(cli.available)
        cli.startIndexInBackground()
        val out = cli.callers("Foo")
        assertTrue(out, out.contains("not installed") && out.contains("rg_search"))
        assertFalse(out.contains("\n"))
        val exclude = File(worktree, ".git/info/exclude").takeIf { it.isFile }?.readText().orEmpty()
        assertFalse(exclude.lines().any { it.trim() == ".codegraph/" })
    }

    @Test
    fun explicitBinaryMustExist() {
        assertNull(CodeGraphCli.resolveBinary(env = { "/nonexistent/codegraph" }, onPath = { true }))
        assertNull(CodeGraphCli.resolveBinary(env = { "codegraph-missing" }, onPath = { false }))
        assertEquals("codegraph", CodeGraphCli.resolveBinary(env = { null }, onPath = { it == "codegraph" }))
        val bin = fakeBinary().absolutePath
        assertEquals(bin, CodeGraphCli.resolveBinary(env = { if (it == CodeGraphCli.ENV_BIN) bin else null }))
    }

    @Test
    fun excludeEntryIsWrittenOnceBeforeInit() {
        val worktree = gitWorktree()
        val cli = CodeGraphCli(worktree, fakeBinary().absolutePath)
        cli.startIndexInBackground()
        cli.startIndexInBackground()
        val exclude = File(worktree, ".git/info/exclude").readText()
        assertEquals(1, exclude.lines().count { it.trim() == ".codegraph/" })
        awaitReady(cli)
    }

    @Test
    fun initRunsOnceInTheBackground() {
        val cli = CodeGraphCli(gitWorktree(), fakeBinary().absolutePath)
        cli.startIndexInBackground()
        cli.startIndexInBackground()
        awaitReady(cli)
        assertEquals(1, callLog().count { it.startsWith("init") })
    }

    @Test
    fun syncRunsBeforeEachQuery() {
        val cli = CodeGraphCli(gitWorktree(), fakeBinary().absolutePath)
        cli.startIndexInBackground()
        awaitReady(cli)
        val before = callLog().size
        assertTrue(cli.callers("Foo").contains("Foo"))
        val fresh = callLog().drop(before)
        assertEquals(listOf("sync", "callers"), fresh.map { it.substringBefore(" ") })
        assertTrue(fresh[1].contains("--json"))
    }

    @Test
    fun queriesRunWithTelemetryOff() {
        val cli = CodeGraphCli(gitWorktree(), fakeBinary().absolutePath)
        cli.startIndexInBackground()
        awaitReady(cli)
        assertTrue(cli.explore("auth").contains("\"telemetry\":\"0\""))
    }

    @Test
    fun failedInitMakesQueriesFallBack() {
        File(scriptDir.root, "fail-init").writeText("")
        val cli = CodeGraphCli(gitWorktree(), fakeBinary().absolutePath)
        cli.startIndexInBackground()
        val deadline = System.currentTimeMillis() + 15_000
        var out = cli.impact("Foo")
        while (!out.contains("index failed") && System.currentTimeMillis() < deadline) {
            Thread.sleep(50)
            out = cli.impact("Foo")
        }
        assertTrue(out, out.contains("index failed") && out.contains("rg_search"))
    }

    @Test
    fun queryBeforeInitStartsSaysNotStarted() {
        val cli = CodeGraphCli(gitWorktree(), fakeBinary().absolutePath)
        assertTrue(cli.explore("auth").contains("not started"))
    }

    @Test
    fun timeoutGivesFallbackLine() {
        val cli = CodeGraphCli(gitWorktree(), fakeBinary().absolutePath, queryTimeoutSec = 1)
        cli.startIndexInBackground()
        awaitReady(cli)
        val out = cli.explore("SLOW")
        assertTrue(out, out.contains("timed out") && out.contains("rg_search"))
    }

    @Test
    fun outputIsCapped() {
        val cli = CodeGraphCli(gitWorktree(), fakeBinary().absolutePath)
        cli.startIndexInBackground()
        awaitReady(cli)
        val out = cli.explore("BIG")
        assertTrue(out.contains(CodeGraphCli.TRUNCATED_MARKER))
        assertTrue("length ${out.length}", out.length <= CodeGraphCli.MAX_OUTPUT_CHARS + 120)
    }

    @Test
    fun capOutputKeepsShortTextAndCutsLongText() {
        val cli = CodeGraphCli(File("."), null, maxOutputChars = 10)
        assertEquals("short", cli.capOutput("short"))
        val cut = cli.capOutput("0123456789ABCDEF")
        assertTrue(cut.startsWith("0123456789\n"))
        assertTrue(cut.contains(CodeGraphCli.TRUNCATED_MARKER))
    }

    @Test
    fun optionLikeArgumentIsRejectedWithoutRunning() {
        val cli = CodeGraphCli(gitWorktree(), fakeBinary().absolutePath)
        cli.startIndexInBackground()
        awaitReady(cli)
        val before = callLog().size
        assertTrue(cli.callers("--evil").contains("invalid argument"))
        assertEquals(before, callLog().size)
    }
}
