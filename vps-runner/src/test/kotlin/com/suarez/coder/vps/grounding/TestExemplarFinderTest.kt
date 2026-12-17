package com.suarez.coder.vps.grounding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TestExemplarFinderTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun write(root: File, path: String, text: String): File =
        File(root, path).apply { parentFile.mkdirs(); writeText(text) }

    private val pkg = "vps-runner/src/test/kotlin/demo"

    private fun repo(): File {
        val root = tmp.newFolder("repo")
        write(root, "vps-runner/src/main/kotlin/demo/Runner.kt", "package demo\nclass Runner(val tools: Tools)\nclass Tools(val root: java.io.File)\n")
        write(
            root, "$pkg/RunnerCascadeTest.kt",
            """
            package demo

            import org.junit.Test

            class RunnerCascadeTest {
                private fun tools(dir: java.io.File) = Tools(root = dir)

                @Test
                fun first() {
                    val r = Runner(tools(java.io.File(".")))
                }

                @Test
                fun second() {
                    val secret = "only in the second test"
                }
            }
            """.trimIndent(),
        )
        write(root, "$pkg/UnrelatedTest.kt", "package demo\nimport org.junit.Test\nclass UnrelatedTest {\n    @Test\n    fun x() { val y = Other() }\n}\n")
        write(
            root, "$pkg/NewStickyTest.kt",
            "package demo\nimport org.junit.Test\nclass NewStickyTest {\n    private fun fake() = object : Tools(java.io.File(\".\")) {}\n    @Test\n    fun t() { Runner(fake()) }\n}\n",
        )
        return root
    }

    private fun compileOutput(root: File) =
        """
        > Task :vps-runner:compileTestKotlin FAILED
        e: file://${root.absolutePath}/$pkg/NewStickyTest.kt:4:30 This type is final, so it cannot be extended.
        e: file://${root.absolutePath}/$pkg/NewStickyTest.kt:6:5 'runGradle' overrides nothing.
        FAILURE: Build failed with an exception.
        """.trimIndent()

    @Test
    fun parsesOnlyCompileErrorsInTestSources() {
        val out = "e: file:///w/vps-runner/src/main/kotlin/demo/Runner.kt:3:1 Unresolved reference: x\n" +
            "e: file:///w/vps-runner/src/test/kotlin/demo/ATest.kt:12:5 'runGradle' overrides nothing.\n" +
            "w: file:///w/vps-runner/src/test/kotlin/demo/ATest.kt:1:1 warning only\n"
        val errors = TestExemplarFinder.parseTestCompileErrors(out)
        assertEquals(1, errors.size)
        assertEquals(12, errors[0].line)
        assertTrue(errors[0].path.endsWith("src/test/kotlin/demo/ATest.kt"))
    }

    @Test
    fun suggestsTheExistingTestThatBuildsTheSameClassesWithItsSetupAndFirstTestOnly() {
        val root = repo()
        val hint = TestExemplarFinder(root).hintFor(compileOutput(root))
        assertNotNull(hint)
        assertTrue(hint!!, hint.contains("RunnerCascadeTest.kt"))
        assertTrue(hint.contains("private fun tools(dir: java.io.File) = Tools(root = dir)"))
        assertTrue("excerpt stops before the second test", !hint.contains("only in the second test"))
        assertTrue(!hint.contains("UnrelatedTest"))
    }

    @Test
    fun resolvesPathsPrintedFromAnotherCheckoutOfTheSameRepo() {
        val root = repo()
        val elsewhere = compileOutput(root).replace(root.absolutePath, "/opt/workspaces/worktrees/job-x")
        assertNotNull(TestExemplarFinder(root).hintFor(elsewhere))
    }

    @Test
    fun offersEachExampleOncePerJobAndNothingForGreenOrMainSourceErrors() {
        val root = repo()
        val finder = TestExemplarFinder(root)
        assertNotNull(finder.hintFor(compileOutput(root)))
        assertNull(finder.hintFor(compileOutput(root)))
        assertNull(TestExemplarFinder(root).hintFor("BUILD SUCCESSFUL"))
        assertNull(TestExemplarFinder(root).hintFor("e: file://${root.absolutePath}/vps-runner/src/main/kotlin/demo/Runner.kt:1:1 Unresolved reference: q"))
    }

    @Test
    fun longExamplesAreCut() {
        val finder = TestExemplarFinder(tmp.newFolder("r2"), maxExcerptChars = 50)
        val text = "package demo\n" + "// filler line\n".repeat(20) + "@Test\nfun a() {}\n@Test\nfun b() {}\n"
        val ex = finder.excerpt(text)
        assertTrue(ex.length < 80)
        assertTrue(ex.endsWith("(kısaltıldı)"))
    }
}
