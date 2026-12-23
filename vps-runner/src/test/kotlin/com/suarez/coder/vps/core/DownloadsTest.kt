package com.suarez.coder.vps.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

/** Files that a job only fetched for its own use are no part of its change. */
class DownloadsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var repo: CoreTestRepo
    private lateinit var tree: TreeState

    @Before
    fun setUp() {
        repo = CoreTestRepo(tmp.newFolder("project").canonicalFile)
        repo.write("a.txt", "one\n")
        large("data/old.bin", 6_000_000)
        repo.commit()
        tree = TreeState(repo.root, git = ::git)
    }

    private fun git(args: List<String>): TreeState.Result {
        val p = ProcessBuilder(args).directory(repo.root).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        return TreeState.Result(p.waitFor(), out)
    }

    /** A file of [bytes] that takes no room on the disk. */
    private fun large(
        path: String,
        bytes: Long,
    ) = File(repo.root, path).run {
        parentFile.mkdirs()
        RandomAccessFile(this, "rw").use { it.setLength(bytes) }
    }

    private fun filesOf(snapshot: String): Set<String> = repo.git("ls-tree", "-r", "--name-only", snapshot).lines().filter { it.isNotBlank() }.toSet() - ".gitignore"

    @Test
    fun aDownloadedProgramIsNoChange() {
        repo.write("a.txt", "two\n")
        val before = tree.fingerprint()
        large("tool", 81_000_000)
        large("bin/tool x86.tar.gz", 72_000_000)
        repo.write("small.png", "a picture")

        assertEquals(listOf("a.txt", "small.png"), tree.changedFiles())
        assertEquals(setOf("tool", "bin/tool x86.tar.gz"), tree.leftOut().map { it.path }.toSet())
        assertEquals(setOf("a.txt", "small.png", "data/old.bin"), filesOf(tree.snapshot()!!))
        File(repo.root, "small.png").delete()
        assertEquals("fetching a tool is no edit", before, tree.fingerprint())
    }

    @Test
    fun aFileThatTheWorkerStagedItselfStaysOutToo() {
        large("tool", 7_000_000)
        repo.git("add", "tool")
        assertEquals(emptyList<String>(), tree.changedFiles())
        assertFalse("tool" in filesOf(tree.snapshot()!!))
        assertTrue("the file itself stays", File(repo.root, "tool").isFile)
        assertEquals("the index of the repository is as it was", "tool", repo.git("diff", "--cached", "--name-only").trim())
    }

    @Test
    fun whatTheProjectHadBeforeStaysPartOfIt() {
        large("data/old.bin", 9_000_000)
        assertEquals(listOf("data/old.bin"), tree.changedFiles())
        assertEquals(emptyList<Downloads.Found>(), tree.downloads())
    }

    @Test
    fun aClonedProjectAndInstalledPackagesStayOut() {
        val other = File(repo.root, "obscura").apply { mkdirs() }
        File(other, "README.md").writeText("a tool")
        for (command in listOf(listOf("init", "-q"), listOf("add", "-A"), listOf("-c", "user.name=o", "-c", "user.email=o@localhost", "-c", "commit.gpgsign=false", "commit", "-q", "-m", "o"))) {
            assertEquals(0, ProcessBuilder(listOf("git") + command).directory(other).start().waitFor())
        }
        repo.write("web/node_modules/left-pad/index.js", "x")
        repo.write(".venv/pyvenv.cfg", "home = /usr/bin")
        repo.write(".venv/lib/site.py", "x")
        repo.write("a.txt", "two\n")

        assertEquals(listOf("a.txt"), tree.changedFiles())
        assertEquals(setOf("obscura", "web/node_modules", ".venv"), tree.downloads().map { it.path }.toSet())
        assertEquals("nobody misses packages in a repository", listOf("obscura"), tree.leftOut().map { it.path })
        assertEquals(setOf("a.txt", "data/old.bin"), filesOf(tree.snapshot()!!))
    }

    @Test
    fun aFileThatTheUserNamesGetsInUnlessGitHubRefusesIt() {
        large("models/scorer.onnx", 30_000_000)
        large("models/huge.onnx", 120_000_000)
        tree.wanted = { Downloads.isNamedIn("models/scorer.onnx ve huge.onnx dosyalarını da ekle", it) }
        assertEquals(listOf("models/scorer.onnx"), tree.changedFiles())
        val found = tree.leftOut().single()
        assertEquals(Downloads.Kind.TOO_LARGE_FOR_GITHUB, found.kind)
        assertEquals("PR'a koymadım: `models/huge.onnx` (120 MB; GitHub bu boyutu almıyor). Depoyu kalıcı olarak şişirirdi.", Downloads.noteForUser(listOf(found)))
        assertNotNull(tree.snapshot())
    }

    @Test
    fun aToolThatIsOnlyTalkedAboutIsNotAskedFor() {
        val words = "https://github.com/x/obscura/releases/download/v1/obscura.tar.gz adresindeki obscura aracını kur ve onunla sayfayı aç"
        assertFalse(Downloads.isNamedIn(words, "obscura"))
        assertFalse(Downloads.isNamedIn(words, "obscura.tar.gz"))
        assertFalse(Downloads.isNamedIn("old-scorer.onnx kalsın", "scorer.onnx"))
        assertFalse(Downloads.isNamedIn("scorer.onnx.txt dosyasını yaz", "scorer.onnx"))
        assertFalse(Downloads.isNamedIn("", "scorer.onnx"))

        assertTrue(Downloads.isNamedIn("./obscura dosyasını PR'a ekle", "obscura"))
        assertTrue(Downloads.isNamedIn("tools/obscura da girsin.", "tools/obscura"))
        assertTrue(Downloads.isNamedIn("modeli de ekle: `scorer.onnx`.", "ml/scorer.onnx"))
        assertTrue(Downloads.isNamedIn("scorer.onnx'i ekle", "scorer.onnx"))
    }

    /** What the note tells the user to write has to work. */
    @Test
    fun theSentenceInTheNoteGetsTheFileIn() {
        for (path in listOf("obscura", "bin/obscura", "obscura.tar.gz", ".tool")) {
            val note = Downloads.noteForUser(listOf(Downloads.Found(path, Downloads.Kind.LARGE_FILE, 81_525_848)))
            assertTrue(note, "82 MB" in note)
            assertTrue(note, Downloads.isNamedIn(note.substringAfter("örneğin: \"").substringBefore('"'), path))
        }
    }

    @Test
    fun aSubmoduleOfTheProjectIsNoDownload() {
        File(repo.root, "lib/.git").apply { parentFile.mkdirs() }.writeText("gitdir: x")
        repo.write(".gitmodules", "[submodule \"lib\"]\n\tpath = lib\n\turl = https://example.com/lib\n")
        assertEquals(emptyList<Downloads.Found>(), Downloads.among(repo.root, listOf("lib")))
        assertEquals(Downloads.Kind.REPOSITORY, Downloads.among(repo.root, listOf("data/")).single().kind)
    }
}
