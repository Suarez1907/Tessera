package com.suarez.coder.vps

import com.suarez.coder.vps.core.TreeState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ProjectPathsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var root: File
    private val calls = ArrayList<List<String>>()
    private val project by lazy { ProjectPaths(root, ::git) }

    @Before
    fun aProject() {
        root = tmp.newFolder("work").canonicalFile
        git(listOf("git", "init", "-q"))
        write("src/Main.kt", "val data = File(\"/opt/demo/data\")\nval chats = File(data, \"chat-sessions\")\nval log = \"/var/log/demo/today.log\"\n")
        write("docs/map.md", "The screen is in app/src/home/Screen.kt. Keys are in /home/demo/keys.\n")
        git(listOf("git", "add", "-A"))
        calls.clear()
    }

    private fun write(
        path: String,
        text: String,
    ) = File(root, path).apply { parentFile.mkdirs() }.writeText(text)

    private fun git(args: List<String>): TreeState.Result {
        calls += args
        val process = ProcessBuilder(args).directory(root).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        return TreeState.Result(process.waitFor(), output)
    }

    @Test
    fun whatTheFilesSayIsNamedAsAWholeAndInParts() {
        for (path in listOf("/opt/demo/data", "/var/log/demo/today.log", "/var/log/demo", "/opt/demo/data/chat-sessions", "/home/demo/keys")) {
            assertEquals(setOf(path), project.namedIn("Sohbetler $path."))
        }
    }

    @Test
    fun whatOnlyTheServerKnowsStaysHidden() {
        for (path in listOf(
            "/opt/other/data",
            // The folder is known and the name in it is not.
            "/opt/demo/data/job-47190239c18c",
            "/opt/demo/data/chat-sessions/of-somebody",
            "/root/.ssh/id_rsa",
            // Part of a path in the project, not a path of a server.
            "/home/Screen.kt",
        )) {
            assertEquals(emptySet<String>(), project.namedIn("bkz. $path"))
        }
    }

    @Test
    fun theFolderTheJobWorksInIsNeverShown() {
        write("notes.md", "Look at $root/src/Main.kt and $root\n")
        assertEquals(emptySet<String>(), project.namedIn("bkz. $root/src/Main.kt ve $root"))
    }

    @Test
    fun aFileThatTheJobJustWroteCounts() {
        assertEquals(emptySet<String>(), project.namedIn("/srv/new/place"))
        write("new.conf", "dir=/srv/new/place\n")
        assertEquals(setOf("/srv/new/place"), project.namedIn("/srv/new/place"))
    }

    @Test
    fun textThatIsStillBeingWrittenAsksGitOnce() {
        for (text in listOf("Klasör", "Klasör /opt/de", "Klasör /opt/demo/data", "Klasör /opt/demo/data/chat-sessions")) project.writtenIn(text)
        assertEquals(1, calls.size)
        assertEquals(setOf("/opt/demo/data"), project.writtenIn("/opt/demo/data ve /opt/demo/data/chat-sessions"))
    }

    @Test
    fun nothingIsShownWithoutGit() {
        val broken = ProjectPaths(root) { error("no git") }
        assertEquals(emptySet<String>(), broken.namedIn("/opt/demo/data"))
        assertEquals(emptySet<String>(), broken.writtenIn("/opt/demo/data"))
        assertEquals(emptySet<String>(), ProjectPaths(root) { TreeState.Result(128, "fatal: /opt/demo/data") }.namedIn("/opt/demo/data"))
    }

    @Test
    fun aReplyShowsThemAtOnceAndAfterARestart() {
        val dir = tmp.newFolder("history")

        fun registry() = VpsJobRegistry(store = VpsJobStore(dir).apply { load() }, serverSecrets = listOf("server-sensitive-value"))
        val spec = VpsJobSpec(repo = "owner/repo", baseBranch = "main", newBranch = "fix/test", prompt = "nerede?", apiKey = "model-sensitive-value")
        val before = registry()
        val job = before.create(spec, "job-paths")
        job.projectPaths = project
        val answer = "Sohbetler /opt/demo/data/chat-sessions/ içinde, ben /opt/other/place içindeyim, anahtar server-sensitive-value."
        val shown = "Sohbetler /opt/demo/data/chat-sessions/ içinde, ben [path] içindeyim, anahtar ***."

        fun assertShown(text: String) = assertEquals(shown, text.replace(Regex("anahtar [^.]*\\."), "anahtar ***.")).also { assertFalse(text, "sensitive" in text) }

        job.emit("assistant", JSONObject().put("message", answer))
        assertShown(JSONObject(job.events.last().data).getString("message"))
        job.emit("tool", JSONObject().put("message", answer))
        assertTrue("only what is said to the user", "/opt/demo" !in job.events.last().data)
        before.finish(job, "completed", JSONObject().put("answer", answer).put("summary", answer))
        assertShown(JSONObject(job.events.last().data).getString("answer"))

        val after = registry()
        assertShown(JSONObject(after.readPersistedEvents("job-paths")!!.last().data).getString("answer"))
        assertShown(after.detailJson("job-paths")!!.getString("summary"))
    }
}
