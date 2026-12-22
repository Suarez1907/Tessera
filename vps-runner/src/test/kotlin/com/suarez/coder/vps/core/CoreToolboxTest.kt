package com.suarez.coder.vps.core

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
            "FILE src/Big.kt (lines 1000-1002 of 1204)\n 1000 |     fun f333(): Int {\n 1001 |         return 333\n 1002 |     }",
            repo.call(session, "read_file", "path" to "src/Big.kt", "symbol" to "f333"),
        )
        assertTrue(repo.call(session, "read_file", "path" to "src/Big.kt", "start_line" to 500, "end_line" to 502).contains("  502 | "))
        assertTrue(repo.call(session, "read_file", "path" to "src/Big.kt", "symbol" to "nope").startsWith("ERROR: no declaration named 'nope'"))
    }

    @Test
    fun aShortFileComesWhole() {
        repo.write("a.txt", "one\ntwo\n")
        val session = repo.session()
        assertEquals("FILE a.txt (lines 1-2 of 2)\n    1 | one\n    2 | two", repo.call(session, "read_file", "path" to "a.txt"))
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
        assertTrue(hit, hit.contains("a.kt:1:fun run(x: Int) = 1"))
        assertTrue(hit, hit.contains("not a valid regex"))
        assertTrue(repo.call(session, "rg_search", "pattern" to "foo").contains("Ignoring case it matches in: ./a.kt"))
        assertEquals("NO MATCHES for 'zzz'.", repo.call(session, "rg_search", "pattern" to "zzz"))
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
    fun aLongFileIsNotOverwrittenWithAStub() {
        repo.write("Big.kt", bigKotlinFile())
        val session = repo.session()
        assertTrue(repo.call(session, "write_file", "path" to "Big.kt", "content" to "class Big\n").contains("overwrite=true"))
        assertTrue(repo.read("Big.kt").contains("f400"))
        assertTrue(repo.call(session, "write_file", "path" to "Big.kt", "content" to "class Big\n", "overwrite" to true).startsWith("OK"))
        assertTrue(repo.call(session, "write_file", "path" to "New.kt", "content" to "class A {\n    // ... rest of the class\n}\n").startsWith("ERROR"))
    }

    @Test
    fun severalEditsInOneCallAreAllOrNothing() {
        repo.write("a.txt", "one\ntwo\n")
        val session = repo.session()
        val edits = listOf(JSONObject().put("old_string", "one").put("new_string", "1"), JSONObject().put("old_string", "three").put("new_string", "3"))
        assertTrue(repo.call(session, "edit_file", "path" to "a.txt", "edits" to org.json.JSONArray(edits)).contains("edit 2 of 2; none was applied"))
        assertEquals("one\ntwo\n", repo.read("a.txt"))
        assertEquals(0, session.work.editSeq)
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
}
