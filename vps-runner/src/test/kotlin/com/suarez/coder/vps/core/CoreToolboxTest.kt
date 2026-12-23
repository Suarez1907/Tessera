package com.suarez.coder.vps.core

import com.suarez.coder.prompt.InMemorySecretMasker
import com.suarez.coder.vps.web.OpenWebSearch
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CoreToolboxTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val repo by lazy { CoreTestRepo(tmp.newFolder("wt").canonicalFile) }

    private fun bigKotlinFile(): String =
        buildString {
            append("package a\n\nclass Big {\n")
            for (i in 1..400) append("    fun f$i(): Int {\n        return $i\n    }\n")
            append("}\n")
        }

    @Test
    fun aLongFileComesAsAMapAndItsFunctionsOneByOne() {
        repo.write("src/Big.kt", bigKotlinFile())
        val session = repo.session()
        val map = repo.call(session, "read_file", "path" to "src/Big.kt")
        assertTrue(map.take(200), map.startsWith("FILE src/Big.kt (lines 1-40 of 1204)"))
        assertTrue(map.contains("declarations with their line numbers"))
        assertTrue(map.length < 20_000)
        assertEquals(
            "FILE src/Big.kt (lines 1000-1002 of 1204)\n1000|    fun f333(): Int {\n1001|        return 333\n1002|    }",
            repo.call(session, "read_file", "path" to "src/Big.kt", "symbol" to "f333"),
        )
        assertTrue(repo.call(session, "read_file", "path" to "src/Big.kt", "start_line" to 500, "end_line" to 502).contains("\n502|"))
        assertTrue(repo.call(session, "read_file", "path" to "src/Big.kt", "symbol" to "nope").startsWith("ERROR: no declaration named 'nope'"))
    }

    @Test
    fun aShortFileComesWhole() {
        repo.write("a.txt", "one\ntwo\n")
        val session = repo.session()
        assertEquals("FILE a.txt (lines 1-2 of 2)\n1|one\n2|two", repo.call(session, "read_file", "path" to "a.txt"))
        assertEquals("reading twice is fine", repo.call(session, "read_file", "path" to "a.txt"), repo.call(session, "read_file", "path" to "a.txt"))
    }

    @Test
    fun aWrongPathGetsASuggestion() {
        repo.write("core/src/main/Foo.kt", "class Foo\n")
        val session = repo.session()
        assertTrue(repo.call(session, "read_file", "path" to "src/Foo.kt").contains("Did you mean: core/src/main/Foo.kt?"))
        assertTrue(repo.call(session, "read_file", "path" to "../../etc/passwd").contains("outside the worktree"))
    }

    @Test
    fun searchSurvivesABrokenRegex() {
        repo.write("a.kt", "fun run(x: Int) = 1\nval Foo = 2\n")
        val session = repo.session()
        val hit = repo.call(session, "rg_search", "pattern" to "run(")
        assertTrue(hit, hit.contains("a.kt\n1:fun run(x: Int) = 1"))
        assertTrue(hit, hit.contains("not a valid regex"))
        assertTrue(repo.call(session, "rg_search", "pattern" to "foo").contains("Ignoring case it matches in: a.kt"))
        assertEquals("NO MATCHES for 'zzz'.", repo.call(session, "rg_search", "pattern" to "zzz"))
    }

    @Test
    fun aBroadSearchShowsEveryFileBeforeItShowsEveryLine() {
        for (n in 1..6) repo.write("f$n.txt", (1..50).joinToString("\n") { "needle $it in file $n " + "x".repeat(60) })
        val hits = repo.call(repo.session(), "rg_search", "pattern" to "needle")
        assertTrue("${hits.length}", hits.length < 9_500)
        for (n in 1..6) assertTrue("file $n", hits.contains("f$n.txt\n1:needle 1 in file $n"))
        assertTrue(hits.contains("more lines in this file]"))

        for (n in 1..200) repo.write("many/g$n.txt", (1..4).joinToString("\n") { "needle $it " + "y".repeat(60) })
        val many = repo.call(repo.session(), "rg_search", "pattern" to "needle", "path" to "many")
        assertTrue("${many.length}", many.length < 11_000)
        assertTrue(many.takeLast(300), many.contains("it also matches in many/g") && many.contains("more files"))
    }

    @Test
    fun aLineLimitIsNotALineNumber() {
        repo.write("long.txt", (1..900).joinToString("\n") { "line $it" })
        val session = repo.session()
        val call = ToolCallNormalizer.normalize(CoreToolCall("c", "read_file", JSONObject().put("path", "long.txt").put("offset", 500).put("limit", 3)))
        assertEquals("FILE long.txt (lines 500-502 of 900)\n500|line 500\n501|line 501\n502|line 502\n... [398 more lines; pass start_line=503 to go on]", repo.toolbox.execute(call, session).text)
    }

    @Test
    fun editsAndWritesAreTracked() {
        repo.write("a.kt", "fun a() {\n}\n")
        repo.commit()
        val session = repo.session()
        assertTrue(repo.call(session, "edit_file", "path" to "a.kt", "old_string" to "fun a() {", "new_string" to "fun b() {").startsWith("OK: edited a.kt at line 1"))
        assertTrue(repo.call(session, "write_file", "path" to "x/b.kt", "content" to "class B {\n").contains("WARNING: Brackets are now unbalanced"))
        assertEquals(2, session.work.editSeq)
        assertEquals(setOf("a.kt", "x/b.kt"), session.work.editedFiles)
        assertEquals(listOf("a.kt", "x/b.kt"), repo.toolbox.changedPaths())
    }

    @Test
    fun aFileThatIsNoTextIsLeftAlone() {
        val picture = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0, 0, 1)
        val latin = "naam = \"caf\u00e9\"\n".toByteArray(Charsets.ISO_8859_1)
        File(repo.root, "logo.png").writeBytes(picture)
        File(repo.root, "old.properties").writeBytes(latin)
        val session = repo.session()

        val shown = repo.call(session, "read_file", "path" to "logo.png")
        assertTrue(shown, shown.contains("logo.png is a binary file (7 bytes)"))
        val edited = repo.call(session, "edit_file", "path" to "old.properties", "old_string" to "naam", "new_string" to "name")
        assertTrue(edited, edited.startsWith("ERROR: old.properties not changed: it is no UTF-8 text"))
        assertTrue(File(repo.root, "old.properties").readBytes().contentEquals(latin))
    }

    @Test
    fun aLineLongerThanAWholeAnswerDoesNotHideTheLinesAfterIt() {
        repo.write("bundle.js", "var a=1;" + "x".repeat(50_000) + "\nlast()\n")
        val text = repo.call(repo.session(), "read_file", "path" to "bundle.js")
        assertTrue(text.takeLast(200), text.length < 11_000 && text.endsWith("... [40008 more characters in this line; cut -c in run_shell shows them]\n2|last()"))
    }

    @Test
    fun aLongFileIsNotOverwrittenWithAStub() {
        repo.write("Big.kt", bigKotlinFile())
        val session = repo.session()
        assertTrue(repo.call(session, "write_file", "path" to "Big.kt", "content" to "class Big\n").contains("overwrite=true"))
        assertTrue(repo.read("Big.kt").contains("f400"))
        assertTrue(repo.call(session, "write_file", "path" to "Big.kt", "content" to "class Big\n", "overwrite" to true).startsWith("OK"))
        assertTrue(repo.call(session, "write_file", "path" to "New.kt", "content" to "class A {\n    // ... rest of the class\n}\n").startsWith("ERROR"))
    }

    @Test
    fun aFileWrittenWithoutAPathIsNotLost() {
        val session = repo.session()
        val text = "class Card\n"
        val answer = repo.call(session, "write_file", "content" to text)
        assertTrue(answer, answer.startsWith("ERROR: path is missing. Your content is kept"))
        assertTrue(repo.call(session, "write_file", "path" to "ui/Card.kt").startsWith("OK: created ui/Card.kt"))
        assertEquals(text, repo.read("ui/Card.kt"))
        assertEquals("ERROR: content is missing.", repo.call(session, "write_file", "path" to "ui/Other.kt"))
        assertEquals("ERROR: path is missing.", repo.call(session, "edit_file", "old_string" to "class Card", "new_string" to "class Tile"))
    }

    @Test
    fun anEditWithoutAPathGoesToTheOnlyFileWithItsText() {
        val line = "    val limit = readLimit(\"cards\")"
        repo.write("ui/Card.kt", "class Card {\n$line\n}\n")
        repo.write("ui/Other.kt", "class Other\n")
        val session = repo.session()
        val answer = repo.call(session, "edit_file", "old_string" to line, "new_string" to "    val limit = 3")
        assertEquals("OK: edited ui/Card.kt at line 2 (path was missing; only this file has the text).", answer)
        assertEquals("class Card {\n    val limit = 3\n}\n", repo.read("ui/Card.kt"))

        repo.write("ui/Card.kt", "class Card {\n$line\n}\n")
        repo.write("ui/Other.kt", "class Other {\n$line\n}\n")
        assertEquals("two files have it", "ERROR: path is missing.", repo.call(session, "edit_file", "old_string" to line, "new_string" to "    val limit = 3"))
    }

    private fun edit(
        old: String,
        new: String,
        oldKey: String = "old_string",
    ) = JSONObject().put(oldKey, old).put("new_string", new)

    @Test
    fun severalEditsGoIntoOneCallAndTheOnesThatFitAreKept() {
        repo.write("a.txt", "one\ntwo\nthree\n")
        val session = repo.session()

        val all = repo.call(session, "edit_file", "path" to "a.txt", "edits" to JSONArray(listOf(edit("one", "1"), edit("1\ntwo", "1\n2"))))
        assertEquals("OK: made 2 edits in a.txt, the first at line 1.", all)
        assertEquals("1\n2\nthree\n", repo.read("a.txt"))

        val some = repo.toolbox.execute(CoreToolCall("c", "edit_file", JSONObject().put("path", "a.txt").put("edits", JSONArray(listOf(edit("four", "4"), edit("three", "3"))))), session)
        assertTrue(some.text, some.text.startsWith("PARTLY DONE: 1 of 2 edits are in a.txt. Send only what is missing again.\nedit 1: old_string is not in the file."))
        assertEquals("a check in the same reply would test half a change", "a.txt", some.failedEditPath)
        assertEquals("1\n2\n3\n", repo.read("a.txt"))

        val seq = session.work.editSeq
        assertTrue(repo.call(session, "edit_file", "path" to "a.txt", "edits" to JSONArray(listOf(edit("x", "y"), edit("z", "y")))).startsWith("ERROR: a.txt not changed: edit 1: "))
        assertEquals(seq, session.work.editSeq)
    }

    @Test
    fun editsWithNothingLeftToDoAreNoFailure() {
        repo.write("a.txt", "import a\nimport c\n\nrun(first)\nrun(second)\n")
        val session = repo.session()
        val whole = edit("run(first)\nrun(second)", "run(first, 1)\nrun(second, 2)")
        val partOfIt = edit("run(second)", "run(second, 2)")
        val same = edit("import c", "import c")

        val done = repo.toolbox.execute(CoreToolCall("c", "edit_file", JSONObject().put("path", "a.txt").put("edits", JSONArray(listOf(whole, partOfIt, same)))), session)
        assertEquals("OK: edited a.txt at line 4 (2 of 3 edits had nothing left to change).", done.text)
        assertEquals(null, done.failedEditPath)
        assertEquals("import a\nimport c\n\nrun(first, 1)\nrun(second, 2)\n", repo.read("a.txt"))

        // That text has been in the file before this call, so nobody knows whether the edit was meant for it.
        val unsure = repo.toolbox.execute(CoreToolCall("c", "edit_file", JSONObject().put("path", "a.txt").put("edits", JSONArray(listOf(edit("import a", "import b"), edit("third()", "run(second, 2)"))))), session)
        assertTrue(unsure.text, unsure.text.startsWith("PARTLY DONE: 1 of 2 edits are in a.txt."))
        assertTrue(repo.call(session, "edit_file", "path" to "a.txt", "edits" to JSONArray(listOf(same, same))).startsWith("ERROR: a.txt not changed: edit 1: old_string and new_string are the same"))
    }

    @Test
    fun aListOfEditsIsUnderstoodHoweverAModelWritesIt() {
        repo.write("a.txt", "one\ntwo\n")
        val session = repo.session()
        val both = JSONObject().put("path", "a.txt").put("old_string", "one").put("new_string", "1").put("edits", JSONArray(listOf(edit("one", "1"), edit("two", "2"))).toString())
        assertEquals("OK: made 2 edits in a.txt, the first at line 1.", repo.toolbox.execute(CoreToolCall("c", "edit_file", both), session).text)
        val aliases = CoreToolCall("c", "str_replace", JSONObject().put("file_path", "a.txt").put("edits", JSONArray(listOf(edit("1", "one", "old_str")))))
        assertEquals("OK: edited a.txt at line 1.", repo.toolbox.execute(ToolCallNormalizer.normalize(aliases), session).text)
        assertEquals("one\n2\n", repo.read("a.txt"))
    }

    @Test
    fun aShellEditMakesTheLastCheckStale() {
        repo.gradlew("exit 0")
        repo.write("a.txt", "one\n")
        repo.commit()
        val session = repo.session()
        repo.call(session, "run_shell", "command" to "./gradlew :core:test")
        assertTrue(session.work.green)
        repo.call(session, "run_shell", "command" to "git status && cat a.txt")
        assertTrue("reading changes nothing", session.work.green)
        repo.call(session, "run_shell", "command" to "sed -i 's/one/two/' a.txt")
        assertFalse(session.work.green)
        repo.call(session, "run_shell", "command" to "sed -i 's/two/three/' a.txt && ./gradlew :core:test")
        assertTrue("the check ran after the edit of the same line", session.work.green)
    }

    @Test
    fun readOnlyJobsCannotWrite() {
        val toolbox = CoreToolbox(repo.root, repo.tools, readOnly = true)
        val session = repo.session()
        val names = (0 until toolbox.definitions.length()).map { toolbox.definitions.getJSONObject(it).getJSONObject("function").getString("name") }
        assertEquals(listOf("read_file", "rg_search", "finish"), names)
        assertTrue(toolbox.execute(CoreToolCall("1", "run_shell", JSONObject().put("command", "touch x")), session).text.contains("only reads"))
    }

    @Test
    fun theInternetAndTheBrowserAreOfferedOnlyWhereTheyExist() {
        val web = WebTools(OpenWebSearch({ error("no source is asked here") }))
        val pages = PageView(repo.root, repo.tools)
        assertEquals(setOf("web_search", "web_fetch", "view_page"), CoreToolbox(repo.root, repo.tools, web = web, pages = pages).names - repo.toolbox.names)
        assertEquals(setOf("read_file", "rg_search", "web_search", "web_fetch", "finish"), CoreToolbox(repo.root, repo.tools, readOnly = true, web = web, pages = pages).names)

        val session = repo.session()
        assertTrue(repo.call(session, "web_search", "query" to "x").contains("no access to the internet"))
        assertTrue(repo.call(session, "web_fetch", "url" to "https://example.com").contains("no access to the internet"))
        assertTrue(repo.call(session, "view_page", "target" to "a.html").contains("no browser"))
        assertEquals("a.html · 390 px", repo.toolbox.targetOf(CoreToolCall("1", "view_page", JSONObject().put("target", "a.html").put("width", 390))))
    }

    @Test
    fun aPictureIsShownAndNotReadAsText() {
        File(repo.root, "shot.png").writeBytes(pictureOf(40, 60))
        repo.write("not.png", "just text\n")

        val shot = repo.toolbox.execute(CoreToolCall("c", "view_image", JSONObject().put("file_path", "shot.png")).let(ToolCallNormalizer::normalize), repo.session())
        assertEquals("PICTURE shot.png (40 x 60, 1 KB)", shot.text)
        assertEquals("image/png", shot.picture!!.mime)

        val text = repo.toolbox.execute(CoreToolCall("c", "read_file", JSONObject().put("path", "not.png")), repo.session())
        assertTrue(text.text, text.text.contains("just text"))
        assertEquals(null, text.picture)
    }

    @Test
    fun aJobCanForbidFilesAndCommands() {
        repo.write("mine.txt", "one\n")
        repo.write("theirs.txt", "one\n")
        repo.commit()
        val toolbox =
            CoreToolbox(
                repo.root,
                repo.tools,
                writeBlock = { path -> if (path == "mine.txt") null else "$path belongs to another branch" },
                commandBlock = { command -> if ("theirs" in command) "it names a file of another branch" else null },
            )
        val session = repo.session()

        fun call(
            name: String,
            vararg args: Pair<String, Any>,
        ) = toolbox.execute(CoreToolCall("c", name, JSONObject().apply { args.forEach { put(it.first, it.second) } }), session).text

        assertTrue(call("edit_file", "path" to "mine.txt", "old_string" to "one", "new_string" to "two").startsWith("OK"))
        assertTrue(call("edit_file", "path" to "theirs.txt", "old_string" to "one", "new_string" to "two").contains("BLOCKED: theirs.txt belongs"))
        assertTrue(call("write_file", "path" to "new.txt", "content" to "x").contains("BLOCKED: new.txt belongs"))
        assertTrue(call("run_shell", "command" to "echo x > theirs.txt").contains("BLOCKED: it names a file"))
        assertTrue("reading is open", call("read_file", "path" to "theirs.txt").contains("one"))
        assertEquals("one\n", repo.read("theirs.txt"))
        assertFalse(repo.root.resolve("new.txt").exists())
    }

    @Test
    fun commitsAfterTheBaseCountAsChanges() {
        repo.write("a.txt", "one\n")
        repo.commit()
        val base = repo.git("rev-parse", "HEAD").trim()
        repo.write("merged.txt", "from a branch\n")
        repo.commit()
        repo.write("open.txt", "not committed\n")
        assertEquals(listOf("open.txt"), repo.toolbox.changedPaths())
        assertEquals(setOf("merged.txt", "open.txt"), CoreToolbox(repo.root, repo.tools, base = { base }).changedPaths().toSet())
    }

    @Test
    fun snapshotsPutTheOldFilesBack() {
        repo.write("a.txt", "one\n")
        repo.write("src/main/a/build/Keep.kt", "class Keep\n")
        repo.commit()
        repo.write("a.txt", "green\n")
        repo.write("new.txt", "green\n")
        val tree = repo.toolbox.tree.snapshot()!!
        repo.write("a.txt", "broken\n")
        repo.write("dir/later.txt", "broken\n")
        repo.root.resolve("new.txt").delete()
        repo.root.resolve("src/main/a/build/Keep.kt").delete()
        assertEquals(listOf("a.txt", "dir/later.txt", "src/main/a/build/Keep.kt"), repo.toolbox.changedPaths())

        val restored = repo.toolbox.tree.restore(tree)!!
        assertEquals(setOf("a.txt", "new.txt", "dir/later.txt", "src/main/a/build/Keep.kt"), restored.toSet())
        assertEquals("green\n", repo.read("a.txt"))
        assertEquals("green\n", repo.read("new.txt"))
        assertEquals("class Keep\n", repo.read("src/main/a/build/Keep.kt"))
        assertFalse(repo.root.resolve("dir/later.txt").exists())
        assertEquals("the repository's own index is untouched", "", repo.git("diff", "--cached", "--name-only"))
    }

    /** Seen in a job: five replies went into edits of a line whose text the model could not know. */
    @Test
    fun anEditMayNameASecretThatTheFileHolds() {
        val masker = InMemorySecretMasker()
        val key = "sk-ant-" + "api03-abcdefghij0123456789"
        val source = "class Api {\n    val key = \"$key\"\n    val url = \"x\"\n}\n"
        repo.write("Api.kt", source)
        val toolbox = CoreToolbox(repo.root, repo.tools, reveal = { masker.restoreForLocalExecution(it, authorized = true) })
        val session = repo.session()

        fun call(
            name: String,
            vararg args: Pair<String, Any>,
        ) = toolbox.execute(CoreToolCall("c", name, JSONObject().apply { args.forEach { put(it.first, it.second) } }), session).text

        val seen = masker.mask(source)
        val standIn = InMemorySecretMasker.placeholdersIn(seen).single()
        val edited = call("edit_file", "path" to "Api.kt", "old_string" to "val key = \"$standIn\"\n    val url = \"x\"", "new_string" to "val key = \"$standIn\"\n    val url = \"y\"")
        assertEquals("OK: edited Api.kt at line 3.", edited)
        assertEquals(source.replace("\"x\"", "\"y\""), repo.read("Api.kt"))

        assertTrue(call("write_file", "path" to "Api.kt", "content" to seen).startsWith("OK: replaced Api.kt"))
        assertEquals("the whole file goes back with its secret as well", source, repo.read("Api.kt"))

        val copied = call("write_file", "path" to "Other.kt", "content" to "val key = \"$standIn\"\n")
        assertTrue(copied, copied.contains("WARNING: $standIn stands for a secret that was hidden from you"))
        assertFalse("a secret does not travel to another file", repo.read("Other.kt").contains(key))
    }

    @Test
    fun oneCallMayEditSeveralFiles() {
        repo.write("a.txt", "one\n")
        repo.write("b.txt", "two\nthree\n")
        val session = repo.session()

        fun edit(
            path: String,
            old: String,
            new: String,
        ) = JSONObject().put("path", path).put("old_string", old).put("new_string", new)

        val all = repo.call(session, "edit_file", "edits" to JSONArray(listOf(edit("a.txt", "one", "1"), edit("b.txt", "two", "2"), edit("b.txt", "three", "3"))))
        assertEquals("OK: changed 2 files.\nOK: edited a.txt at line 1.\nOK: made 2 edits in b.txt, the first at line 1.", all)
        assertEquals("2\n3\n", repo.read("b.txt"))

        val some = repo.toolbox.execute(CoreToolCall("c", "edit_file", JSONObject().put("edits", JSONArray(listOf(edit("a.txt", "1", "uno"), edit("b.txt", "nine", "9"))))), session)
        assertTrue(some.text, some.text.startsWith("PARTLY DONE: 1 of 2 files are changed. Send only what is missing again.\nOK: edited a.txt at line 1.\nERROR: b.txt not changed"))
        assertEquals("b.txt", some.failedEditPath)
        assertEquals("uno\n", repo.read("a.txt"))
    }

    @Test
    fun textThatOnlyLooksLikeAStandInIsOrdinaryText() {
        repo.write("MaskerTest.kt", "val first = \"__TESSERA_SECRET_1__\"\n")
        val session = repo.session()
        assertEquals("OK: edited MaskerTest.kt at line 1.", repo.call(session, "edit_file", "path" to "MaskerTest.kt", "old_string" to "__TESSERA_SECRET_1__", "new_string" to "__TESSERA_SECRET_2__"))
        assertEquals("val first = \"__TESSERA_SECRET_2__\"\n", repo.read("MaskerTest.kt"))
    }
}
