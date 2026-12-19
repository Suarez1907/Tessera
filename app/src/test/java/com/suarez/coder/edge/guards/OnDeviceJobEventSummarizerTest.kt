package com.suarez.coder.edge.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnDeviceJobEventSummarizerTest {

    private val summarizer = OnDeviceJobEventSummarizer()

    @Test fun compileErrorGivesPhaseCauseAndLocation() {
        val log = """
            Compiling app/src/main/java/Main.kt
            e: file:///w/app/Main.kt:12:5 Unresolved reference 'foo'.
            BUILD FAILED in 40s
        """.trimIndent()
        val d = summarizer.summarize(log)
        assertEquals("Derleniyor", d.phase)
        assertEquals("Unresolved reference 'foo'", d.rootCause)
        assertEquals("w/app/Main.kt:12", d.errorLocation)
        assertEquals(TestStatus.UNKNOWN, d.testStatus)
        assertEquals(
            listOf("Aşama: Derleniyor", "Kök neden: Unresolved reference 'foo'", "Konum: w/app/Main.kt:12"),
            d.lines(),
        )
    }

    @Test fun testFailureWithEditedFilesAndAssertion() {
        val log = """
            Applying patch to app/src/main/java/A.kt
            Wrote app/src/main/java/B.kt
            Wrote app/src/main/java/B.kt
            ./gradlew testDebugUnitTest
            com.suarez.coder.ChatTest > sends FAILED
            AssertionError: expected 1 got 2
            3 tests completed, 1 failed
            BUILD FAILED in 40s
        """.trimIndent()
        val d = summarizer.summarize(log)
        assertEquals("Testler çalışıyor", d.phase)
        assertEquals(2, d.modifiedFiles)
        assertEquals(TestStatus.FAILED, d.testStatus)
        assertEquals("AssertionError: expected 1 got 2", d.rootCause)
        assertNull(d.errorLocation)
        assertEquals(
            listOf(
                "Aşama: Testler çalışıyor · 2 dosya değiştirildi · testler başarısız",
                "Kök neden: AssertionError: expected 1 got 2",
            ),
            d.lines(),
        )
    }

    @Test fun gitSummaryFilesChangedWinsOverPathCount() {
        val d = summarizer.summarize("Edited app/A.kt\nEdited app/B.kt\n7 files changed, 40 insertions(+)")
        assertEquals(7, d.modifiedFiles)
    }

    @Test fun latestTestOutcomeWins() {
        val log = "3 tests completed, 1 failed\n5 tests completed, 0 failed"
        assertEquals(TestStatus.PASSED, summarizer.summarize(log).testStatus)
    }

    @Test fun passedTestsLineIsPassed() {
        val d = summarizer.summarize("12 tests passed")
        assertEquals(TestStatus.PASSED, d.testStatus)
        assertEquals(listOf("testler geçti"), d.lines())
    }

    @Test fun buildOutcomeAloneDoesNotCountAsTestFailure() {
        val d = summarizer.summarize("BUILD FAILED in 3s")
        assertEquals(TestStatus.UNKNOWN, d.testStatus)
    }

    @Test fun pushLineGivesCommitPhase() {
        val d = summarizer.summarize("git push origin feat/x\n1 file changed")
        assertEquals("Commit/push", d.phase)
        assertEquals(1, d.modifiedFiles)
    }

    @Test fun prLineGivesPrPhase() {
        assertEquals("PR açılıyor", summarizer.summarize("gh api repos/x/y/pulls -f title=abc").phase)
    }

    @Test fun cloneLineGivesClonePhase() {
        assertEquals("Depo klonlanıyor", summarizer.summarize("git clone https://github.com/x/y.git").phase)
    }

    @Test fun editPhaseFromPatchLine() {
        assertEquals("Kod düzenleniyor", summarizer.summarize("apply patch to notes").phase)
    }

    @Test fun planPhase() {
        assertEquals("Plan hazırlanıyor", summarizer.summarize("planning the change").phase)
    }

    @Test fun causedByChainUsesDeepestCause() {
        val log = """
            Caused by: java.lang.IllegalStateException: first
            Caused by: com.x.DbException: root cause here.
        """.trimIndent()
        val d = summarizer.summarize(log)
        assertEquals("DbException: root cause here", d.rootCause)
    }

    @Test fun exceptionLineIsRootCauseWhenNoCompilerError() {
        val d = summarizer.summarize("java.lang.IllegalStateException: boom\n\tat com.x.Y.run(Y.kt:3)")
        assertEquals("IllegalStateException: boom", d.rootCause)
    }

    @Test fun plainErrorWordIsRootCauseAsLastResort() {
        val d = summarizer.summarize("step one ok\nthe deploy error happened")
        assertEquals("the deploy error happened", d.rootCause)
    }

    @Test fun ansiAndTimestampsAreStripped() {
        val log = "\u001B[31m12:00:01 Error: boom\u001B[0m"
        val d = summarizer.summarize(log)
        assertEquals("Error: boom", d.rootCause)
    }

    @Test fun isoTimestampAndBracketTimestampAreStripped() {
        val d = summarizer.summarize("2025-01-01T10:00:00.123Z git push origin main\n[10:00:05] Error: x")
        assertEquals("Commit/push", d.phase)
        assertEquals("Error: x", d.rootCause)
    }

    @Test fun longRootCauseIsTruncatedWithEllipsis() {
        val long = "Exception: " + "a".repeat(300)
        val cause = summarizer.summarize(long).rootCause!!
        assertEquals(160, cause.length)
        assertTrue(cause.endsWith("…"))
    }

    @Test fun emptyInputGivesSafeDigest() {
        val d = summarizer.summarize("")
        assertNull(d.phase)
        assertNull(d.modifiedFiles)
        assertNull(d.rootCause)
        assertNull(d.errorLocation)
        assertEquals(TestStatus.UNKNOWN, d.testStatus)
        assertEquals(listOf("Henüz durum bilgisi yok."), d.lines())
    }

    @Test fun digestNeverExceedsThreeLines() {
        val log = """
            git push origin x
            e: file:///w/a/B.kt:1:1 bad
            Caused by: java.lang.RuntimeException: deep
            3 tests completed, 2 failed
            Wrote a.kt
        """.trimIndent()
        val lines = summarizer.summarize(log).lines()
        assertTrue(lines.size in 1..3)
    }

    @Test fun noFileEditLinesMeansNullFileCount() {
        assertNull(summarizer.summarize("Compiling Main.kt").modifiedFiles)
    }

    @Test fun deterministicForSameInput() {
        val log = "Compiling a.kt\ne: file:///w/a.kt:2:3 Type mismatch."
        assertEquals(summarizer.summarize(log), summarizer.summarize(log))
    }
}
