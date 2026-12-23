package com.suarez.coder.vps.core

import com.suarez.coder.vps.VpsLocalTools
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList

/** The browser is played by the command runner here: it writes a file as its picture and reports a page without faults. */
class PageViewTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var root: File
    private val looks = CopyOnWriteArrayList<List<String>>()
    private val shot = byteArrayOf(1, 2, 3)

    @Before
    fun setUp() {
        root = folder.newFolder("repo").canonicalFile
        File(root, "index.html").writeText("<h1>x</h1>")
    }

    private fun tools(shell: VpsLocalTools.ShellRunner = VpsLocalTools.DefaultShellRunner) =
        VpsLocalTools(
            root = root,
            commandRunner = { args, _ ->
                if (args.first() == "python3") {
                    looks += args.drop(2)
                    File(args[4]).writeBytes(shot)
                    VpsLocalTools.CommandResult(0, """{"ok":true,"consoleErrors":[],"pageErrors":[],"httpFailures":[],"overflowX":false,"overflowY":false,"offenders":[]}""")
                } else {
                    VpsLocalTools.CommandResult(0, "")
                }
            },
            shellRunner = shell,
            envProvider = { null },
            toolLookup = { it == "playwright" },
        )

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    @Test
    fun aFileIsOpenedAsItIs() {
        val view = PageView(root, tools()).open("index.html", width = 390)
        assertTrue(view.report, view.report.startsWith("verify_web_ui OK"))
        assertArrayEquals(shot, view.shot)
        assertTrue(looks.single()[0].endsWith("/index.html"))
        assertEquals("390", looks.single()[3])
        assertTrue(PageView(root, tools()).open("index.html", 390, serve = "npm start").report.startsWith("ERROR: serve goes with an address"))
    }

    @Test
    fun theServerRunsOnlyForTheLook() {
        val port = freePort()
        val commands = CopyOnWriteArrayList<String>()
        var wasUpDuringTheLook = false
        val shell =
            VpsLocalTools.ShellRunner { command, _, _ ->
                commands += command
                Thread.sleep(300)
                ServerSocket(port, 5, InetAddress.getByName("127.0.0.1")).use { Thread.sleep(60_000) }
                VpsLocalTools.CommandResult(0, "")
            }
        val view = PageView(root, tools(shell)).open("http://localhost:$port/", 1_280, serve = "npm run dev")
        wasUpDuringTheLook = looks.size == 1

        assertTrue(view.report, view.report.startsWith("verify_web_ui OK"))
        assertTrue(wasUpDuringTheLook)
        assertTrue(commands.single(), commands.single().endsWith("npm run dev"))
        ServerSocket(port, 5, InetAddress.getByName("127.0.0.1")).close()
    }

    @Test
    fun aServerThatEndsShowsWhy() {
        val view = PageView(root, tools()).open("http://localhost:${freePort()}/", 1_280, serve = "echo 'Error: port is taken'; exit 1")
        assertTrue(view.report, view.report.startsWith("ERROR: the server ended.") && "port is taken" in view.report)
        assertNull(view.shot)
        assertEquals(0, looks.size)
    }

    @Test
    fun aServerThatNeverAnswersIsStopped() {
        val started = System.nanoTime()
        val view = PageView(root, tools(), startLimitMs = 400).open("http://localhost:${freePort()}/", 1_280, serve = "echo compiling; sleep 30")
        assertTrue(view.report, "did not answer" in view.report && "compiling" in view.report)
        assertTrue("it was waited for", System.nanoTime() - started < 10_000_000_000)
    }

    @Test
    fun anotherServerOnTheSamePortIsNotTakenForTheOwnOne() {
        ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { other ->
            val view = PageView(root, tools()).open("http://localhost:${other.localPort}/", 1_280, serve = "npm run dev")
            assertTrue(view.report, view.report.startsWith("ERROR: something else already answers"))
        }
    }

    @Test
    fun aCommandThatIsNotAllowedDoesNotRunHereEither() {
        val view = PageView(root, tools()).open("http://localhost:${freePort()}/", 1_280, serve = "cat /etc/passwd")
        assertTrue(view.report, view.report.startsWith("BLOCKED"))
    }
}
