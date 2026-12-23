package com.suarez.coder.vps.edit

import com.suarez.coder.vps.edit.TolerantBlockMatcher.Result
import com.suarez.coder.vps.edit.TolerantBlockMatcher.Strategy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TolerantBlockMatcherTest {
    private fun applied(r: Result): Result.Applied {
        assertTrue("expected Applied, got $r", r is Result.Applied)
        return r as Result.Applied
    }

    @Test
    fun exactMatchIsUsedFirstAndUnchanged() {
        val r = applied(TolerantBlockMatcher.replaceOnce("a\nb\nc\n", "b\n", "B\n"))
        assertEquals("a\nB\nc\n", r.text)
        assertEquals(Strategy.EXACT, r.strategy)
    }

    @Test
    fun exactDuplicateIsAmbiguousAndNeverGuessed() {
        val r = TolerantBlockMatcher.replaceOnce("x = 1\nx = 1\n", "x = 1", "x = 2")
        assertEquals(Result.Ambiguous(2, Strategy.EXACT), r)
    }

    @Test
    fun crlfFileMatchesLfBlockAndKeepsCrlf() {
        val file = "fn a() {\r\n    one();\r\n}\r\nfn b() {}\r\n"
        val r = applied(TolerantBlockMatcher.replaceOnce(file, "fn a() {\n    one();\n}\n", "fn a() {\n    two();\n}\n"))
        assertEquals(Strategy.LINE_ENDINGS, r.strategy)
        assertEquals("fn a() {\r\n    two();\r\n}\r\nfn b() {}\r\n", r.text)
    }

    @Test
    fun trailingSpacesInFileDoNotBreakTheMatch() {
        val file = "val a = 1   \nval b = 2\nval c = 3\n"
        val r = applied(TolerantBlockMatcher.replaceOnce(file, "val a = 1\nval b = 2", "val a = 10\nval b = 20"))
        assertEquals(Strategy.TRAILING_WHITESPACE, r.strategy)
        assertEquals("val a = 10\nval b = 20\nval c = 3\n", r.text)
    }

    @Test
    fun underIndentedBlockIsReindentedKeepingRelativeIndent() {
        val file = "class A {\n    fun f() {\n        call()\n    }\n}\n"
        val old = "fun f() {\n    call()\n}\n"
        val new = "fun f() {\n    call()\n    other()\n}\n"
        val r = applied(TolerantBlockMatcher.replaceOnce(file, old, new))
        assertEquals(Strategy.INDENTATION, r.strategy)
        assertEquals("class A {\n    fun f() {\n        call()\n        other()\n    }\n}\n", r.text)
    }

    @Test
    fun overIndentedBlockIsDedented() {
        val file = "pub mod a;\npub mod b;\n"
        val r = applied(TolerantBlockMatcher.replaceOnce(file, "    pub mod b;", "    pub mod b;\n    pub mod c;"))
        assertEquals(Strategy.INDENTATION, r.strategy)
        assertEquals("pub mod a;\npub mod b;\npub mod c;\n", r.text)
    }

    @Test
    fun inconsistentIndentShiftIsNotAMatch() {
        val file = "if x {\n    a()\n        b()\n}\n"
        val r = TolerantBlockMatcher.replaceOnce(file, "a()\nb()", "c()")
        assertTrue("got $r", r is Result.NotFound)
    }

    @Test
    fun oneSpaceDroppedFromIndentedLinesOnlyIsPutBack() {
        val file = "    a = 1\n<<<<<<< HEAD\n    b = 2\n=======\n    b = 3\n>>>>>>> main\n"
        val r = applied(TolerantBlockMatcher.replaceOnce(file, "<<<<<<< HEAD\n   b = 2\n=======\n   b = 3\n>>>>>>> main\n", "   b = 2\n   if b:\n       c()\n"))
        assertEquals(Strategy.UNEVEN_INDENTATION, r.strategy)
        assertEquals("    a = 1\n    b = 2\n    if b:\n        c()\n", r.text)
    }

    @Test
    fun linesAtTheMarginStayThere() {
        val file = "def f():\n    a()\n    b()\n"
        val new = "   a()\n   c()\n\ndef g():\n   d()\n"
        val r = applied(TolerantBlockMatcher.replaceOnce(file, "   a()\n   b()\n", new))
        assertEquals("def f():\n    a()\n    c()\n\ndef g():\n    d()\n", r.text)
    }

    @Test
    fun aFirstLineWithoutItsIndentationDoesNotHideTheDriftBelow() {
        val file = "class A {\n    fun f() {\n        a()\n    }\n}\n"
        val r = applied(TolerantBlockMatcher.replaceOnce(file, "fun f() {\n       a()\n   }", "fun f() {\n       a()\n       b()\n   }"))
        assertEquals("class A {\n    fun f() {\n        a()\n        b()\n    }\n}\n", r.text)
    }

    @Test
    fun aSingleLineWithTooFewSpacesPassesThemOnToTheNewLines() {
        val file = "def f():\n    a()\n"
        val r = applied(TolerantBlockMatcher.replaceOnce(file, "   a()", "   a()\n   if x:\n       b()"))
        assertEquals(Strategy.INDENTATION, r.strategy)
        assertEquals("def f():\n    a()\n    if x:\n        b()\n", r.text)
        // Without any indentation in old_block, or with next to none, the new lines have the real one.
        assertEquals("def f():\n    a()\n    b()\n", applied(TolerantBlockMatcher.replaceOnce(file, "a()", "a()\n    b()")).text)
        assertEquals("def f():\n    a()\n    b()\n", applied(TolerantBlockMatcher.replaceOnce(file, " a()", " a()\n    b()")).text)
    }

    @Test
    fun unevenIndentationIsOnlyOneMissingSpace() {
        val file = "def f():\n    if x:\n        a()\n"

        fun missed(
            old: String,
            content: String = file,
        ) = assertTrue(old, TolerantBlockMatcher.replaceOnce(content, old, "x") is Result.NotFound)
        missed("def f():\n  if x:\n    a()")
        missed("def f():\n   if x:\n        a()")
        missed("b\na\n   c", content = "b\n a\n    c\n")
    }

    @Test
    fun looseMatchThatFitsTwoPlacesIsAmbiguous() {
        val file = "  a()\n  b()\n    a()\n    b()\n"
        val r = TolerantBlockMatcher.replaceOnce(file, "a()\nb()", "c()")
        assertEquals(Result.Ambiguous(2, Strategy.INDENTATION), r)
    }

    @Test
    fun missingBlockIsNotFound() {
        assertTrue(TolerantBlockMatcher.replaceOnce("a\nb\n", "zzz", "y") is Result.NotFound)
    }

    @Test
    fun blockWithoutTrailingNewlineKeepsFileNewline() {
        val file = "a  \nb\nc\n"
        val r = applied(TolerantBlockMatcher.replaceOnce(file, "a\nb", "A\nB"))
        assertEquals("A\nB\nc\n", r.text)
    }

    @Test
    fun exactSingleLineMatchInCrlfFileKeepsCrlfInMultiLineReplacement() {
        // "fn a()" matches exactly inside a CRLF line; the LF-only replacement must not leave mixed endings.
        val file = "fn a()\r\nfn b()\r\n"
        val r = applied(TolerantBlockMatcher.replaceOnce(file, "fn a()", "fn x()\nfn y()"))
        assertEquals(Strategy.EXACT, r.strategy)
        assertEquals("fn x()\r\nfn y()\r\nfn b()\r\n", r.text)
    }

    @Test
    fun exactMatchInLfFileNormalizesCrlfReplacementToLf() {
        val r = applied(TolerantBlockMatcher.replaceOnce("a\nb\n", "b", "B1\r\nB2"))
        assertEquals("a\nB1\nB2\n", r.text)
    }
}
