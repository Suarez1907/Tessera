package com.suarez.coder.vps.core

import com.suarez.coder.vps.VpsLocalTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SourceSearchTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val repo by lazy {
        CoreTestRepo(tmp.newFolder("wt").canonicalFile).apply {
            write("core/A.kt", "class A {\n    fun run(x: Int) = 1\n}\n\nval ş = \"çok\"\n")
            write("core/sub/B.java", "class B {\n    void run(int x) {}\n}\n")
            commit()
            write("app/New.kt", "fun run(y: Int) = 2\n")
            write("core/build/Gen.kt", "fun run(z: Int) = 3\n")
            write("long.txt", "needle " + "x".repeat(2_000) + "\n" + "needle\n".repeat(100))
        }
    }

    private fun engine(ripgrep: Boolean) = SourceSearch(ripgrep) { args -> repo.tools.runCommand(args).let { TreeState.Result(it.exitCode, it.output) } }

    private val gitOnly by lazy { engine(false) }

    @Test
    fun worksWithoutRipgrep() {
        assertEquals("app/New.kt\n1:fun run(y: Int) = 2\n\ncore/A.kt\n2:    fun run(x: Int) = 1", gitOnly.lines(SourceSearch.Query("fun run\\(\\w: Int\\)")).output)
        assertEquals("core/A.kt\n1-class A {\n2:    fun run(x: Int) = 1\n3-}", gitOnly.lines(SourceSearch.Query("fun run", path = "core", contextLines = 1)).output)
        assertEquals(1, gitOnly.lines(SourceSearch.Query("zzz")).exitCode)
        assertTrue("a broken regex is an error", gitOnly.lines(SourceSearch.Query("run(")).exitCode > 1)
        assertEquals("core/sub/B.java\n2:    void run(int x) {}", gitOnly.lines(SourceSearch.Query("run(int", literal = true)).output)
        assertEquals(listOf("core/A.kt"), gitOnly.filesIgnoringCase(SourceSearch.Query("CLASS a")))
        val long = gitOnly.lines(SourceSearch.Query("needle", path = "long.txt")).output
        assertTrue("${long.length}", long.length < 1_500 && long.lines()[1].endsWith("[... omitted end of long line]"))
    }

    @Test
    fun understandsRipgrepsGlobs() {
        fun files(
            glob: String,
            path: String = ".",
        ) = gitOnly.lines(SourceSearch.Query("run", path = path, glob = glob)).output.split("\n\n").map { it.lines().first() }
        assertEquals(listOf("app/New.kt", "core/A.kt"), files("*.kt"))
        assertEquals(listOf("app/New.kt", "core/A.kt", "core/sub/B.java"), files("*.{kt,java}"))
        assertEquals(listOf("core/A.kt"), files("core/**/*.kt"))
        assertEquals(listOf("core/sub/B.java"), files("**/*.java", path = "core"))
        assertEquals(listOf("app/New.kt", "core/A.kt"), files("!*.java"))
    }

    @Test
    fun bothEnginesGiveTheSameAnswer() {
        assumeTrue(VpsLocalTools.RIPGREP_AVAILABLE)
        val queries =
            listOf(
                SourceSearch.Query("run"),
                SourceSearch.Query("fun \\w+\\(", glob = "*.kt"),
                SourceSearch.Query("run", path = "core", glob = "*.{kt,java}", contextLines = 1),
                SourceSearch.Query("run(", literal = true),
                SourceSearch.Query("ş = \"ç", path = "core/A.kt"),
                SourceSearch.Query("nothing like this"),
            )
        for (query in queries) {
            assertEquals("$query", engine(true).lines(query), gitOnly.lines(query))
            assertEquals("$query", engine(true).filesIgnoringCase(query), gitOnly.filesIgnoringCase(query))
        }
    }
}
