package com.suarez.coder.vps.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LongCommandsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val repo by lazy {
        CoreTestRepo(tmp.newFolder("wt").canonicalFile, patienceMs = 400).apply {
            write("a.txt", "one\n")
            commit()
        }
    }
    private val session by lazy { repo.session() }

    private fun shell(
        command: String,
        vararg more: Pair<String, Any>,
    ) = repo.call(session, "run_shell", "command" to command, *more)

    private fun until(what: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000L
        while (!what()) {
            assertTrue("waited 10 s for it", System.nanoTime() < end)
            Thread.sleep(20)
        }
    }

    private fun isAlive(pidFile: String): Boolean = ProcessHandle.of(repo.read(pidFile).trim().toLong()).map { it.isAlive }.orElse(false)

    private val untilGo = "while [ ! -f go ]; do sleep 0.05; done"

    @Test
    fun aLongCommandGoesOnWhileTheModelWorks() {
        val begun = shell("echo begun; $untilGo; echo made > made.txt; echo over; exit 3")
        assertTrue(begun, begun.startsWith("still running after 0 s as %1. ") && begun.endsWith("Output so far:\nbegun"))
        assertEquals(emptyList<String>(), repo.toolbox.commandNews(session))
        val edits = session.work.editSeq
        assertTrue(shell("echo quick").startsWith("exit=0 "))

        repo.write("go", "")
        until { File(repo.root, "made.txt").isFile }
        var news = emptyList<String>()
        until { repo.toolbox.commandNews(session).also { news = it }.isNotEmpty() }
        assertTrue(news.toString(), news.single().startsWith("%1 (`echo begun; $untilGo; echo made > made.txt; echo over; e") && ") has ended: exit=3 time=" in news.single() && news.single().endsWith("\nbegun\nover"))
        assertTrue("what it changed counts as a change", session.work.editSeq > edits)
        assertEquals("nobody hears of it twice", emptyList<String>(), repo.toolbox.commandNews(session))
        assertEquals("exit=0\n%1 does not run any more.", shell("wait %1"))
    }

    @Test
    fun theModelWaitsForACommandOrEndsIt() {
        assertTrue(shell("$untilGo; echo over").startsWith("still running "))
        val still = shell("wait %1", "timeout_sec" to 1)
        assertTrue(still, still.startsWith("still running after 1 s as %1. ") && still.endsWith("No output yet."))
        repo.write("go", "")
        val both = shell("wait %1 2>/dev/null; cat a.txt")
        assertTrue(both, both.startsWith("%1: exit=0 time=") && "\nover\n\nexit=0 " in both && both.endsWith("\none"))
        assertEquals(emptyList<String>(), repo.toolbox.commandNews(session))

        shell("echo \$\$ > pid; sleep 60")
        val killed = shell("kill %2")
        assertTrue(killed, killed.startsWith("exit=137 time="))
        assertFalse(isAlive("pid"))
        assertEquals("exit=0\nNo command runs.", shell("wait"))
        assertTrue("the shell has its own word for that", shell("kill").startsWith("exit=2 "))
    }

    @Test
    fun aCommandWithAnAmpersandGoesBehindAtOnce() {
        val patient = CoreShell(repo.root, repo.tools)
        val startedAt = System.nanoTime()
        val run = patient.run("echo up; $untilGo &", null, mayGoOn = true)
        assertTrue(run.text, run.text.startsWith("still running after 1 s as %1. ") && run.text.endsWith("\nup"))
        assertTrue((System.nanoTime() - startedAt) / 1_000_000 < 10_000)
        assertTrue(patient.long.endAll())
        assertTrue("one that cannot start is seen at once", patient.run("no-such-server --port 1 &", null, mayGoOn = true).text.startsWith("exit=127 "))
        assertTrue("two commands in a row are none", patient.run("true &&", null, mayGoOn = true).text.startsWith("exit=2 "))
    }

    /** How models write it. The log goes to the shared folder, which is closed to jobs. */
    @Test
    fun whatACommandLeavesRunningIsKnownAndEnds() {
        val patient = CoreShell(repo.root, repo.tools)
        val run = patient.run("nohup bash -c 'echo \$\$ > pid; $untilGo; echo made > made.txt' > /tmp/run.log 2>&1 &\necho \"started\"; sleep 0.2; cat a.txt", null, mayGoOn = true)
        assertTrue(run.text, run.text.startsWith("still running after ") && " as %1. " in run.text && "Output so far:\nstarted\none" in run.text)
        assertTrue(run.text, run.text.endsWith("[harness] /tmp is \$TMPDIR (.tessera/tmp) here.") && "<only" !in run.text)
        assertTrue(File(repo.root, ".tessera/tmp/run.log").isFile)
        assertEquals("both names lead to it", patient.run("ls /tmp", null).text.substringAfter('\n').substringBefore("\n[harness]"), patient.run("ls .tessera/tmp", null).text.substringAfter('\n'))
        assertTrue(isAlive("pid"))
        assertTrue(patient.long.endAll())
        assertFalse(isAlive("pid"))

        repo.write("go", "")
        val done = patient.run("(sleep 0.2; echo late) & echo early", null, mayGoOn = true)
        assertTrue(done.text, done.text.startsWith("exit=0 ") && "early" in done.text && done.text.endsWith("late"))
        val served = patient.run("sleep 60 & sleep 0.1; echo asked; kill \$!", null, mayGoOn = true)
        assertTrue("a server that the command itself ends is no failure: ${served.text}", served.text.startsWith("exit=0 ") && served.text.endsWith("asked"))
        assertTrue(patient.run("sleep 0.1 & false", null, mayGoOn = true).text.startsWith("exit=1 "))
    }

    @Test
    fun aBuildIsWaitedFor() {
        repo.gradlew("sleep 1; echo BUILD SUCCESSFUL in 1s")
        assertTrue(shell("./gradlew test").startsWith("exit=0 "))
        assertTrue("and so is what the harness runs", runBlocking { repo.toolbox.runForHarness("sleep 1; echo made", session) }.text.endsWith("\nmade"))
    }

    @Test
    fun aFinishAsksOnceAboutWhatStillRuns() {
        val host =
            ScriptedHost(
                ScriptedHost.reply(ScriptedHost.call("run_shell", "command" to "echo \$\$ > pid; sleep 60")),
                ScriptedHost.reply(ScriptedHost.call("finish", "summary" to "done")),
                ScriptedHost.reply(ScriptedHost.call("finish", "summary" to "done")),
            )
        val outcome = runBlocking { CoreLoop(repo.toolbox, emptyList(), CoreLimits(maxTurns = 9), host).run(CoreSession("sys", "do it")) }
        assertEquals(CoreStop.FINISHED, outcome.stop)
        val asked = host.lastSeen()
        assertTrue(asked, "FINISH REJECTED" in asked && "- %1 (`echo \$\$ > pid; sleep 60`) still runs. If the work needs what it does, run `wait %1`." in asked)
        assertFalse(isAlive("pid"))
    }

    @Test
    fun theModelHearsOfTheEndWithItsNextCall() {
        val host =
            ScriptedHost(
                ScriptedHost.reply(ScriptedHost.call("run_shell", "command" to "$untilGo; echo result 42")),
                ScriptedHost.reply(ScriptedHost.call("run_shell", "command" to "touch go; sleep 0.3")),
                ScriptedHost.reply(ScriptedHost.call("finish", "summary" to "done")),
            )
        runBlocking { CoreLoop(repo.toolbox, emptyList(), CoreLimits(maxTurns = 9), host).run(CoreSession("sys", "do it")) }
        val heard = host.requests[2].last()
        assertTrue(heard, "[harness] %1 (`while [ ! -f go ]; do sleep 0.05; done; echo result 42`) has ended: exit=0" in heard && "result 42" in heard.substringAfter("has ended"))
    }

    @Test
    fun aJobThatIsStoppedLeavesNothingBehind() {
        val host = ScriptedHost(ScriptedHost.reply(ScriptedHost.call("run_shell", "command" to "echo \$\$ > pid1; sleep 60")), ScriptedHost.reply(ScriptedHost.call("run_shell", "command" to "echo \$\$ > pid2; sleep 60")))
        runBlocking {
            val job = launch(Dispatchers.Default) { CoreLoop(repo.toolbox, emptyList(), CoreLimits(maxTurns = 9), host).run(CoreSession("sys", "do it")) }
            until { File(repo.root, "pid2").let { it.isFile && it.length() > 0 } }
            delay(50)
            job.cancelAndJoin()
        }
        assertFalse(isAlive("pid1") || isAlive("pid2"))
    }
}
