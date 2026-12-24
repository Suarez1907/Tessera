package com.suarez.coder.vps.colab

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** Signing in to Google Colab and working on its machines, with a stand-in for Google's program. */
class ColabTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val fake by lazy { FakeColab(tmp.newFolder("google")) }
    private val worktree by lazy { tmp.newFolder("worktree") }
    private val opened = ArrayList<Colab>()

    @After
    fun close() = opened.forEach { it.closeAll() }

    private fun colab(
        nowMs: () -> Long = System::currentTimeMillis,
        idleMs: Long = 600_000L,
        tickMs: Long = 600_000L,
    ) = fake.colab(nowMs, idleMs, tickMs).also { opened += it }

    private fun toolOf(
        colab: Colab,
        owner: String = "chat",
    ) = ColabTool(colab, owner, worktree, files = { worktree.walkTopDown().filter { it.isFile && ".git" !in it.path }.map { it.relativeTo(worktree).path }.toList() }, pollSec = 1)

    private fun ColabTool.call(vararg args: Pair<String, Any>) = use(JSONObject().apply { args.forEach { (key, value) -> put(key, value) } })

    private fun write(
        path: String,
        text: String,
    ) = File(worktree, path).apply { parentFile.mkdirs() }.also { it.writeText(text) }

    private fun until(what: () -> Boolean) {
        val end = System.currentTimeMillis() + 20_000
        while (!what()) {
            assertTrue("it takes too long", System.currentTimeMillis() < end)
            Thread.sleep(20)
        }
    }

    private fun Colab.state() = toJson().getString("state")

    @Test
    fun theUserSignsInWithTheCodeThatGoogleShows() {
        val colab = colab()
        assertEquals("OFF", colab.state())
        assertFalse("nobody asked for a code", colab.enter("4/good"))
        colab.connect()
        until { colab.state() == "WAITING" }
        val address = colab.toJson().getString("address")
        assertTrue(address, "colaboratory" in address && "userinfo.email" in address && address.endsWith("&state=s"))
        assertFalse("it does not ask for more than it needs: $address", "cloud-platform" in address || "drive" in address)

        assertTrue(colab.enter("4/bad"))
        until { colab.state() == "FAILED" }
        assertEquals("Kod geçersiz ya da süresi dolmuş. Yeniden bağlan ve yeni kodu gir.", colab.toJson().getString("problem"))

        colab.connect()
        until { colab.state() == "WAITING" }
        assertFalse(colab.enter("two words"))
        assertTrue("the whole address of the page does as well", colab.enter("https://sdk.cloud.google.com/authcode.html?state=s&code=4%2Fgood&scope=x"))
        until { colab.isConnected }
        val on = colab.toJson()
        assertEquals("someone@example.com", on.getString("email"))
        assertEquals(200.0, on.getDouble("balance"), 0.0)

        assertTrue("it lasts", colab().isConnected)
        colab.disconnect()
        assertFalse(colab.isConnected || colab().isConnected)
        assertEquals("", colab.toJson().getString("email"))
    }

    @Test
    fun aSignInThatIsGivenUpEnds() {
        val colab = colab()
        colab.connect()
        until { colab.state() == "WAITING" }
        colab.disconnect()
        Thread.sleep(300)
        assertEquals("OFF", colab.state())
    }

    @Test
    fun filesGoThereAndResultsComeBack() {
        fake.signedIn()
        val tool = toolOf(colab())
        write("train.sh", "#!/bin/sh\nmkdir -p out && cat data/ç.txt data/ç.txt > out/model.txt\n").setExecutable(true)
        write("data/ç.txt", "weights ")
        write("${"long/".repeat(30)}name.txt", "far")
        write(".env", "KEY=1")
        val first = tool.call("machine" to "t4", "command" to "./train.sh && ls -a && cat long/*/*/*/*/*/*/*/*/*/*/*/*/*/*/*/*/*/*/*/*/*/*/*/*/*/*/*/*/*/name.txt", "send" to JSONArray(listOf(".")), "fetch" to JSONArray(listOf("out", "no/such")))
        assertTrue(first.text, first.text.startsWith("exit=0 after ") && " on t4 (0.00 units so far, 200 left)\n" in first.text && "far" in first.text)
        assertFalse(first.text, ".env\n" in first.text)
        assertTrue(first.text, "[harness] In the worktree now (0.0 MB): out/model.txt\n[harness] Not on the machine: no/such\n[harness] Not sent, because such files hold keys: .env" in first.text)
        assertEquals("weights weights ", File(worktree, "out/model.txt").readText())
        assertNull("it was no build", first.check)

        // Only what changed goes there again, and what is gone here goes there too.
        File(worktree, "data/ç.txt").delete()
        write("new.txt", "n")
        val sentBefore = File(fake.work, "train.sh").lastModified()
        val second = tool.call("command" to "find . -type f | sort | head -3; exit 3", "send" to ".")
        assertTrue(second.text, second.text.startsWith("exit=3 ") && "./long/" in second.text && "./new.txt" in second.text && "ç.txt" !in second.text)
        assertEquals(sentBefore, File(fake.work, "train.sh").lastModified())
        assertEquals("the chat keeps its machine", 1, fake.calls.count { it.startsWith("new ") })

        assertTrue(tool.call("command" to "ls", "send" to "../outside.txt").text.startsWith("ERROR: not in the worktree: ../outside.txt"))
        assertTrue(tool.call("command" to "ls", "machine" to "cray").text.startsWith("ERROR: there is no machine 'cray'. Machines: cpu, "))
        val refused = toolOf(colab(), "other").call("command" to "ls", "machine" to "a100").text
        assertEquals("ERROR: Google gave no a100 machine: Backend rejected accelerator 'A100'. Try a different one.", refused)
    }

    @Test
    fun aBuildOfTheWholeTreeCountsAsACheck() {
        fake.signedIn()
        val tool = toolOf(colab())
        write("test.py", "import sys; print('ran'); sys.exit(int(open('code').read()))")
        write("code", "1")
        write("pytest", "#!/bin/sh\nexec python3 test.py\n").setExecutable(true)
        val command = "export PATH=\$PWD:\$PATH; pytest | tail -5"
        assertEquals("the pipe does not hide it", false, tool.call("command" to command, "send" to ".").check)
        write("code", "0")
        assertNull("only the whole tree says something about it", tool.call("command" to command, "send" to "code").check)
        assertEquals(true, tool.call("command" to command, "send" to ".").check)
        assertNull("it could not even start", tool.call("command" to "pytest-3; exit 127", "send" to ".").check)
    }

    @Test
    fun aLongCommandIsWaitedForAndCanBeEnded() {
        fake.signedIn()
        val tool = toolOf(colab())
        assertEquals("Nothing runs, and there is no machine. 200.0 compute units are left. One job may use 10.0, this one used 0.00.", tool.call().text)
        assertTrue("a question about the units takes no machine", fake.machines.isEmpty())
        val begun = tool.call("command" to "echo begun; while [ ! -f go ]; do sleep 0.05; done; echo over > result", "fetch" to "result", "minutes" to 0.01).text
        assertTrue(begun, begun.startsWith("still running after ") && begun.endsWith("\nbegun"))
        assertTrue(tool.call("command" to "ls").text.startsWith("ERROR: the command before this one still runs."))
        // The next message of the chat has a tool of its own, and finds what runs.
        File(fake.work, "go").writeText("")
        val ended = tool.call().text
        assertTrue(ended, ended.startsWith("exit=0 ") && "In the worktree now (0.0 MB): result" in ended)
        assertTrue(tool.call().text.startsWith("Nothing runs on the cpu machine. 200.0 compute units are left."))

        tool.call("command" to "echo \$\$ > pid; sleep 60", "minutes" to 0.01)
        val stopped = tool.call("stop" to true).text
        assertTrue(stopped, stopped.startsWith("exit=137 ") && " stopped" in stopped)
        val pid = File(fake.work, "pid").readText().trim()
        until { !ProcessHandle.of(pid.toLong()).map { it.isAlive }.orElse(false) }
    }

    @Test
    fun aConnectionThatFailsIsTriedAgainAndStartsNothingTwice() {
        fake.signedIn()
        val tool = toolOf(colab())
        write("a.txt", "a")
        val execs = { fake.calls.count { it.startsWith("exec ") } }
        // The command ran, but nobody heard of it.
        fake.set("lostAnswers" to 1)
        val once = tool.call("command" to "echo ran >> log; cat log a.txt", "send" to "a.txt").text
        assertTrue(once, once.startsWith("exit=0 after 0 s on cpu ") && once.endsWith("\nran\na"))
        assertEquals(2, execs())
        // The last try is the patient one.
        fake.set("connectSec" to 60)
        assertTrue(tool.call("command" to "cat log").text.endsWith("\nran"))
        assertEquals(5, execs())
    }

    @Test
    fun aMachineThatStaysSilentIsNoReasonToBeginAnew() {
        fake.signedIn()
        val tool = toolOf(colab())
        fake.set("lostAnswers" to 3)
        val silent = tool.call("command" to "echo ran >> log; cat log").text
        assertEquals("The connection to the machine fails right now (RuntimeError: Connection was lost.). What runs there goes on. Call run_on_colab without a command to wait for it.", silent)
        val found = tool.call().text
        assertTrue(found, found.startsWith("exit=0 after 0 s ") && found.endsWith("\nran"))

        fake.set("connectSec" to 600)
        assertTrue(tool.call("command" to "echo again").text.startsWith("The connection to the machine fails right now "))
        fake.set("connectSec" to 0)
        assertEquals("ERROR: the command never got to the machine. Run it again.", tool.call().text)
        assertTrue(tool.call("command" to "echo again").text.endsWith("\nagain"))
    }

    @Test
    fun aLongLogIsKeptWhole() {
        fake.signedIn()
        val text = toolOf(colab()).call("command" to "printf 'a\\rb\\rc\\n'; seq 1 20000").text
        assertTrue(text, "\nc\n1\n2\n" in text && text.contains("\n20000\n[harness] Full output: .tessera/tmp/colab-1.log"))
        assertTrue(text.length < 20_000)
        assertEquals(20_001, File(worktree, ".tessera/tmp/colab-1.log").readText().count { it == '\n' })
    }

    @Test
    fun aJobStopsAtItsLimit() {
        fake.signedIn()
        val now = AtomicLong(1_800_000_000_000L)
        val colab = colab(nowMs = now::get)
        colab.limitJobs(1.0)
        val tool = toolOf(colab)
        tool.call("command" to "true", "machine" to "l4")
        until { colab.rateOf(ColabMachine.L4) == 1.9 }
        now.addAndGet(60 * 60_000L)
        assertEquals(1.9, colab.toJson().getDouble("month"), 0.001)
        assertTrue(tool.call("command" to "true").text.startsWith("ERROR: this job has used the 1.0 compute units"))
        assertTrue("another message of the chat begins at zero", toolOf(colab).call("command" to "true").text.startsWith("exit=0 "))

        fake.set("balance" to 0)
        now.addAndGet(120_000L)
        assertEquals("ERROR: the account has no compute units left.", toolOf(colab, "other").call("command" to "true").text)
    }

    @Test
    fun machinesGoBackWhenNobodyUsesThem() {
        fake.signedIn()
        val colab = colab(idleMs = 0L, tickMs = 50L)
        toolOf(colab).call("command" to "true")
        Thread.sleep(300)
        assertEquals("a job that runs keeps its machine", 1, fake.machines.size)
        colab.jobEnded("chat", stays = true)
        until { fake.machines.isEmpty() }
        assertNull(colab.leaseOf("chat"))

        val patient = colab()
        fun ended(
            machine: String,
            command: String,
            stays: Boolean,
        ) {
            toolOf(patient).call("command" to command, "machine" to machine, "minutes" to 0.01)
            patient.jobEnded("chat", stays)
        }
        ended("t4", "true", stays = true)
        Thread.sleep(300)
        assertEquals("it waits for the next message", 1, fake.machines.size)
        ended("t4", "sleep 30", stays = true)
        until { fake.machines.isEmpty() }
        ended("h100", "true", stays = true)
        until { fake.machines.isEmpty() }
        ended("cpu", "true", stays = false)
        until { fake.machines.isEmpty() }
    }

    @Test
    fun machinesOfAnEarlierRunnerAndLostOnesAreSeenTo() {
        fake.signedIn()
        File(fake.account.parentFile, "machines.json").writeText("""{"tessera-0a1b2c3d":"T4","my-own":"T4"}""")
        val colab = colab()
        until { fake.machines.keys == setOf("my-own") }
        val tool = toolOf(colab)
        tool.call("command" to "true", "machine" to "t4")
        fake.lose()
        assertTrue(tool.call("command" to "true").text.startsWith("ERROR: the machine is gone, with the files on it."))
        write("a.txt", "a")
        assertTrue("a new one gets every file again", "a.txt" in tool.call("command" to "ls", "send" to ".").text)

        colab.closeAll()
        assertEquals("none outlives the runner", emptyMap<String, Any>(), fake.machines)
    }

    @Test
    fun aGoogleSessionThatEndedIsNamed() {
        fake.signedIn()
        val colab = colab()
        fake.set("signedOut" to true)
        assertTrue(toolOf(colab).call("command" to "true").text.startsWith("ERROR: the user is signed out of Google Colab."))
        assertEquals("Google oturumu kapanmış. Yeniden bağlan.", colab.toJson().getString("problem"))
        assertFalse(colab().isConnected)
    }

    @Test
    fun anArchiveFromAMachineWritesOnlyWhereItMay() {
        val evil = tmp.newFile("evil.tgz")
        val script =
            "import tarfile,io,sys\nt=tarfile.open(sys.argv[1],'w:gz',format=tarfile.GNU_FORMAT)\n" +
                "def add(n,**k):\n i=tarfile.TarInfo(n); i.size=0 if k else 2\n for a,b in k.items(): setattr(i,a,b)\n t.addfile(i, None if k else io.BytesIO(b'ok'))\n" +
                "add('../up'); add('/etc/x'); add('.git/config'); add('link',type=tarfile.SYMTYPE,linkname='/etc'); add('link/y'); add('a/b')\nt.close()\n"
        assertEquals(0, ProcessBuilder("python3", "-c", script, evil.path).inheritIO().start().waitFor())
        val names = ArrayList<String>()
        TarGz.read(evil, 1_000) { names += it; null }
        assertEquals("a link is not taken", listOf("../up", "/etc/x", ".git/config", "link/y", "a/b"), names)
        assertTrue(runCatching { TarGz.read(evil, 5) { null } }.exceptionOrNull()?.message.orEmpty().startsWith("more than "))
    }
}
