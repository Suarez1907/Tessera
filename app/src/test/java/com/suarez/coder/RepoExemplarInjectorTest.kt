package com.suarez.coder

import com.suarez.coder.evolution.RepoExemplarInjector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RepoExemplarInjectorTest {

    private val repoFiles = mapOf(
        "app/src/main/java/com/suarez/coder/tools/Other.kt" to "package a\n\nclass Other {\n}\n",
        "app/src/main/java/com/suarez/coder/evolution/Helper.kt" to "package b\n\nclass Helper {\n}\n",
        "app/src/main/java/com/suarez/coder/notes.md" to "# not kotlin\n",
    )

    @Test
    fun findsSameExtensionExemplar() {
        val exemplar = RepoExemplarInjector.find("app/src/main/java/com/suarez/coder/tools/New.kt", repoFiles)
        assertEquals("app/src/main/java/com/suarez/coder/tools/Other.kt", exemplar!!.path)
        assertTrue(exemplar.snippet.contains("class Other"))
    }

    @Test
    fun prefersSameDirectory() {
        val files = mapOf(
            "a/Same.kt" to "package a\nclass Same {}\n",
            "b/Other.kt" to "package b\nclass Other {}\n",
        )
        val exemplar = RepoExemplarInjector.find("a/Target.kt", files)
        assertEquals("a/Same.kt", exemplar!!.path)
    }

    @Test
    fun returnsNullWhenNoCandidate() {
        assertNull(RepoExemplarInjector.find("app/src/main/java/com/suarez/coder/New.java", repoFiles))
        assertNull(RepoExemplarInjector.context("app/src/main/java/com/suarez/coder/New.java", repoFiles))
    }

    @Test
    fun snippetIsCappedAtTwentyFiveLines() {
        val long = (1..80).joinToString("\n") { "line $it" }
        val exemplar = RepoExemplarInjector.find("a/New.kt", mapOf("a/Old.kt" to long))
        assertTrue(exemplar!!.lineCount <= 25)
        assertEquals(25, exemplar.lineCount)
    }
}
