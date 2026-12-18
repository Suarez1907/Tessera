package com.suarez.coder.repair

import com.suarez.coder.repair.CompilerDiagnosticExtractor.Toolchain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CompilerDiagnosticExtractorTest {
    private val kotlinGradleLog =
        """
        > Task :app:compileDebugKotlin
        e: file:///home/runner/work/Tessera/app/src/main/java/com/suarez/coder/A.kt:12:5 Unresolved reference: foo
        w: file:///home/runner/work/Tessera/app/src/main/java/com/suarez/coder/B.kt:3:1 Parameter 'x' is never used
        e: /legacy/path/C.kt: (7, 9): Type mismatch: inferred type is String but Int was expected
        BUILD FAILED in 4s
        3 errors
        """.trimIndent()

    @Test
    fun kotlinGradleLinesAreParsedWithLineAndColumn() {
        val ds = CompilerDiagnosticExtractor.extract(kotlinGradleLog)
        assertEquals(3, ds.size)
        // Errors come before warnings.
        assertEquals("error", ds[0].severity)
        assertTrue(ds[0].file, ds[0].file.endsWith("app/src/main/java/com/suarez/coder/A.kt"))
        assertEquals(12, ds[0].line)
        assertEquals(5, ds[0].column)
        assertEquals("Unresolved reference: foo", ds[0].message)
        assertEquals(Toolchain.KOTLIN, ds[0].toolchain)
        assertEquals("warning", ds[2].severity)
        assertEquals(3, ds[2].line)
        // Kotlin 1.x format.
        val k1 = ds.single { it.file.endsWith("C.kt") }
        assertEquals(7, k1.line)
        assertEquals(9, k1.column)
        assertEquals("Type mismatch: inferred type is String but Int was expected", k1.message)
    }

    @Test
    fun ktlintRuleIdBecomesCode() {
        val log = """src/main/java/X.kt:4:1: Unexpected blank line(s) before "}" (standard:no-consecutive-blank-lines)"""
        val d = CompilerDiagnosticExtractor.extract(log).single()
        assertEquals("standard:no-consecutive-blank-lines", d.code)
        assertEquals("Unexpected blank line(s) before \"}\"", d.message)
        assertEquals(4, d.line)
    }

    @Test
    fun kotlinColonStyleWithSeverityWord() {
        val d = CompilerDiagnosticExtractor.extract("src/B.kt:3:7: error: type mismatch").single()
        assertEquals("error", d.severity)
        assertEquals("src/B.kt", d.file)
        assertEquals(3, d.line)
        assertEquals(7, d.column)
    }

    private val cargoLog =
        """
        Compiling demo v0.1.0 (/work/demo)
        error[E0425]: cannot find value `total` in this scope
          --> src/lib.rs:10:9
           |
        10 |     total
           |     ^^^^^ not found in this scope

        warning: unused variable: `unused`
          --> src/main.rs:2:9
           |
        error: could not compile `demo` (lib) due to 1 previous error
        """.trimIndent()

    @Test
    fun cargoErrorWithCodeAndLocation() {
        val ds = CompilerDiagnosticExtractor.extract(cargoLog)
        assertEquals(2, ds.size)
        val e = ds[0]
        assertEquals(Toolchain.RUST, e.toolchain)
        assertEquals("src/lib.rs", e.file)
        assertEquals(10, e.line)
        assertEquals(9, e.column)
        assertEquals("E0425", e.code)
        assertEquals("cannot find value `total` in this scope", e.message)
        assertEquals("warning", ds[1].severity)
        assertEquals("src/main.rs", ds[1].file)
    }

    @Test
    fun cargoAbortHeaderWithoutLocationIsIgnored() {
        assertTrue(CompilerDiagnosticExtractor.extract("error: could not compile `demo` (lib) due to 1 previous error").isEmpty())
    }

    private val pytestLog =
        """
        tests/test_calc.py F                                                     [100%]
        =================================== FAILURES ===================================
        ____________________________________ test_add ___________________________________
            def test_add():
        >       assert add(1, 2) == 4
        E       assert 3 == 4

        tests/test_calc.py:5: AssertionError
        =========================== short test summary info ============================
        FAILED tests/test_calc.py::test_add - assert 3 == 4
        ============================== 1 failed in 0.02s ===============================
        """.trimIndent()

    @Test
    fun pytestTracebackLocationKeepsAssertionDetailAndDropsDuplicateSummary() {
        val ds = CompilerDiagnosticExtractor.extract(pytestLog)
        assertEquals(1, ds.size)
        val d = ds[0]
        assertEquals(Toolchain.PYTEST, d.toolchain)
        assertEquals("tests/test_calc.py", d.file)
        assertEquals(5, d.line)
        assertEquals("AssertionError", d.code)
        assertTrue(d.message, d.message.contains("assert 3 == 4"))
    }

    @Test
    fun pytestSummaryOnlyFailureFallsBackToFailedLine() {
        val log = "FAILED tests/test_db.py::test_load - KeyError: 'a'"
        val d = CompilerDiagnosticExtractor.extract(log).single()
        assertEquals("tests/test_db.py", d.file)
        assertEquals(0, d.line)
        assertEquals("FAILED", d.code)
        assertEquals("KeyError: 'a'", d.message)
    }

    @Test
    fun pytestFrameLinesAreContextNotFailures() {
        val log = "tests/test_x.py:3: in test_x\n    helper()"
        assertTrue(CompilerDiagnosticExtractor.extract(log).isEmpty())
    }

    @Test
    fun typescriptParenAndPrettyFormats() {
        val log =
            """
            src/app.ts(12,5): error TS2304: Cannot find name 'foo'.
            src/view.tsx:7:3 - error TS2339: Property 'bar' does not exist on type 'X'.
            """.trimIndent()
        val ds = CompilerDiagnosticExtractor.extract(log)
        assertEquals(2, ds.size)
        assertEquals(Toolchain.TYPESCRIPT, ds[0].toolchain)
        assertEquals("TS2304", ds[0].code)
        assertEquals(12, ds[0].line)
        assertEquals(5, ds[0].column)
        assertEquals("src/view.tsx", ds[1].file)
        assertEquals("TS2339", ds[1].code)
        assertEquals(7, ds[1].line)
    }

    @Test
    fun genericGccStyleFallback() {
        val d = CompilerDiagnosticExtractor.extract("native/x.c:20:4: error: expected ';' before '}' token").single()
        assertEquals(Toolchain.GENERIC, d.toolchain)
        assertEquals(20, d.line)
        assertEquals("error", d.severity)
    }

    @Test
    fun mixedToolchainLogYieldsEveryDiagnosticOnce() {
        val mixed = kotlinGradleLog + "\n" + cargoLog + "\n" + pytestLog + "\n" + "src/app.ts(12,5): error TS2304: Cannot find name 'foo'."
        val ds = CompilerDiagnosticExtractor.extract(mixed)
        assertEquals(setOf(Toolchain.KOTLIN, Toolchain.RUST, Toolchain.PYTEST, Toolchain.TYPESCRIPT), ds.map { it.toolchain }.toSet())
        assertEquals(ds.size, ds.toSet().size)
    }

    @Test
    fun repeatedIdenticalLinesAreDeduplicated() {
        val line = "src/A.kt:1:1: error: boom"
        assertEquals(1, CompilerDiagnosticExtractor.extract("$line\n$line\n$line").size)
    }

    @Test
    fun noiseLinesAreCountedAndLeftOut() {
        val ctx = CompilerDiagnosticExtractor.buildRepairContext(kotlinGradleLog, emptyMap())
        // "> Task", "BUILD FAILED", "3 errors" are noise. The three diagnostic lines are not.
        assertEquals(3, ctx.noiseLines)
        assertTrue(ctx.text.contains("Tanılar"))
        assertTrue(!ctx.text.contains("BUILD FAILED"))
    }

    private fun sourceA(): String =
        buildList {
            add("package com.suarez.coder")
            add("import kotlin.math.max")
            for (i in 3..40) add(if (i == 20) "    val broken = foo()" else "    body-$i()")
        }.joinToString("\n")

    private val aPath = "app/src/main/java/com/suarez/coder/A.kt"

    @Test
    fun repairContextContainsOnlyErrorWindowAndPreludeNotWholeFile() {
        val log = "e: file:///home/runner/work/Tessera/$aPath:20:5 Unresolved reference: foo"
        val ctx = CompilerDiagnosticExtractor.buildRepairContext(log, mapOf(aPath to sourceA()))
        assertEquals(1, ctx.diagnostics.size)
        assertEquals(2, ctx.slices.size) // import prelude (lines 1-2) and the error window (12-28)
        assertTrue(ctx.text, ctx.text.contains("20:     val broken = foo()  <-- hata"))
        assertTrue(ctx.text.contains("Hata: Unresolved reference: foo"))
        assertTrue(ctx.text.contains("import kotlin.math.max"))
        assertTrue("minimal slice must not include far lines", !ctx.text.contains("body-35()"))
        assertTrue(!ctx.text.contains("body-5()"))
        assertTrue(ctx.text.contains("```kotlin"))
    }

    @Test
    fun sliceNamesTheEnclosingDeclarationAndKeepsSourceIndentation() {
        val src =
            listOf(
                "package p",
                "import kotlin.math.max",
                "fun computeValue(input: Int): Int {",
                "    return missingSymbol + input",
                "}",
            ).joinToString("\n")
        val ctx =
            CompilerDiagnosticExtractor.buildRepairContext(
                "e: file:///w/$aPath:4:12 Unresolved reference: missingSymbol",
                mapOf(aPath to src),
            )
        val slice = ctx.slices.single { it.errorLines.isNotEmpty() }
        assertEquals("fun computeValue(input: Int): Int", slice.symbol)
        assertEquals(listOf("Unresolved reference: missingSymbol"), slice.errorMessages)
        assertTrue(ctx.text.contains("Sembol: fun computeValue(input: Int): Int"))
        assertTrue(ctx.text, ctx.text.contains("4:     return missingSymbol + input  <-- hata"))
    }

    @Test
    fun nearbyDiagnosticsMergeIntoOneSliceWithAllErrorMarkers() {
        val log =
            """
            e: $aPath:20:5 Unresolved reference: foo
            e: $aPath:24:5 Unresolved reference: bar
            """.trimIndent()
        val ctx = CompilerDiagnosticExtractor.buildRepairContext(log, mapOf(aPath to sourceA()))
        val main = ctx.slices.single { it.fromLine > 2 }
        assertEquals(12, main.fromLine)
        assertEquals(32, main.toLine)
        assertEquals(setOf(20, 24), main.errorLines)
    }

    @Test
    fun diagnosticWithoutSourceIsListedWithoutSlice() {
        val ctx = CompilerDiagnosticExtractor.buildRepairContext("src/Missing.kt:3:1: error: nope", mapOf(aPath to sourceA()))
        assertEquals(1, ctx.diagnostics.size)
        assertTrue(ctx.slices.isEmpty())
        assertTrue(ctx.text.contains("src/Missing.kt:3:1 error: nope"))
    }

    @Test
    fun ambiguousSuffixMatchGetsNoSlice() {
        val sources = mapOf("a/x/Util.kt" to "fun u() = 1", "b/x/Util.kt" to "fun u() = 2")
        val ctx = CompilerDiagnosticExtractor.buildRepairContext("Util.kt:1:1: error: boom", sources)
        assertEquals(1, ctx.diagnostics.size)
        assertTrue(ctx.slices.isEmpty())
    }

    @Test
    fun rustSliceUsesRustFenceAndRelativePath() {
        val src = (1..30).joinToString("\n") { "let v$it = $it;" }
        val ctx =
            CompilerDiagnosticExtractor.buildRepairContext(
                "error[E0425]: cannot find value `total` in this scope\n  --> crates/demo/src/lib.rs:15:9",
                mapOf("crates/demo/src/lib.rs" to src),
            )
        assertEquals(1, ctx.slices.size)
        assertTrue(ctx.text.contains("```rust"))
        assertTrue(ctx.text.contains("[E0425]"))
    }

    @Test
    fun budgetDropsSlicesThatDoNotFitAndSaysSo() {
        val log = (1..3).joinToString("\n") { "e: $aPath:${it * 10}:1 boom $it" }
        val ctx = CompilerDiagnosticExtractor.buildRepairContext(log, mapOf(aPath to sourceA()), maxChars = 300)
        assertTrue(ctx.omittedSlices > 0)
        assertTrue(ctx.text.contains("bütçeye sığmadı"))
        assertEquals(3, ctx.diagnostics.size)
    }

    @Test
    fun tooManyDiagnosticsAreCappedAndCounted() {
        val log = (1..(CompilerDiagnosticExtractor.MAX_DIAGNOSTICS + 5)).joinToString("\n") { "src/A.kt:$it:1: error: e$it" }
        val ctx = CompilerDiagnosticExtractor.buildRepairContext(log, emptyMap())
        assertEquals(CompilerDiagnosticExtractor.MAX_DIAGNOSTICS, ctx.diagnostics.size)
        assertEquals(5, ctx.omittedDiagnostics)
    }

    @Test
    fun logWithoutDiagnosticsYieldsEmptyContext() {
        val ctx = CompilerDiagnosticExtractor.buildRepairContext("BUILD FAILED\nsomething odd", mapOf(aPath to sourceA()))
        assertTrue(ctx.diagnostics.isEmpty())
        assertEquals("", ctx.text)
        assertEquals(2, ctx.noiseLines)
    }

    @Test
    fun headerTagKeepsLegacyPrefixForExistingConsumers() {
        assertTrue(CompilerDiagnosticExtractor.HEADER_TAG == "[ErrorScopedContextSlicer")
    }
}
