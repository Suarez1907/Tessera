package com.suarez.coder.vps.harness

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SurgicalCompileErrorCardTest {
    @get:Rule val tmp = TemporaryFolder()
    private val on = mapOf(SurgicalCompileErrorCard.ENV_FLAG to "on")

    private fun src(rel: String, text: String): File = File(tmp.root, rel).also { it.parentFile.mkdirs(); it.writeText(text) }

    @Test fun disabledByDefault() {
        val log = "e: file:///x/A.kt:3:5 Unresolved reference: Foo"
        assertNull(SurgicalCompileErrorCard.build(log, tmp.root, emptyMap()))
        assertEquals(log, SurgicalCompileErrorCard.enrich(log, tmp.root, emptyMap()))
    }

    @Test fun unresolvedReferenceListsDeclarations() {
        src("core/Repo.kt", "package a\n\nclass UserRepository(val db: Db) {\n}\n")
        src("other/Util.kt", "fun helper() {}\n")
        val log = "e: file:///work/app/Main.kt:12:9 Unresolved reference: UserRepository"
        val card = SurgicalCompileErrorCard.build(log, tmp.root, on)!!
        assertTrue(card.contains("core/Repo.kt:3  class UserRepository(val db: Db) {"))
        assertTrue(card.lines().size <= SurgicalCompileErrorCard.MAX_LINES)
        assertFalse(card.contains("helper"))
    }

    @Test fun k2QuotedUnresolved() {
        src("A.kt", "fun doThing(a: Int): Int = a\n")
        val log = "e: file:///w/B.kt:4:3 Unresolved reference 'doThing'."
        val card = SurgicalCompileErrorCard.build(log, tmp.root, on)!!
        assertTrue(card.contains("A.kt:1  fun doThing(a: Int): Int = a"))
    }

    @Test fun tooManyArgumentsUsesSignatureName() {
        src("A.kt", "fun compute(a: Int, b: Int): Int = a + b\n")
        val log = "e: /w/B.kt:7:20: Too many arguments for public fun compute(a: Int, b: Int): Int defined in com.x"
        val card = SurgicalCompileErrorCard.build(log, tmp.root, on)!!
        assertTrue(card.contains("A.kt:1  fun compute(a: Int, b: Int): Int = a + b"))
        assertTrue(card.contains("too many arguments"))
    }

    @Test fun noValuePassedFallsBackToSourceCall() {
        src("A.kt", "fun render(title: String, body: String) {}\n")
        val caller = src("B.kt", "fun main() {\n    render(\"t\")\n}\n")
        val log = "e: ${caller.path}:2:5: No value passed for parameter 'body'"
        val card = SurgicalCompileErrorCard.build(log, tmp.root, on)!!
        assertTrue(card.contains("A.kt:1  fun render(title: String, body: String) {}"))
    }

    @Test fun typeMismatchUsesCallOnErrorLine() {
        src("A.kt", "fun setAge(age: Int) {}\n")
        val caller = src("B.kt", "fun main() {\n    setAge(\"x\")\n}\n")
        val log = "e: ${caller.path}:2:12: Type mismatch: inferred type is String but Int was expected"
        val card = SurgicalCompileErrorCard.build(log, tmp.root, on)!!
        assertTrue(card.contains("A.kt:1  fun setAge(age: Int) {}"))
        assertTrue(card.contains("type mismatch"))
    }

    @Test fun javacCannotFindSymbol() {
        src("Widget.java", "package p;\npublic class Widget {\n}\n")
        val log = "src/Main.java:5: error: cannot find symbol\n  Widget w;\n  ^\n  symbol:   class Widget\n  location: class Main\n"
        val card = SurgicalCompileErrorCard.build(log, tmp.root, on)!!
        assertTrue(card.contains("Widget.java:2"))
    }

    @Test fun javacMethodCannotBeApplied() {
        src("Calc.java", "public class Calc {\n    public int add(int a, int b) { return a + b; }\n}\n")
        val log = "Main.java:9: error: method add in class Calc cannot be applied to given types;\n  required: int,int\n"
        val card = SurgicalCompileErrorCard.build(log, tmp.root, on)!!
        assertTrue(card.contains("Calc.java:2"))
    }

    @Test fun unrelatedErrorReturnsNull() {
        assertNull(SurgicalCompileErrorCard.build("e: file:///A.kt:1:1 Something else", tmp.root, on))
        assertNull(SurgicalCompileErrorCard.build("BUILD FAILED", tmp.root, on))
        assertNull(SurgicalCompileErrorCard.build(null, tmp.root, on))
        assertNull(SurgicalCompileErrorCard.build("  ", tmp.root, on))
    }

    @Test fun noCandidatesStillProducesCard() {
        val card = SurgicalCompileErrorCard.build("e: file:///w/B.kt:1:1 Unresolved reference: Ghost", tmp.root, on)!!
        assertTrue(card.contains("no declaration found"))
    }

    @Test fun cardCappedAtFifteenLines() {
        val sb = StringBuilder()
        repeat(40) { sb.append("fun dup$it() {}\nfun many() {}\n") }
        src("M.kt", sb.toString())
        src("N.kt", sb.toString())
        val card = SurgicalCompileErrorCard.build("e: file:///w/B.kt:1:1 Unresolved reference: many", tmp.root, on)!!
        assertTrue(card.lines().size <= 15)
    }

    @Test fun failOpenMissingOrBadSourceDir() {
        val log = "e: file:///w/B.kt:1:1 Unresolved reference: Foo"
        assertNotNull(SurgicalCompileErrorCard.build(log, File(tmp.root, "does-not-exist"), on))
        assertNotNull(SurgicalCompileErrorCard.build(log, src("plain.txt", "x"), on))
        assertNotNull(SurgicalCompileErrorCard.build(log, null, on))
    }

    @Test fun failOpenOnThrowingEnvAndEnrichKeepsLog() {
        val bad =
            object : AbstractMap<String, String>() {
                override val entries: Set<Map.Entry<String, String>> get() = throw IllegalStateException("boom")
                override fun get(key: String): String? = throw IllegalStateException("boom")
            }
        val log = "e: file:///w/B.kt:1:1 Unresolved reference: Foo"
        assertNull(SurgicalCompileErrorCard.build(log, tmp.root, bad))
        assertEquals(log, SurgicalCompileErrorCard.enrich(log, tmp.root, bad))
    }

    @Test fun enrichPrependsCardAndKeepsOriginal() {
        val log = "e: file:///w/B.kt:1:1 Unresolved reference: Foo"
        val out = SurgicalCompileErrorCard.enrich(log, tmp.root, on)
        assertTrue(out.startsWith("COMPILE ERROR REPAIR CARD"))
        assertTrue(out.endsWith(log))
    }
}
