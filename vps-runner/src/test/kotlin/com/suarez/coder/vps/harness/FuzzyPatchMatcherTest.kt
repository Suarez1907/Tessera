package com.suarez.coder.vps.harness

import com.suarez.coder.vps.harness.FuzzyPatchMatcher.Result
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FuzzyPatchMatcherTest {
    private val on = mapOf(FuzzyPatchMatcher.ENV_FLAG to "on")

    private fun apply(o: String, s: String, r: String) = FuzzyPatchMatcher.apply(o, s, r, on)

    @Test fun disabledByDefault() {
        assertEquals(Result.Disabled, FuzzyPatchMatcher.apply("a", "a", "b", emptyMap()))
        assertEquals(Result.Disabled, FuzzyPatchMatcher.apply("a", "a", "b", mapOf(FuzzyPatchMatcher.ENV_FLAG to "off")))
        assertFalse(FuzzyPatchMatcher.isEnabled(emptyMap()))
    }

    @Test fun tier1Exact() {
        val r = apply("a\nb\nc\n", "b\n", "B\n") as Result.Applied
        assertEquals(1, r.tier)
        assertEquals("a\nB\nc\n", r.content)
    }

    @Test fun tier1AmbiguousNotApplied() {
        val r = apply("x = 1\ny\nx = 1\n", "x = 1", "x = 2")
        assertEquals(Result.AmbiguousMatch(2, 1), r)
    }

    @Test fun tier2CrlfFile() {
        val r = apply("a\r\nb\r\nc\r\n", "b\nc\n", "B\nC\n") as Result.Applied
        assertEquals(2, r.tier)
        assertEquals("a\r\nB\r\nC\r\n", r.content)
    }

    @Test fun tier2TrailingWhitespaceAndBlankEdges() {
        val r = apply("fun f() {  \n    x()\n}\nrest\n", "\nfun f() {\n    x()\n}\n\n", "fun f() {\n    y()\n}") as Result.Applied
        assertEquals(2, r.tier)
        assertEquals("fun f() {\n    y()\n}\nrest\n", r.content)
    }

    @Test fun tier2AmbiguousNotApplied() {
        val orig = "a  \nb\nz\na\nb  \n"
        assertEquals(Result.AmbiguousMatch(2, 2), apply(orig, "a\r\nb\r\n", "q"))
    }

    @Test fun tier3IndentAdjusted() {
        val orig = "class A {\n        fun f() {\n            x()\n        }\n}\n"
        val search = "fun f() {\n    x()\n}"
        val repl = "fun f() {\n    y()\n    z()\n}"
        val r = apply(orig, search, repl) as Result.Applied
        assertEquals(3, r.tier)
        assertEquals("class A {\n        fun f() {\n            y()\n            z()\n        }\n}\n", r.content)
    }

    @Test fun tier3AmbiguousNotApplied() {
        val orig = "    foo()\n        foo()\n"
        assertEquals(Result.AmbiguousMatch(2, 3), apply(orig, "foo()", "bar()").let {
            // exact tier would hit first; force tier 3 with different indentation inside search
            apply(orig, "  foo()  ".let { "\tfoo()" }, "bar()")
        })
    }

    @Test fun tier3PreservesNoTrailingNewline() {
        val r = apply("  a()\n  b()", "a()\nb()", "c()") as Result.Applied
        assertEquals("  c()", r.content)
    }

    @Test fun noMatchAndBlankSearch() {
        assertEquals(Result.NoMatch, apply("abc\n", "zzz", "y"))
        assertEquals(Result.NoMatch, apply("abc\n", "  \n", "y"))
        assertEquals(Result.NoMatch, apply("abc\n", "", "y"))
    }

    @Test fun failOpenOnThrowingEnv() {
        val bad =
            object : AbstractMap<String, String>() {
                override val entries: Set<Map.Entry<String, String>> get() = throw IllegalStateException("boom")
                override fun get(key: String): String? = throw IllegalStateException("boom")
            }
        assertEquals(Result.Disabled, FuzzyPatchMatcher.apply("a", "a", "b", bad))
    }

    @Test fun contentUnchangedOnAmbiguity() {
        val orig = "k\nk\n"
        val r = apply(orig, "k", "m")
        assertTrue(r is Result.AmbiguousMatch)
        assertEquals("k\nk\n", orig)
    }
}
