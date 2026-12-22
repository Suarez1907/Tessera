package com.suarez.coder.vps.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TaskContractTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val task =
        """
        Add a greeter. Also change `docs/guide.md`.

        These assertions must hold:
        ```kotlin
        assertEquals("Hello Ada", greeter.greet("Ada", loud = false))
        assertTrue(greeter.names().isEmpty())
        val x = assertBroken(
        ```

        Interface:
        ```kotlin
        // src/main/kotlin/a/Greeter.kt
        class Greeter(
            private val prefix: String = "Hello",
        )
            fun greet(
                    name: String,
                    loud: Boolean,
                ): String
            fun names(): List<String>
        ```
        """.trimIndent()

    @Test
    fun readsFilesDeclarationsAndAssertions() {
        val c = TaskContract.extract(task)
        assertEquals(listOf("docs/guide.md", "src/main/kotlin/a/Greeter.kt"), c.files)
        assertEquals(listOf("Greeter", "greet", "names"), c.declarations.map { it.name })
        assertEquals("fun greet( name: String, loud: Boolean, ): String", c.declarations[1].signature)
        assertEquals(listOf("assertEquals(\"Hello Ada\", greeter.greet(\"Ada\", loud = false))", "assertTrue(greeter.names().isEmpty())"), c.assertions)
    }

    @Test
    fun aPlainTaskHasNoContract() {
        val c = TaskContract.extract("Uygulama açılışta donuyor, düzelt. Örnek: ```\nfun x() = 1\n```")
        assertTrue(c.files.isEmpty() && c.declarations.isEmpty() && c.assertions.isEmpty())
    }

    @Test
    fun reportsWhatIsMissingOrDifferent() {
        val root = tmp.newFolder("wt")
        val c = TaskContract.extract(task)
        assertTrue(c.gaps(root, emptyList()).single().contains("docs/guide.md, src/main/kotlin/a/Greeter.kt"))

        File(root, "docs").mkdirs()
        File(root, "docs/guide.md").writeText("x")
        val source = File(root, "src/main/kotlin/a/Greeter.kt").apply { parentFile.mkdirs() }
        source.writeText("class Greeter(private val prefix: String = \"Hello\") {\n    fun greet(loud: Boolean, name: String): String = name\n}\n")
        val gaps = c.gaps(root, listOf("src/main/kotlin/a/Greeter.kt"))
        assertEquals(2, gaps.size)
        assertTrue(gaps[0], gaps[0].contains("names (src/main/kotlin/a/Greeter.kt)"))
        assertTrue(gaps[1], gaps[1].contains("fun greet( name: String, loud: Boolean, ): String"))

        source.writeText("class Greeter(private val prefix: String = \"Hello\") {\n    fun greet(name: String, loud: Boolean): String = name\n    fun names(): List<String> = emptyList()\n}\n")
        assertEquals("layout does not matter", emptyList<String>(), c.gaps(root, emptyList()))
    }
}
